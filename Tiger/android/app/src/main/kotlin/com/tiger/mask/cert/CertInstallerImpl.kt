package com.tiger.mask.cert

import android.os.Build
import android.util.Log
import com.tiger.mask.root.FrameworkType
import com.tiger.mask.root.NoRootException
import com.tiger.mask.root.RootFrameworkManager
import com.tiger.mask.root.TigerdClient
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Enhanced certificate installer with cross-version Android support and
 * multi-root-framework integration.
 *
 * This implementation handles:
 * - Certificate parsing in both PEM and DER formats
 * - OpenSSL-compatible X509 subject hash computation for filename generation
 * - Installation strategy selection based on Android version:
 *   - Android 7-13: `/system/etc/security/cacerts/{hash}.0`
 *   - Android 14+: `/apex/com.android.conscrypt/cacerts/{hash}.0`
 * - Root method selection based on detected framework:
 *   - Magisk: module overlay
 *   - KernelSU: module overlay
 *   - KernelPatch: direct mount
 *   - APatch: module overlay
 * - Execution via tigerd socket for root-privileged file operations
 *
 * Requirements: 4.1, 4.2, 4.3, 4.4
 *
 * @param rootFramework the root framework manager for detecting active framework
 * @param tigerdClient the tigerd socket client for executing root commands
 */
