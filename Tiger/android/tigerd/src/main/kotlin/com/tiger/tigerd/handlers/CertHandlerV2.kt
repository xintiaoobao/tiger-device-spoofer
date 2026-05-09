package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*
import java.io.File

/**
 * CertHandlerV2 — Enhanced certificate installation handler with Android 14+ APEX support.
 *
 * Extends the original FS_COPY-based certificate installation with:
 * - Dedicated INSTALL/UNINSTALL/LIST/VERIFY actions
 * - Android 14+ APEX certificate directory support via bind-mount or namespace manipulation
 * - Root framework-aware installation method selection (Magisk/KSU/KPatch/APatch module overlay)
 * - Direct mount method for KernelPatch
 *
 * Installation strategies by Android version:
 * - SDK 24-33 (Android 7-13): Direct copy to /system/etc/security/cacerts/{hash}.0
 * - SDK 34+  (Android 14+):   Bind-mount or module overlay to /apex/com.android.conscrypt/cacerts/
 *
 * Installation methods by root framework:
 * - Magisk:      Module overlay at /data/adb/modules/tiger_cacert_{hash}/system/etc/security/cacerts/
 * - KernelSU:    Module overlay (same structure as Magisk)
 * - KernelPatch: Direct mount (remount + copy, or bind-mount)
 * - APatch:      Module overlay (same structure as Magisk)
 *
 * Requirements: 4.2, 4.3
 */
object CertHandlerV2 {

    private const val TAG = "CertHandlerV2"

    /** System certificate directory for Android 7-13 */
    private const val SYSTEM_CERT_DIR = "/system/etc/security/cacerts"

    /** Default APEX certificate directory for Android 14+ */
    private const val DEFAULT_APEX_CERT_DIR = "/apex/com.android.conscrypt/cacerts"

    /** SELinux context for system CA certificate files */
    private const val DEFAULT_SELINUX_CONTEXT = "u:object_r:system_security_cacerts_file:s0"

    /** Module base path for root framework modules */
    private const val MODULES_DIR = "/data/adb/modules"

    /** Module ID prefix */
    private const val MODULE_ID_PREFIX = "tiger_cacert_"

    /** Temporary staging directory */
    private const val STAGING_DIR = "/data/local/tmp/tiger_cert_staging"

    /**
     * Dispatch a CertCmdV2Request to the appropriate action.
     */
    fun handle(request: CertCmdV2Request): TigerdResponse {
        return when (request.action) {
            CertCmdV2Request.Action.INSTALL -> installCert(request)
            CertCmdV2Request.Action.UNINSTALL -> uninstallCert(request)
            CertCmdV2Request.Action.LIST -> listCerts(request)
            CertCmdV2Request.Action.VERIFY -> verifyCert(request)
            else -> TigerdMain.errorResponse("Unknown cert action: ${request.action}")
        }
    }

    // ========================================================================
    // INSTALL
    // ========================================================================

    /**
     * Install a CA certificate into the system trust store.
     *
     * Selects the appropriate installation strategy based on:
     * 1. Android SDK version (determines target directory)
     * 2. Root framework type (determines installation method)
     * 3. use_module_method flag (module overlay vs direct mount)
     */
    private fun installCert(request: CertCmdV2Request): TigerdResponse {
        val certHash = request.certHash
        if (certHash.isEmpty()) {
            return TigerdMain.errorResponse("cert_hash is required for INSTALL")
        }
        if (request.certData.isEmpty) {
            return TigerdMain.errorResponse("cert_data is required for INSTALL")
        }

        TigerdMain.log("$TAG: Installing certificate $certHash (SDK=${request.androidSdkVersion}, " +
                "framework=${request.frameworkType}, module_method=${request.useModuleMethod})")

        val sdkVersion = request.androidSdkVersion
        val isApex = sdkVersion >= 34
        val targetDir = if (isApex) {
            request.apexCertPath.ifEmpty { DEFAULT_APEX_CERT_DIR }
        } else {
            SYSTEM_CERT_DIR
        }
        val selinuxContext = request.selinuxContext.ifEmpty { DEFAULT_SELINUX_CONTEXT }

        return try {
            val installMethod: String
            val installedPath: String

            if (request.useModuleMethod) {
                // Module overlay method (Magisk/KSU/APatch)
                val result = installViaModuleOverlay(request, certHash, targetDir, selinuxContext)
                installMethod = "module_overlay"
                installedPath = result
            } else if (isApex) {
                // Direct bind-mount for APEX (KernelPatch or fallback)
                val result = installViaApexBindMount(request, certHash, targetDir, selinuxContext)
                installMethod = "bind_mount"
                installedPath = result
            } else {
                // Direct copy to /system (requires remount)
                val result = installViaDirect(request, certHash, targetDir, selinuxContext)
                installMethod = "direct_copy"
                installedPath = result
            }

            val certResult = CertCmdV2Result.newBuilder()
                .setCertHash(certHash)
                .setInstalledPath(installedPath)
                .setInstallMethod(installMethod)
                .build()

            TigerdResponse.newBuilder()
                .setSuccess(true)
                .setCertCmdV2Result(certResult)
                .build()
        } catch (e: Exception) {
            TigerdMain.errorResponse("Certificate installation failed: ${e.message}")
        }
    }

