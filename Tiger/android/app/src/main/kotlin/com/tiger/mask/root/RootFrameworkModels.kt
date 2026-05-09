package com.tiger.mask.root

/**
 * Information about an installed module managed by the root framework.
 */
data class ModuleInfo(
    /** Unique module identifier (e.g. "zygisk_lsposed", "tiger_kpm_hook") */
    val id: String,

    /** Human-readable module name */
    val name: String,

    /** Module version string */
    val version: String,

    /** Module author */
    val author: String,

    /** Module description */
    val description: String,

    /** Whether the module is currently enabled */
    val enabled: Boolean,

    /** Whether the module requires a reboot to take effect */
    val needsReboot: Boolean = false
)

/**
 * Output from a shell command executed via the root framework.
 */
data class CommandOutput(
    /** Process exit code (0 = success) */
    val exitCode: Int,

    /** Standard output content */
    val stdout: String,

    /** Standard error content */
    val stderr: String
) {
    /** Whether the command completed successfully (exit code 0) */
    val isSuccess: Boolean get() = exitCode == 0
}

/**
 * Exception thrown when no supported root framework is detected on the device.
 */
class NoRootException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Exception thrown when a module integrity check fails (SHA-256 hash mismatch).
 */
class IntegrityException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