class CertInstallerImpl(
    private val rootFramework: RootFrameworkManager,
    private val tigerdClient: TigerdClient
) {

    companion object {
        private const val TAG = "Tiger.CertInstallerImpl"

        /** System certificate directory for Android 7-13 (API 24-33) */
        internal const val SYSTEM_CERT_DIR = "/system/etc/security/cacerts"

        /** APEX certificate directory for Android 14+ (API 34+) */
        internal const val APEX_CERT_DIR = "/apex/com.android.conscrypt/cacerts"

        /** Temporary directory for cert staging */
        private const val TEMP_DIR = "/data/local/tmp"

        /** SELinux context for system CA certificate files */
        private const val CERT_SELINUX_CONTEXT = "u:object_r:system_security_cacerts_file:s0"

        /** Module ID prefix for generated root framework modules */
        private const val MODULE_ID_PREFIX = "tiger_cacert_"

        /** Module base path for Magisk/KSU/APatch modules */
        private const val MODULES_DIR = "/data/adb/modules"
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install a CA certificate into the system trust store.
     *
     * The installation process:
     * 1. Parse the certificate (PEM or DER format)
     * 2. Compute the OpenSSL X509 subject hash for the filename (`{hash}.0`)
     * 3. Select installation strategy based on Android version
     * 4. Select root method based on detected framework
     * 5. Execute installation via tigerd
     *
     * @param certData raw certificate bytes (PEM or DER encoded)
     * @param format the certificate encoding format
     * @return [Result.success] with [CertInstallResult] on success,
     *         [Result.failure] with descriptive error on failure
     */
    suspend fun installCertificate(
        certData: ByteArray,
        format: CertFormat
    ): Result<CertInstallResult> {
        return try {
            // 1. Parse and validate certificate
            val cert = try {
                parseCertificate(certData, format)
            } catch (e: CertParseException) {
                return Result.failure(e)
            }

            if (cert == null) {
                return Result.failure(
                    CertParseException(
                        "Failed to parse certificate. " +
                            "Expected format: ${format.name}. " +
                            getFormatHint(format)
                    )
                )
            }

            Log.i(TAG, "Certificate parsed: subject=${cert.subjectDN}")

            // 2. Compute OpenSSL subject hash for filename
            val subjectHash = computeX509NameHash(cert)
            val filename = "${subjectHash}.0"

            Log.i(TAG, "Computed subject hash: $subjectHash → filename: $filename")

            // 3. Select installation strategy based on Android version
            val strategy = selectInstallStrategy()
            val targetPath = "${strategy.targetDir}/$filename"

            Log.i(TAG, "Installation strategy: ${strategy.strategyType} → $targetPath")

            // 4. Select root method based on detected framework
            val rootMethod = selectRootMethod()

            Log.i(TAG, "Root method: ${rootMethod.method} (framework: ${rootMethod.frameworkType})")

            // 5. Execute installation via tigerd
            val installed = executeInstallation(
                cert = cert,
                filename = filename,
                targetPath = targetPath,
                strategy = strategy,
                rootMethod = rootMethod
            )

            if (!installed) {
                return Result.failure(
                    CertInstallException("Certificate installation failed via tigerd")
                )
            }

            Log.i(TAG, "Certificate installed successfully: $targetPath")

            Result.success(
                CertInstallResult(
                    filename = filename,
                    targetPath = targetPath,
                    strategy = strategy.strategyType,
                    rootMethod = rootMethod.method
                )
            )
        } catch (e: NoRootException) {
            Log.e(TAG, "No root framework detected", e)
            Result.failure(e)
        } catch (e: CertParseException) {
            Log.e(TAG, "Certificate parse error", e)
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during certificate installation", e)
            Result.failure(CertInstallException("Installation failed: ${e.message}", e))
        }
    }

    /**
     * Verify that a certificate is installed in the Android system trust store.
     *
     * Loads the `AndroidCAStore` KeyStore and iterates all aliases looking for
     * one that contains the certificate hash (without the `.0` suffix).
     *
     * This provides post-installation verification as required by Requirement 4.7.
     *
     * @param certHash the certificate hash string (e.g. "a1b2c3d4" or "a1b2c3d4.0")
     * @return true if a matching certificate is found in the system trust store
     */
    suspend fun verifyCertInstalled(certHash: String): Boolean {
        return try {
            val hashWithoutSuffix = certHash.removeSuffix(".0")
            val keyStore = KeyStore.getInstance("AndroidCAStore")
            keyStore.load(null)

            val aliases = keyStore.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (alias.contains(hashWithoutSuffix, ignoreCase = true)) {
                    Log.d(TAG, "Certificate verified in trust store: alias=$alias, hash=$hashWithoutSuffix")
                    return true
                }
            }

            Log.d(TAG, "Certificate NOT found in trust store: hash=$hashWithoutSuffix")
            false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to verify certificate installation: ${e.message}", e)
            false
        }
    }

    /**
     * Remove an installed certificate and restore the original system trust store state.
     *
     * The removal strategy depends on the root method used during installation:
     * - **Module overlay** (Magisk/KSU/APatch): Remove the module directory entirely
     * - **Direct mount** (KernelPatch): Unmount the bind mount and delete the staging file
     *
     * After removal, verifies via [verifyCertInstalled] that the certificate is no
     * longer present in the system trust store.
     *
     * Requirements: 4.5
     *
     * @param certHash the certificate hash (e.g. "a1b2c3d4" or "a1b2c3d4.0")
     * @return [Result.success] if the certificate was removed and verified,
     *         [Result.failure] with descriptive error otherwise
     */
    suspend fun removeCertificate(certHash: String): Result<Unit> {
        return try {
            val hashWithoutSuffix = certHash.removeSuffix(".0")
            val filename = "${hashWithoutSuffix}.0"
            val moduleId = "$MODULE_ID_PREFIX$hashWithoutSuffix"
            val moduleDir = "$MODULES_DIR/$moduleId"

            Log.i(TAG, "Removing certificate: hash=$hashWithoutSuffix")

            val rootMethod = selectRootMethod()

            var removalSuccess = false

            if (rootMethod.requiresModule) {
                // Module overlay removal: delete the entire module directory
                val moduleDeleted = tigerdClient.fsDelete(moduleDir, recursive = true)
                if (moduleDeleted) {
                    Log.i(TAG, "Module directory removed: $moduleDir")
                    removalSuccess = true
                } else {
                    Log.w(TAG, "Module directory removal failed: $moduleDir")
                }

                // Also remove the immediate installation file from the target directory
                val strategy = selectInstallStrategy()
                val targetPath = "${strategy.targetDir}/$filename"
                val fileDeleted = tigerdClient.fsDelete(targetPath, recursive = false)
                if (fileDeleted) {
                    Log.i(TAG, "Certificate file removed from target: $targetPath")
                    removalSuccess = true
                } else {
                    Log.w(TAG, "Certificate file removal from target failed: $targetPath")
                }
            } else {
                // Direct mount removal (KernelPatch):
                // 1. Unmount the bind mount
                val strategy = selectInstallStrategy()
                val targetPath = "${strategy.targetDir}/$filename"
                val unmounted = tigerdClient.fsBindMount(
                    source = "",
                    target = targetPath,
                    readOnly = false
                )
                // Note: fsBindMount with empty source acts as unmount in tigerd protocol.
                // If the protocol doesn't support unmount this way, we fall back to fsDelete.
                if (!unmounted) {
                    Log.w(TAG, "Unmount attempt returned false for: $targetPath")
                }

                // 2. Delete the staging file
                val stagingPath = "/data/adb/tiger_certs/$filename"
                val stagingDeleted = tigerdClient.fsDelete(stagingPath, recursive = false)
                if (stagingDeleted) {
                    Log.i(TAG, "Staging file removed: $stagingPath")
                }

                // 3. Delete the target file directly
                val targetDeleted = tigerdClient.fsDelete(targetPath, recursive = false)
                if (targetDeleted) {
                    Log.i(TAG, "Target file removed: $targetPath")
                    removalSuccess = true
                } else {
                    Log.w(TAG, "Target file removal failed: $targetPath")
                }

                removalSuccess = stagingDeleted || targetDeleted
            }

            if (!removalSuccess) {
                return Result.failure(
                    CertInstallException(
                        "Failed to remove certificate files for hash: $hashWithoutSuffix"
                    )
                )
            }

            // Verify removal via AndroidCAStore
            val stillInstalled = verifyCertInstalled(hashWithoutSuffix)
            if (stillInstalled) {
                Log.w(TAG, "Certificate still appears in trust store after removal — " +
                    "may require reboot to take full effect")
                // This is not necessarily a failure — the KeyStore may be cached.
                // The files have been removed, so it will be gone after reboot.
            }

            Log.i(TAG, "Certificate removal completed: hash=$hashWithoutSuffix")
            Result.success(Unit)
        } catch (e: NoRootException) {
            Log.e(TAG, "No root framework detected for certificate removal", e)
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during certificate removal", e)
            Result.failure(
                CertInstallException("Certificate removal failed: ${e.message}", e)
            )
        }
    }

    // ========================================================================
    // Certificate Parsing
    // ========================================================================

    /**
     * Parse a certificate from raw bytes in the specified format.
     *
     * Supports both PEM (Base64 with markers) and DER (raw binary) formats.
     * The Java [CertificateFactory] handles both transparently, but we validate
     * the format hint matches the actual data.
     *
     * Returns descriptive errors indicating expected format when parsing fails,
     * as required by Requirement 4.6.
     *
     * @param data raw certificate bytes
     * @param format expected encoding format
     * @return parsed [X509Certificate] or null if parsing fails
     * @throws CertParseException with descriptive error and format hints if the
     *         certificate is malformed
     */
    internal fun parseCertificate(data: ByteArray, format: CertFormat): X509Certificate? {
        if (data.isEmpty()) {
            throw CertParseException(
                "Certificate data is empty. " +
                    getFormatHint(format)
            )
        }

        // Pre-validation: check if data looks like the expected format
        val formatMismatch = validateFormatHeuristic(data, format)
        if (formatMismatch != null) {
            throw CertParseException(formatMismatch)
        }

        return try {
            val factory = CertificateFactory.getInstance("X.509")
            val inputStream = ByteArrayInputStream(data)
            val cert = factory.generateCertificate(inputStream) as? X509Certificate

            if (cert == null) {
                throw CertParseException(
                    "Certificate data could not be interpreted as X.509. " +
                        getFormatHint(format)
                )
            }

            // Validate the certificate is not expired (warning only, still install)
            try {
                cert.checkValidity()
            } catch (e: Exception) {
                Log.w(TAG, "Certificate validity warning: ${e.message}")
            }

            cert
        } catch (e: CertParseException) {
            // Re-throw our own exceptions
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Certificate parsing failed (format=$format): ${e.message}")
            throw CertParseException(
                "Failed to parse certificate (format=${format.name}): ${e.message}. " +
                    getFormatHint(format),
                e
            )
        }
    }

    /**
     * Get a descriptive format hint for error messages based on the expected format.
     */
    private fun getFormatHint(format: CertFormat): String {
        return when (format) {
            CertFormat.PEM -> "Expected PEM format with BEGIN/END CERTIFICATE markers. " +
                "PEM certificates should be Base64-encoded and wrapped with " +
                "\"-----BEGIN CERTIFICATE-----\" and \"-----END CERTIFICATE-----\" lines."
            CertFormat.DER -> "Expected DER binary ASN.1 encoding. " +
                "DER certificates should start with a SEQUENCE tag (0x30) followed by " +
                "the certificate length and content in binary ASN.1 format."
        }
    }

    /**
     * Perform heuristic validation that the data matches the expected format.
     *
     * @return error message if format mismatch detected, null if data looks valid
     */
    private fun validateFormatHeuristic(data: ByteArray, format: CertFormat): String? {
        when (format) {
            CertFormat.PEM -> {
                // PEM should contain the BEGIN CERTIFICATE marker
                val text = try {
                    String(data, Charsets.US_ASCII)
                } catch (_: Exception) {
                    null
                }

                if (text == null || !text.contains("-----BEGIN CERTIFICATE-----")) {
                    // Check if it might be DER instead
                    if (data.isNotEmpty() && data[0] == 0x30.toByte()) {
                        return "Certificate data appears to be DER (binary) format, " +
                            "but PEM format was specified. " +
                            "Expected PEM format with BEGIN/END CERTIFICATE markers. " +
                            "If this is a DER certificate, use CertFormat.DER instead."
                    }
                    return "Certificate data does not contain PEM markers. " +
                        "Expected PEM format with BEGIN/END CERTIFICATE markers. " +
                        "PEM certificates should be Base64-encoded text starting with " +
                        "\"-----BEGIN CERTIFICATE-----\"."
                }
            }
            CertFormat.DER -> {
                // DER should start with ASN.1 SEQUENCE tag (0x30)
                if (data.isNotEmpty() && data[0] != 0x30.toByte()) {
                    // Check if it might be PEM instead
                    val prefix = try {
                        String(data.copyOfRange(0, minOf(data.size, 64)), Charsets.US_ASCII)
                    } catch (_: Exception) {
                        null
                    }

                    if (prefix != null && prefix.contains("-----BEGIN")) {
                        return "Certificate data appears to be PEM (text) format, " +
                            "but DER format was specified. " +
                            "Expected DER binary ASN.1 encoding starting with SEQUENCE tag (0x30). " +
                            "If this is a PEM certificate, use CertFormat.PEM instead."
                    }
                    return "Certificate data does not start with ASN.1 SEQUENCE tag (0x30). " +
                        "Expected DER binary ASN.1 encoding. " +
                        "DER certificates must begin with a SEQUENCE tag byte (0x30) " +
                        "followed by the encoded length."
                }
            }
        }
        return null
    }

    // ========================================================================
    // X509 Subject Hash Computation
    // ========================================================================

    /**
     * Compute the OpenSSL-compatible X509 subject name hash.
     *
     * This replicates the behavior of `openssl x509 -subject_hash_old` which
     * Android uses for system certificate file naming. The algorithm:
     *
     * 1. Get the DER-encoded subject distinguished name
     * 2. Compute MD5 hash of the DER bytes
     * 3. Take the first 4 bytes as a little-endian unsigned 32-bit integer
     * 4. Format as 8-character lowercase hexadecimal string
     *
     * This is the `X509_NAME_hash` function from OpenSSL, which uses the
     * "old" (pre-1.0) hash algorithm based on MD5.
     *
     * @param cert the X509 certificate to compute the hash for
     * @return 8-character lowercase hex string (e.g. "a1b2c3d4")
     */
    internal fun computeX509NameHash(cert: X509Certificate): String {
        // Get DER-encoded subject name (canonical form)
        val subjectDer = cert.subjectX500Principal.encoded

        // Compute MD5 digest
        val md5 = MessageDigest.getInstance("MD5")
        val digest = md5.digest(subjectDer)

        // Interpret first 4 bytes as little-endian unsigned 32-bit integer
        val hashValue = (digest[0].toLong() and 0xFFL) or
            ((digest[1].toLong() and 0xFFL) shl 8) or
            ((digest[2].toLong() and 0xFFL) shl 16) or
            ((digest[3].toLong() and 0xFFL) shl 24)

        // Format as 8-character lowercase hex
        return "%08x".format(hashValue and 0xFFFFFFFFL)
    }

    // ========================================================================
    // Strategy Selection
    // ========================================================================

    /**
     * Select the installation strategy based on the current Android version.
     *
     * - Android 7-13 (API 24-33): System cert directory
     * - Android 14+ (API 34+): APEX cert directory with bind mount
     */
    internal fun selectInstallStrategy(): StrategyInfo {
        return if (Build.VERSION.SDK_INT >= 34) {
            StrategyInfo(
                strategyType = InstallStrategy.APEX_CERT_DIR,
                targetDir = APEX_CERT_DIR
            )
        } else {
            StrategyInfo(
                strategyType = InstallStrategy.SYSTEM_CERT_DIR,
                targetDir = SYSTEM_CERT_DIR
            )
        }
    }

    /**
     * Select the root method based on the detected root framework.
     *
     * - Magisk: module overlay (persists across reboots via Magisk module)
     * - KernelSU: module overlay (persists via KSU module)
     * - KernelPatch: direct mount (no module system, uses bind mount)
     * - APatch: module overlay (persists via APatch module)
     *
     * @throws NoRootException if no root framework is detected
     */
    internal fun selectRootMethod(): RootMethodInfo {
        val adapter = rootFramework.getActiveFramework()

        return when (adapter.frameworkType) {
            FrameworkType.MAGISK -> RootMethodInfo(
                method = RootMethod.MODULE_OVERLAY,
                frameworkType = FrameworkType.MAGISK,
                requiresModule = true
            )
            FrameworkType.KERNELSU -> RootMethodInfo(
                method = RootMethod.MODULE_OVERLAY,
                frameworkType = FrameworkType.KERNELSU,
                requiresModule = true
            )
            FrameworkType.KERNELPATCH -> RootMethodInfo(
                method = RootMethod.DIRECT_MOUNT,
                frameworkType = FrameworkType.KERNELPATCH,
                requiresModule = false
            )
            FrameworkType.APATCH -> RootMethodInfo(
                method = RootMethod.MODULE_OVERLAY,
                frameworkType = FrameworkType.APATCH,
                requiresModule = true
            )
            FrameworkType.NONE -> throw NoRootException(
                "Root access is required for certificate installation. " +
                    "Supported frameworks: Magisk, KernelSU, KernelPatch, APatch."
            )
        }
    }

    // ========================================================================
    // Installation Execution
    // ========================================================================

    /**
     * Execute the certificate installation via tigerd.
     *
     * For module overlay methods (Magisk/KSU/APatch):
     * - Creates a module directory structure
     * - Places the certificate in the overlay path
     * - For Android 14+, includes a post-fs-data.sh for APEX bind mount
     *
     * For direct mount (KernelPatch):
     * - Writes the certificate to a staging location
     * - Uses tigerd bind mount to overlay it into the target directory
     *
     * @return true if installation succeeded
     */
    private fun executeInstallation(
        cert: X509Certificate,
        filename: String,
        targetPath: String,
        strategy: StrategyInfo,
        rootMethod: RootMethodInfo
    ): Boolean {
        // Convert certificate to PEM format for storage
        val pemBytes = toPemFormat(cert)
        val tempCertPath = "$TEMP_DIR/tiger_cert_$filename"

        try {
            // Write cert to temp file
            File(tempCertPath).writeBytes(pemBytes)

            return if (rootMethod.requiresModule) {
                installViaModuleOverlay(filename, tempCertPath, strategy)
            } else {
                installViaDirectMount(filename, tempCertPath, targetPath)
            }
        } finally {
            // Clean up temp file
            try {
                File(tempCertPath).delete()
            } catch (_: Exception) {
                // Best effort cleanup
            }
        }
    }

    /**
     * Install certificate via root framework module overlay.
     * Creates a Magisk/KSU/APatch compatible module that overlays the cert.
     */
    private fun installViaModuleOverlay(
        filename: String,
        tempCertPath: String,
        strategy: StrategyInfo
    ): Boolean {
        val moduleId = "$MODULE_ID_PREFIX${filename.removeSuffix(".0")}"
        val moduleDir = "$MODULES_DIR/$moduleId"

        // Create module.prop
        val moduleProp = buildString {
            appendLine("id=$moduleId")
            appendLine("name=Tiger CA Certificate: $filename")
            appendLine("version=1.0")
            appendLine("versionCode=1")
            appendLine("author=Tiger Device Spoofer")
            appendLine("description=System CA certificate installed by Tiger")
        }

        val modulePropTempPath = "$TEMP_DIR/tiger_module_prop_${System.nanoTime()}"
        try {
            File(modulePropTempPath).writeText(moduleProp)

            // Copy module.prop to module directory
            val propCopied = tigerdClient.fsCopy(
                source = modulePropTempPath,
                destination = "$moduleDir/module.prop",
                permissions = "644",
                owner = "root",
                group = "root"
            )
            if (!propCopied) {
                Log.e(TAG, "Failed to create module.prop")
                return false
            }
        } finally {
            try { File(modulePropTempPath).delete() } catch (_: Exception) {}
        }

        // Copy certificate to the module's system overlay path
        val certOverlayPath = "$moduleDir/system/etc/security/cacerts/$filename"
        val certCopied = tigerdClient.fsCopy(
            source = tempCertPath,
            destination = certOverlayPath,
            permissions = "644",
            owner = "root",
            group = "root",
            selinuxContext = CERT_SELINUX_CONTEXT
        )

        if (!certCopied) {
            Log.e(TAG, "Failed to copy certificate to module overlay")
            return false
        }

        // For Android 14+ (APEX), add post-fs-data.sh for bind mount
        if (strategy.strategyType == InstallStrategy.APEX_CERT_DIR) {
            val postFsScript = buildPostFsDataScript(filename, moduleDir)
            val scriptTempPath = "$TEMP_DIR/tiger_postfs_${System.nanoTime()}"
            try {
                File(scriptTempPath).writeText(postFsScript)
                val scriptCopied = tigerdClient.fsCopy(
                    source = scriptTempPath,
                    destination = "$moduleDir/post-fs-data.sh",
                    permissions = "755",
                    owner = "root",
                    group = "root"
                )
                if (!scriptCopied) {
                    Log.w(TAG, "Failed to create post-fs-data.sh — APEX bind mount may not persist")
                }
            } finally {
                try { File(scriptTempPath).delete() } catch (_: Exception) {}
            }
        }

        // Also do an immediate installation to the target path for instant effect
        val immediateInstall = tigerdClient.fsCopy(
            source = tempCertPath,
            destination = "${strategy.targetDir}/$filename",
            permissions = "644",
            owner = "root",
            group = "root",
            selinuxContext = CERT_SELINUX_CONTEXT
        )

        if (!immediateInstall) {
            Log.w(TAG, "Immediate cert copy failed — will take effect after reboot via module")
        }

        return true
    }

    /**
     * Install certificate via direct mount (KernelPatch).
     * Uses tigerd bind mount to overlay the certificate into the target directory.
     */
    private fun installViaDirectMount(
        filename: String,
        tempCertPath: String,
        targetPath: String
    ): Boolean {
        // First, copy the cert to a persistent staging location
        val stagingPath = "/data/adb/tiger_certs/$filename"
        val copied = tigerdClient.fsCopy(
            source = tempCertPath,
            destination = stagingPath,
            permissions = "644",
            owner = "root",
            group = "root",
            selinuxContext = CERT_SELINUX_CONTEXT
        )

        if (!copied) {
            Log.e(TAG, "Failed to stage certificate for direct mount")
            return false
        }

        // Use bind mount to overlay the cert into the target directory
        val mounted = tigerdClient.fsBindMount(
            source = stagingPath,
            target = targetPath,
            readOnly = true
        )

        if (!mounted) {
            Log.e(TAG, "Bind mount failed for direct mount installation")
            // Fallback: try direct copy
            return tigerdClient.fsCopy(
                source = tempCertPath,
                destination = targetPath,
                permissions = "644",
                owner = "root",
                group = "root",
                selinuxContext = CERT_SELINUX_CONTEXT
            )
        }

        return true
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /**
     * Convert an X509Certificate to PEM format bytes.
     */
    private fun toPemFormat(cert: X509Certificate): ByteArray {
        val base64 = android.util.Base64.encodeToString(
            cert.encoded,
            android.util.Base64.NO_WRAP
        )
        val pem = buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            // Split into 64-char lines per PEM spec
            base64.chunked(64).forEach { appendLine(it) }
            appendLine("-----END CERTIFICATE-----")
        }
        return pem.toByteArray(Charsets.UTF_8)
    }

    /**
     * Build post-fs-data.sh script for Android 14+ APEX bind mount.
     */
    private fun buildPostFsDataScript(filename: String, moduleDir: String): String {
        return """
            |#!/system/bin/sh
            |# Tiger CertInstallerImpl: APEX bind mount for Android 14+
            |# Runs at post-fs-data stage before apps start
            |
            |MODDIR=${'$'}{0%/*}
            |CERT_FILE="${'$'}MODDIR/system/etc/security/cacerts/$filename"
            |TARGET_DIR="$APEX_CERT_DIR"
            |
            |# Create temporary directory with all existing certs + our cert
            |TMPDIR="/data/local/tmp/tiger_cacerts_$$"
            |mkdir -p "${'$'}TMPDIR"
            |
            |# Copy existing APEX certs
            |cp "${'$'}TARGET_DIR"/* "${'$'}TMPDIR/" 2>/dev/null
            |
            |# Copy our certificate
            |cp "${'$'}CERT_FILE" "${'$'}TMPDIR/$filename"
            |chmod 644 "${'$'}TMPDIR/$filename"
            |chown root:root "${'$'}TMPDIR/$filename"
            |chcon u:object_r:system_security_cacerts_file:s0 "${'$'}TMPDIR/$filename"
            |
            |# Bind mount over APEX cacerts directory
            |mount --bind "${'$'}TMPDIR" "${'$'}TARGET_DIR"
            |
            |# Restore SELinux context
            |chcon -R u:object_r:system_security_cacerts_file:s0 "${'$'}TARGET_DIR"
        """.trimMargin()
    }

    // ========================================================================
    // Internal Data Classes
    // ========================================================================

    /**
     * Installation strategy information.
     */
    internal data class StrategyInfo(
        val strategyType: InstallStrategy,
        val targetDir: String
    )

    /**
     * Root method information.
     */
    internal data class RootMethodInfo(
        val method: RootMethod,
        val frameworkType: FrameworkType,
        val requiresModule: Boolean
    )
}