    /**
     * Install certificate via root framework module overlay.
     * Creates a module structure that overlays the system cert directory.
     */
    private fun installViaModuleOverlay(
        request: CertCmdV2Request,
        certHash: String,
        targetDir: String,
        selinuxContext: String
    ): String {
        val moduleId = request.moduleId.ifEmpty { "$MODULE_ID_PREFIX${certHash.removeSuffix(".0")}" }
        val moduleDir = "$MODULES_DIR/$moduleId"
        val certDir = "$moduleDir$targetDir"
        val certPath = "$certDir/$certHash"

        // Create module directory structure
        ShellExecutor.exec("mkdir -p $certDir")

        // Write module.prop
        val moduleProp = """
            id=$moduleId
            name=Tiger CA Certificate ($certHash)
            version=1.0
            versionCode=1
            author=Tiger
            description=System CA certificate installed by Tiger Device Spoofer
        """.trimIndent()
        writeTempAndCopy("$moduleDir/module.prop", moduleProp.toByteArray(), "644", selinuxContext = "")

        // Write certificate data to staging then copy
        val stagingPath = "$STAGING_DIR/$certHash"
        ShellExecutor.exec("mkdir -p $STAGING_DIR")
        writeBinaryToFile(stagingPath, request.certData.toByteArray())

        // Copy cert to module directory with proper permissions
        ShellExecutor.exec("cp $stagingPath $certPath")
        ShellExecutor.exec("chmod 644 $certPath")
        ShellExecutor.exec("chown root:root $certPath")
        if (selinuxContext.isNotEmpty()) {
            ShellExecutor.exec("chcon $selinuxContext $certPath")
        }

        // For Android 14+ APEX, add post-fs-data.sh for bind mount
        if (request.androidSdkVersion >= 34) {
            val postFsScript = """
                #!/system/bin/sh
                # Tiger CA cert bind mount for APEX (Android 14+)
                CERT_DIR="$certDir"
                TARGET_DIR="${request.apexCertPath.ifEmpty { DEFAULT_APEX_CERT_DIR }}"
                
                # Create temp directory with all existing certs + our cert
                TMPDIR="/data/local/tmp/tiger_apex_certs_$moduleId"
                mkdir -p "${'$'}TMPDIR"
                cp "${'$'}TARGET_DIR"/* "${'$'}TMPDIR/" 2>/dev/null
                cp "${'$'}CERT_DIR"/* "${'$'}TMPDIR/"
                
                # Bind mount over APEX cacerts
                mount --bind "${'$'}TMPDIR" "${'$'}TARGET_DIR"
                
                # Fix permissions and context
                chown -R root:root "${'$'}TARGET_DIR"
                chmod 644 "${'$'}TARGET_DIR"/*
                chcon -R $selinuxContext "${'$'}TARGET_DIR"
            """.trimIndent()
            writeTempAndCopy("$moduleDir/post-fs-data.sh", postFsScript.toByteArray(), "755", selinuxContext = "")
        }

        // Cleanup staging
        ShellExecutor.exec("rm -f $stagingPath")

        TigerdMain.log("$TAG: Certificate installed via module overlay: $certPath")
        return certPath
    }

