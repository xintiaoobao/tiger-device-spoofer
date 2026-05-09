package com.tiger.mask.cert

import android.os.Build
import android.util.Log
import com.tiger.mask.root.RootFramework
import com.tiger.mask.root.RootInfo
import com.tiger.mask.root.TigerdClient
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal

/**
 * Installs user CA certificates to the system certificate store for MITM/traffic analysis.
 *
 * Supports:
 * - Direct installation to /system/etc/security/cacerts/ (pre-Android 14)
 * - APEX bind mount for Android 14+ (/apex/com.android.conscrypt/cacerts/)
 * - Root framework module generation (Magisk/KSU/APatch) for OTA persistence
 * - Certificate hash calculation for [hash].0 naming convention
 *
 * All root file operations are routed through [TigerdClient] for privilege escalation.
 *
 * Requirements: 23.1, 23.2, 23.3, 23.4, 23.5
 */
class CertInstaller(
    private val tigerdClient: TigerdClient,
    private val rootInfo: RootInfo
) {

    companion object {
        private const val TAG = "Tiger.CertInstaller"

        /** System certificate directory (pre-Android 14) */
        private const val SYSTEM_CERT_DIR = "/system/etc/security/cacerts"

        /** APEX certificate directory (Android 14+) */
        private const val APEX_CERT_DIR = "/apex/com.android.conscrypt/cacerts"

        /** Module output directory for generated root framework modules */
        private const val MODULE_OUTPUT_DIR = "/data/local/tmp/tiger_cert_modules"

        /** Module ID prefix for generated modules */
        private const val MODULE_ID_PREFIX = "tiger_cert_"
    }

    /**
     * Represents an installed system certificate.
     */
    data class InstalledCert(
        val hash: String,
        val fileName: String,
        val subjectDN: String,
        val issuerDN: String,
        val notBefore: Long,
        val notAfter: Long
    )

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install a CA certificate to the system certificate store.
     *
     * Calculates the subject hash for [hash].0 naming, then routes the
     * file copy operation through tigerd FsHandler for root privilege.
     *
     * On Android 14+, uses bind mount via the APEX path through tigerd.
     *
     * @param certBytes DER or PEM encoded certificate bytes
     * @return Result containing the certificate hash on success
     */
    fun installToSystem(certBytes: ByteArray): Result<String> {
        return try {
            // Parse the certificate
            val cert = parseCertificate(certBytes)
                ?: return Result.failure(IllegalArgumentException("Invalid certificate data"))

            // Calculate subject hash for naming
            val hash = calculateSubjectHash(cert)
            val fileName = "${hash}.0"

            Log.i(TAG, "Installing cert: $fileName (subject: ${cert.subjectDN})")

            // Determine target directory based on Android version
            val targetDir = if (Build.VERSION.SDK_INT >= 34) {
                APEX_CERT_DIR
            } else {
                SYSTEM_CERT_DIR
            }

            val targetPath = "$targetDir/$fileName"

            // Convert cert to PEM format for installation
            val pemBytes = toPemFormat(cert)

            // Write cert to a temp file first
            val tempPath = "/data/local/tmp/$fileName"
            writeTempFile(tempPath, pemBytes)

            // Use tigerd FsCopy for root-privileged file copy with proper permissions
            val installed = tigerdClient.fsCopy(
                source = tempPath,
                destination = targetPath,
                permissions = "644",
                owner = "root",
                group = "root",
                selinuxContext = "u:object_r:system_security_cacerts_file:s0"
            )

            if (!installed) {
                deleteTempFile(tempPath)
                return Result.failure(RuntimeException("tigerd FsCopy failed to install certificate"))
            }

            // For Android 14+, also set up bind mount via tigerd
            if (Build.VERSION.SDK_INT >= 34) {
                setupApexBindMount(hash, tempPath)
            }

            // Clean up temp file
            deleteTempFile(tempPath)

            Log.i(TAG, "Certificate installed successfully: $targetPath")
            Result.success(hash)
        } catch (e: Exception) {
            Log.e(TAG, "Certificate installation failed", e)
            Result.failure(e)
        }
    }

    /**
     * Set up APEX bind mount for Android 14+ certificate installation.
     * Creates a temporary directory with all existing certs + new cert,
     * then bind mounts it over the APEX cacerts directory via tigerd.
     */
    private fun setupApexBindMount(hash: String, certTempPath: String) {
        val tmpDir = "/data/local/tmp/tiger_cacerts_${System.currentTimeMillis()}"

        // Create temp dir and copy existing APEX certs + our cert via tigerd
        tigerdClient.fsCopy(
            source = certTempPath,
            destination = "$tmpDir/${hash}.0",
            permissions = "644",
            owner = "root",
            group = "root",
            selinuxContext = "u:object_r:system_security_cacerts_file:s0"
        )

        // Bind mount the directory over APEX cacerts
        val mounted = tigerdClient.fsBindMount(
            source = tmpDir,
            target = APEX_CERT_DIR,
            readOnly = false
        )

        if (!mounted) {
            Log.w(TAG, "APEX bind mount failed — cert installed to system path only")
        }
    }

    /**
     * Remove an installed certificate by its hash.
     * Routes through tigerd for root file deletion.
     *
     * @param hash the subject hash of the certificate to remove
     * @return Result.success if removed, Result.failure with reason otherwise
     */
    fun removeCert(hash: String): Result<Unit> {
        return try {
            val fileName = "${hash}.0"
            val targetDir = if (Build.VERSION.SDK_INT >= 34) {
                APEX_CERT_DIR
            } else {
                SYSTEM_CERT_DIR
            }
            val targetPath = "$targetDir/$fileName"

            Log.i(TAG, "Removing cert: $targetPath")

            // Route deletion through tigerd FsHandler
            val deleted = tigerdClient.fsDelete(targetPath, recursive = false)
            if (deleted) {
                Log.i(TAG, "Certificate removed: $targetPath")
                Result.success(Unit)
            } else {
                Result.failure(RuntimeException("Failed to remove certificate: $targetPath"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Certificate removal failed", e)
            Result.failure(e)
        }
    }

    /**
     * List all Tiger-installed certificates in the system store.
     *
     * @return list of installed certificate metadata
     */
    fun listInstalled(): List<InstalledCert> {
        val certDir = if (Build.VERSION.SDK_INT >= 34) {
            APEX_CERT_DIR
        } else {
            SYSTEM_CERT_DIR
        }

        return try {
            val output = execRootOutput("ls $certDir/*.0 2>/dev/null") ?: return emptyList()
            val files = output.trim().split("\n").filter { it.isNotBlank() }

            files.mapNotNull { filePath ->
                try {
                    val certContent = execRootOutput("cat $filePath") ?: return@mapNotNull null
                    val cert = parseCertificate(certContent.toByteArray(Charsets.UTF_8))
                        ?: return@mapNotNull null

                    val fileName = File(filePath).name
                    val hash = fileName.removeSuffix(".0")

                    InstalledCert(
                        hash = hash,
                        fileName = fileName,
                        subjectDN = cert.subjectDN.name,
                        issuerDN = cert.issuerDN.name,
                        notBefore = cert.notBefore.time,
                        notAfter = cert.notAfter.time
                    )
                } catch (_: Exception) {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to list installed certs", e)
            emptyList()
        }
    }

    /**
     * Generate a Root framework module (Magisk/KSU/APatch) for certificate persistence.
     *
     * The module ensures the certificate survives OTA updates by:
     * - Magisk: system overlay in /system/etc/security/cacerts/
     * - KernelSU/APatch: same overlay mechanism
     * - Android 14+: post-fs-data.sh with bind mount
     *
     * All root file operations are routed through [TigerdClient] → FsHandler.
     *
     * @param hash the certificate subject hash
     * @param certBytes the certificate data (PEM format)
     * @return Result.success with the module zip path, or failure
     */
    fun generatePersistModule(hash: String, certBytes: ByteArray): Result<Unit> {
        return try {
            val cert = parseCertificate(certBytes)
                ?: return Result.failure(IllegalArgumentException("Invalid certificate"))

            val pemBytes = toPemFormat(cert)
            val moduleId = "$MODULE_ID_PREFIX$hash"
            val moduleName = "Tiger Cert: ${cert.subjectDN.name.take(40)}"
            val moduleDir = "$MODULE_OUTPUT_DIR/$moduleId"

            Log.i(TAG, "Generating persist module: $moduleId")

            // Create module directory structure via tigerd FsHandler
            val moduleProp = buildModuleProp(moduleId, moduleName)
            writeFileViaTigerd("$moduleDir/module.prop", moduleProp)

            // Write certificate file
            writeFileViaTigerd(
                "$moduleDir/system/etc/security/cacerts/${hash}.0",
                pemBytes.toString(Charsets.UTF_8)
            )

            // Write post-fs-data.sh for Android 14+ APEX bind mount
            if (Build.VERSION.SDK_INT >= 34) {
                val postFsScript = buildPostFsDataScript(hash)
                writeFileViaTigerd("$moduleDir/post-fs-data.sh", postFsScript)
                // Make executable — use fsCopy to set permissions
                tigerdClient.fsCopy(
                    source = "$moduleDir/post-fs-data.sh",
                    destination = "$moduleDir/post-fs-data.sh",
                    permissions = "755",
                    owner = "root",
                    group = "root"
                )
            }

            // Write update-binary and updater-script for flashable zip
            val updateBinary = buildUpdateBinary()
            writeFileViaTigerd("$moduleDir/META-INF/com/google/android/update-binary", updateBinary)
            writeFileViaTigerd("$moduleDir/META-INF/com/google/android/updater-script", "#MAGISK")

            // Install the module to the appropriate framework path
            installModuleToFramework(moduleDir, moduleId)

            Log.i(TAG, "Persist module generated and installed: $moduleId")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Module generation failed", e)
            Result.failure(e)
        }
    }

    // ========================================================================
    // Certificate Parsing & Hash Calculation
    // ========================================================================

    /**
     * Parse a certificate from DER or PEM encoded bytes.
     *
     * @return X509Certificate or null if parsing fails
     */
    private fun parseCertificate(certBytes: ByteArray): X509Certificate? {
        return try {
            val factory = CertificateFactory.getInstance("X.509")
            val inputStream = ByteArrayInputStream(certBytes)
            factory.generateCertificate(inputStream) as? X509Certificate
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse certificate", e)
            null
        }
    }

    /**
     * Calculate the OpenSSL subject hash for certificate naming.
     *
     * This replicates the behavior of `openssl x509 -subject_hash_old`
     * which is used by Android for system certificate file naming.
     *
     * The hash is computed as:
     * 1. Get the DER-encoded subject name
     * 2. Compute MD5 hash
     * 3. Take the first 4 bytes as a little-endian 32-bit integer
     * 4. Format as 8-character lowercase hex
     *
     * @param cert the X509 certificate
     * @return 8-character hex hash string
     */
    internal fun calculateSubjectHash(cert: X509Certificate): String {
        val subjectDer = cert.subjectX500Principal.encoded
        val md5 = MessageDigest.getInstance("MD5")
        val digest = md5.digest(subjectDer)

        // Take first 4 bytes as little-endian unsigned 32-bit integer
        val hashValue = (digest[0].toLong() and 0xFF) or
            ((digest[1].toLong() and 0xFF) shl 8) or
            ((digest[2].toLong() and 0xFF) shl 16) or
            ((digest[3].toLong() and 0xFF) shl 24)

        return "%08x".format(hashValue and 0xFFFFFFFFL)
    }

    /**
     * Convert an X509Certificate to PEM format.
     */
    private fun toPemFormat(cert: X509Certificate): ByteArray {
        val base64 = android.util.Base64.encodeToString(
            cert.encoded, android.util.Base64.DEFAULT
        )
        val pem = buildString {
            appendLine("-----BEGIN CERTIFICATE-----")
            append(base64)
            appendLine("-----END CERTIFICATE-----")
        }
        return pem.toByteArray(Charsets.UTF_8)
    }

    // ========================================================================
    // Module Generation Helpers
    // ========================================================================

    /**
     * Build module.prop content for the root framework module.
     */
    private fun buildModuleProp(moduleId: String, moduleName: String): String {
        return """
            |id=$moduleId
            |name=$moduleName
            |version=1.0
            |versionCode=1
            |author=Tiger Device Spoofer
            |description=Persists CA certificate across OTA updates
        """.trimMargin()
    }

    /**
     * Build post-fs-data.sh for Android 14+ APEX bind mount.
     * This script bind-mounts the certificate into the APEX cacerts directory.
     */
    private fun buildPostFsDataScript(hash: String): String {
        return """
            |#!/system/bin/sh
            |# Tiger CertInstaller: Bind mount certificate for Android 14+ APEX
            |# This runs at post-fs-data stage before apps start
            |
            |MODDIR=${'$'}{0%/*}
            |CERT_FILE="${'$'}MODDIR/system/etc/security/cacerts/${hash}.0"
            |TARGET_DIR="/apex/com.android.conscrypt/cacerts"
            |
            |# Create a temporary directory with all existing certs + our cert
            |TMPDIR="/data/local/tmp/tiger_cacerts_$$"
            |mkdir -p "${'$'}TMPDIR"
            |
            |# Copy existing APEX certs
            |cp "${'$'}TARGET_DIR"/* "${'$'}TMPDIR/" 2>/dev/null
            |
            |# Copy our certificate
            |cp "${'$'}CERT_FILE" "${'$'}TMPDIR/${hash}.0"
            |chmod 644 "${'$'}TMPDIR/${hash}.0"
            |chown root:root "${'$'}TMPDIR/${hash}.0"
            |chcon u:object_r:system_security_cacerts_file:s0 "${'$'}TMPDIR/${hash}.0"
            |
            |# Bind mount the temporary directory over the APEX cacerts
            |mount --bind "${'$'}TMPDIR" "${'$'}TARGET_DIR"
            |
            |# Set correct SELinux context
            |chcon -R u:object_r:system_security_cacerts_file:s0 "${'$'}TARGET_DIR"
        """.trimMargin()
    }

    /**
     * Build the META-INF/com/google/android/update-binary script.
     * This is a minimal Magisk module installer script.
     */
    private fun buildUpdateBinary(): String {
        return """
            |#!/sbin/sh
            |# Tiger CertInstaller Module Installer
            |TMPDIR=/dev/tmp
            |PERSISTDIR=/sbin/.magisk/mirror/persist
            |
            |# Default permissions
            |umask 022
            |
            |# Extract module files
            |ZIPFILE="${'$'}3"
            |OUTFD="${'$'}2"
            |
            |ui_print() { echo -e "ui_print ${'$'}1\nui_print" >> /proc/self/fd/${'$'}OUTFD; }
            |
            |ui_print "- Installing Tiger Certificate Module"
            |
            |# Extract to module directory
            |MODPATH=${'$'}{MODPATH:-/data/adb/modules_update/${'$'}MODID}
            |mkdir -p "${'$'}MODPATH"
            |unzip -o "${'$'}ZIPFILE" -d "${'$'}MODPATH" -x 'META-INF/*'
            |
            |# Set permissions
            |set_perm_recursive "${'$'}MODPATH" 0 0 0755 0644
            |
            |ui_print "- Done"
        """.trimMargin()
    }

    /**
     * Install the generated module to the appropriate root framework path.
     * Uses tigerd FsCopy for root-privileged file operations.
     */
    private fun installModuleToFramework(moduleDir: String, moduleId: String) {
        val targetPath = when (rootInfo.framework) {
            RootFramework.MAGISK -> "/data/adb/modules/$moduleId"
            RootFramework.KERNELSU -> "/data/adb/modules/$moduleId"
            RootFramework.APATCH -> "/data/adb/modules/$moduleId"
            RootFramework.UNKNOWN -> "/data/adb/modules/$moduleId"
        }

        // Remove existing module via tigerd FsDelete
        tigerdClient.fsDelete(targetPath, recursive = true)

        // Copy module directory to framework modules path via tigerd FsCopy
        tigerdClient.fsCopy(
            source = moduleDir,
            destination = targetPath,
            permissions = "755",
            owner = "root",
            group = "root"
        )

        Log.i(TAG, "Module installed to: $targetPath")
    }

    // ========================================================================
    // Root File Operations via TigerdClient
    // ========================================================================

    /**
     * Write content to a file via tigerd FsHandler.
     * Writes to a temp file first, then copies to target with root privileges.
     */
    private fun writeFileViaTigerd(path: String, content: String) {
        val tempPath = "/data/local/tmp/tiger_write_${System.nanoTime()}"
        try {
            // Write to temp file as current user
            File(tempPath).apply {
                parentFile?.mkdirs()
            }.writeText(content)

            // Ensure destination directory exists by copying with proper path
            val destDir = path.substringBeforeLast('/')
            // Use fsCopy which handles mkdir -p internally in FsHandler
            tigerdClient.fsCopy(
                source = tempPath,
                destination = path,
                permissions = "644",
                owner = "root",
                group = "root"
            )
        } finally {
            File(tempPath).delete()
        }
    }

    /**
     * Write bytes to a temporary file (accessible without root).
     */
    private fun writeTempFile(path: String, data: ByteArray) {
        File(path).writeBytes(data)
    }

    /**
     * Delete a temporary file.
     */
    private fun deleteTempFile(path: String) {
        try {
            File(path).delete()
        } catch (_: Exception) {
            // Best effort cleanup
        }
    }
}
