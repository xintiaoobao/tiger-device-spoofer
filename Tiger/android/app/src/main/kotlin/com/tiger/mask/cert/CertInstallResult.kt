package com.tiger.mask.cert

/**
 * Result of a successful certificate installation.
 *
 * @property filename the certificate filename in `{hash}.0` format
 * @property targetPath the absolute path where the certificate was installed
 * @property strategy the installation strategy that was used
 * @property rootMethod the root method that was used for installation
 */
data class CertInstallResult(
    /** Certificate filename (e.g. "a1b2c3d4.0") */
    val filename: String,

    /** Absolute target path (e.g. "/system/etc/security/cacerts/a1b2c3d4.0") */
    val targetPath: String,

    /** Installation strategy used based on Android version */
    val strategy: InstallStrategy = InstallStrategy.SYSTEM_CERT_DIR,

    /** Root method used for the installation */
    val rootMethod: RootMethod = RootMethod.MODULE_OVERLAY
)

/**
 * Installation strategy based on Android version.
 */
enum class InstallStrategy {
    /** Android 7-13: direct to /system/etc/security/cacerts/ */
    SYSTEM_CERT_DIR,

    /** Android 14+: APEX path /apex/com.android.conscrypt/cacerts/ */
    APEX_CERT_DIR
}

/**
 * Root method used for certificate installation.
 */
enum class RootMethod {
    /** Magisk/KSU/APatch: create a module overlay */
    MODULE_OVERLAY,

    /** KernelPatch: direct mount without module */
    DIRECT_MOUNT
}