    /**
     * Install certificate via APEX bind-mount (for KernelPatch direct mount).
     * Creates a temporary directory with existing certs + new cert, then bind-mounts.
     */
    private fun installViaApexBindMount(
        request: CertCmdV2Request,
        certHash: String,
        targetDir: String,
        selinuxContext: String
    ): String {
        val tmpDir = "/data/local/tmp/tiger_apex_certs"
        val certPath = "$tmpDir/$certHash"

        // Create temp directory
        ShellExecutor.exec("mkdir -p $tmpDir")

        // Copy existing APEX certs to temp directory
        ShellExecutor.exec("cp $targetDir/* $tmpDir/ 2>/dev/null")

        // Write new certificate to temp directory
        val stagingPath = "$STAGING_DIR/$certHash"
        ShellExecutor.exec("mkdir -p $STAGING_DIR")
        writeBinaryToFile(stagingPath, request.certData.toByteArray())
        ShellExecutor.exec("cp $stagingPath $certPath")
        ShellExecutor.exec("chmod 644 $certPath")
        ShellExecutor.exec("chown root:root $certPath")
        if (selinuxContext.isNotEmpty()) {
            ShellExecutor.exec("chcon $selinuxContext $certPath")
        }

        // Bind mount the temp directory over the APEX cacerts directory
        val mountResult = ShellExecutor.exec("mount --bind $tmpDir $targetDir")
        if (!mountResult.success) {
            // Fallback: try mount -o bind
            val fallbackResult = ShellExecutor.exec("mount -o bind $tmpDir $targetDir")
            if (!fallbackResult.success) {
                throw RuntimeException("Bind mount failed: ${fallbackResult.stderr}")
            }
        }

        // Fix permissions on the mounted directory
        ShellExecutor.exec("chown -R root:root $targetDir")
        ShellExecutor.exec("chmod 644 $targetDir/*")
        if (selinuxContext.isNotEmpty()) {
            ShellExecutor.exec("chcon -R $selinuxContext $targetDir")
        }

        // Cleanup staging
        ShellExecutor.exec("rm -f $stagingPath")

        TigerdMain.log("$TAG: Certificate installed via APEX bind-mount: $certPath")
        return "$targetDir/$certHash"
    }

    /**
     * Install certificate via direct copy to /system (Android 7-13).
     * Requires system partition remount.
     */
    private fun installViaDirect(
        request: CertCmdV2Request,
        certHash: String,
        targetDir: String,
        selinuxContext: String
    ): String {
        val certPath = "$targetDir/$certHash"

        // Remount /system as read-write
        ShellExecutor.exec("mount -o rw,remount /system")

        // Write certificate to staging then copy
        val stagingPath = "$STAGING_DIR/$certHash"
        ShellExecutor.exec("mkdir -p $STAGING_DIR")
        writeBinaryToFile(stagingPath, request.certData.toByteArray())

        // Copy to system cert directory
        ShellExecutor.exec("cp $stagingPath $certPath")
        ShellExecutor.exec("chmod 644 $certPath")
        ShellExecutor.exec("chown root:root $certPath")
        if (selinuxContext.isNotEmpty()) {
            ShellExecutor.exec("chcon $selinuxContext $certPath")
        }

        // Remount /system as read-only
        ShellExecutor.exec("mount -o ro,remount /system")

        // Cleanup staging
        ShellExecutor.exec("rm -f $stagingPath")

        TigerdMain.log("$TAG: Certificate installed via direct copy: $certPath")
        return certPath
    }

    // ========================================================================
    // UNINSTALL
    // ========================================================================

    /**
     * Remove an installed certificate from the system trust store.
     */
    private fun uninstallCert(request: CertCmdV2Request): TigerdResponse {
        val certHash = request.certHash
        if (certHash.isEmpty()) {
            return TigerdMain.errorResponse("cert_hash is required for UNINSTALL")
        }

        TigerdMain.log("$TAG: Uninstalling certificate $certHash")

        val sdkVersion = request.androidSdkVersion
        val isApex = sdkVersion >= 34

        return try {
            if (request.useModuleMethod) {
                // Remove module directory
                val moduleId = request.moduleId.ifEmpty { "$MODULE_ID_PREFIX${certHash.removeSuffix(".0")}" }
                val moduleDir = "$MODULES_DIR/$moduleId"
                ShellExecutor.exec("rm -rf $moduleDir")
                TigerdMain.log("$TAG: Module removed: $moduleDir")
            } else if (isApex) {
                // Unmount and remove from bind-mount directory
                val targetDir = request.apexCertPath.ifEmpty { DEFAULT_APEX_CERT_DIR }
                ShellExecutor.exec("umount $targetDir 2>/dev/null")
                val tmpDir = "/data/local/tmp/tiger_apex_certs"
                ShellExecutor.exec("rm -f $tmpDir/$certHash")
                TigerdMain.log("$TAG: APEX cert removed and unmounted")
            } else {
                // Direct removal from /system
                ShellExecutor.exec("mount -o rw,remount /system")
                ShellExecutor.exec("rm -f $SYSTEM_CERT_DIR/$certHash")
                ShellExecutor.exec("mount -o ro,remount /system")
                TigerdMain.log("$TAG: System cert removed: $SYSTEM_CERT_DIR/$certHash")
            }

            val certResult = CertCmdV2Result.newBuilder()
                .setCertHash(certHash)
                .setInstallMethod(if (request.useModuleMethod) "module_overlay" else "direct")
                .build()

            TigerdResponse.newBuilder()
                .setSuccess(true)
                .setCertCmdV2Result(certResult)
                .build()
        } catch (e: Exception) {
            TigerdMain.errorResponse("Certificate uninstallation failed: ${e.message}")
        }
    }

    // ========================================================================
    // LIST
    // ========================================================================

    /**
     * List all Tiger-installed certificates in the system trust store.
     */
    private fun listCerts(request: CertCmdV2Request): TigerdResponse {
        TigerdMain.log("$TAG: Listing installed certificates")

        val installedCerts = mutableListOf<InstalledCertInfo>()

        // Check module-based installations
        val modulesDir = File(MODULES_DIR)
        if (modulesDir.exists()) {
            modulesDir.listFiles()?.filter { it.name.startsWith(MODULE_ID_PREFIX) }?.forEach { moduleDir ->
                val certHash = moduleDir.name.removePrefix(MODULE_ID_PREFIX) + ".0"
                installedCerts.add(
                    InstalledCertInfo.newBuilder()
                        .setCertHash(certHash)
                        .setPath(moduleDir.absolutePath)
                        .setInstallMethod("module_overlay")
                        .setActive(moduleDir.resolve("disable").exists().not())
                        .build()
                )
            }
        }

        // Check APEX bind-mount directory
        val apexTmpDir = File("/data/local/tmp/tiger_apex_certs")
        if (apexTmpDir.exists()) {
            apexTmpDir.listFiles()?.filter { it.name.matches(Regex("[0-9a-f]{8}\\.0")) }?.forEach { certFile ->
                // Only add if not already found via module
                if (installedCerts.none { it.certHash == certFile.name }) {
                    installedCerts.add(
                        InstalledCertInfo.newBuilder()
                            .setCertHash(certFile.name)
                            .setPath(certFile.absolutePath)
                            .setInstallMethod("bind_mount")
                            .setActive(true)
                            .build()
                    )
                }
            }
        }

        val certResult = CertCmdV2Result.newBuilder()
            .addAllInstalledCerts(installedCerts)
            .build()

        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setCertCmdV2Result(certResult)
            .build()
    }

    // ========================================================================
    // VERIFY
    // ========================================================================

    /**
     * Verify that a certificate is properly installed and active in the trust store.
     */
    private fun verifyCert(request: CertCmdV2Request): TigerdResponse {
        val certHash = request.certHash
        if (certHash.isEmpty()) {
            return TigerdMain.errorResponse("cert_hash is required for VERIFY")
        }

        TigerdMain.log("$TAG: Verifying certificate $certHash")

        val sdkVersion = request.androidSdkVersion
        val targetDir = if (sdkVersion >= 34) {
            request.apexCertPath.ifEmpty { DEFAULT_APEX_CERT_DIR }
        } else {
            SYSTEM_CERT_DIR
        }

        val certPath = "$targetDir/$certHash"
        val certFile = File(certPath)
        val verified = certFile.exists() && certFile.length() > 0

        val certResult = CertCmdV2Result.newBuilder()
            .setCertHash(certHash)
            .setInstalledPath(certPath)
            .setVerified(verified)
            .build()

        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setCertCmdV2Result(certResult)
            .build()
    }

    // ========================================================================
    // Utility
    // ========================================================================

    /**
     * Write binary data to a file via a temp file approach.
     */
    private fun writeBinaryToFile(path: String, data: ByteArray) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeBytes(data)
    }

    /**
     * Write content to a temp file then copy to target with specified permissions.
     */
    private fun writeTempAndCopy(
        targetPath: String,
        data: ByteArray,
        permissions: String,
        selinuxContext: String
    ) {
        val tempPath = "$STAGING_DIR/tmp_${System.currentTimeMillis()}"
        ShellExecutor.exec("mkdir -p $STAGING_DIR")
        writeBinaryToFile(tempPath, data)
        ShellExecutor.exec("cp $tempPath $targetPath")
        ShellExecutor.exec("chmod $permissions $targetPath")
        ShellExecutor.exec("chown root:root $targetPath")
        if (selinuxContext.isNotEmpty()) {
            ShellExecutor.exec("chcon $selinuxContext $targetPath")
        }
        ShellExecutor.exec("rm -f $tempPath")
    }
}
