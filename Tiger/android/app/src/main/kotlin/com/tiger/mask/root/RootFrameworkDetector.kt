package com.tiger.mask.root

import java.io.File

/**
 * Detected root framework type.
 */
enum class RootFramework {
    MAGISK,
    KERNELSU,
    APATCH,
    UNKNOWN
}

/**
 * Information about the detected root environment.
 */
data class RootInfo(
    /** Primary root framework detected */
    val framework: RootFramework,
    /** Absolute path to the `su` binary */
    val suPath: String,
    /** Framework version string (e.g. "27.0" for Magisk) */
    val version: String?,
    /** Whether Zygisk is available (Magisk/APatch) */
    val hasZygisk: Boolean,
    /** Whether Shamiko (MagiskHide successor) is installed */
    val hasShamiko: Boolean,
    /** Whether LSPosed framework is installed */
    val hasLSPosed: Boolean,
    /** LSPosed version code, null if not installed */
    val lsposedVersion: Int?
)

/**
 * Detects the installed root framework and related modules.
 *
 * Detection priority: KernelSU > APatch > Magisk > UNKNOWN
 * (KernelSU and APatch are checked first because they may coexist with
 * Magisk paths for compatibility, but the actual su provider differs.)
 */
object RootFrameworkDetector {

    // Well-known paths for each framework
    private const val MAGISK_PATH = "/data/adb/magisk"
    private const val KERNELSU_PATH = "/data/adb/ksud"
    private const val APATCH_PATH = "/data/adb/apd"

    // Module/feature paths
    private const val ZYGISK_PATH = "/data/adb/modules/zygisk"
    private const val SHAMIKO_MODULE = "/data/adb/modules/shamiko"
    private const val LSPOSED_MODULE = "/data/adb/lspd"
    private const val LSPOSED_MODULE_ALT = "/data/adb/modules/lsposed"
    private const val LSPOSED_DEX = "/data/adb/modules/lsposed/lsposed.dex"

    // Common su binary locations
    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/data/adb/magisk/su"
    )

    /**
     * Perform full root environment detection.
     * This should be called on a background thread as it may execute shell commands.
     */
    fun detect(): RootInfo {
        val framework = detectFramework()
        val suPath = findSuPath(framework)
        val version = detectVersion(framework)
        val hasZygisk = detectZygisk(framework)
        val hasShamiko = File(SHAMIKO_MODULE).exists()
        val (hasLSPosed, lsposedVersion) = detectLSPosed()

        return RootInfo(
            framework = framework,
            suPath = suPath,
            version = version,
            hasZygisk = hasZygisk,
            hasShamiko = hasShamiko,
            hasLSPosed = hasLSPosed,
            lsposedVersion = lsposedVersion
        )
    }

    /**
     * Detect which root framework is the primary provider.
     * Priority: KernelSU > APatch > Magisk
     */
    private fun detectFramework(): RootFramework {
        // KernelSU: check ksud binary or ksud --version
        if (File(KERNELSU_PATH).exists() || execSucceeds("ksud --version")) {
            return RootFramework.KERNELSU
        }

        // APatch: check apd binary
        if (File(APATCH_PATH).exists()) {
            return RootFramework.APATCH
        }

        // Magisk: check magisk binary or magisk --version
        if (File(MAGISK_PATH).exists() || execSucceeds("magisk --version")) {
            return RootFramework.MAGISK
        }

        return RootFramework.UNKNOWN
    }

    /**
     * Find the su binary path for the detected framework.
     */
    private fun findSuPath(framework: RootFramework): String {
        // Framework-specific paths first
        val priorityPaths = when (framework) {
            RootFramework.KERNELSU -> listOf("/data/adb/ksu/bin/su", "/system/bin/su")
            RootFramework.APATCH -> listOf("/data/adb/ap/bin/su", "/system/bin/su")
            RootFramework.MAGISK -> listOf("/data/adb/magisk/su", "/sbin/su", "/system/xbin/su")
            RootFramework.UNKNOWN -> emptyList()
        }

        // Check priority paths first
        for (path in priorityPaths) {
            if (File(path).exists()) return path
        }

        // Fallback: check all known su paths
        for (path in SU_PATHS) {
            if (File(path).exists()) return path
        }

        // Last resort: try `which su`
        return execOutput("which su")?.trim() ?: ""
    }

    /**
     * Detect the version string of the root framework.
     */
    private fun detectVersion(framework: RootFramework): String? {
        return when (framework) {
            RootFramework.MAGISK -> execOutput("magisk -V")?.trim()
                ?: execOutput("magisk --version")?.trim()
            RootFramework.KERNELSU -> execOutput("ksud --version")?.trim()
            RootFramework.APATCH -> execOutput("apd --version")?.trim()
            RootFramework.UNKNOWN -> null
        }
    }

    /**
     * Detect Zygisk availability.
     * Zygisk is available in Magisk 24+ and APatch with Zygisk Next.
     */
    private fun detectZygisk(framework: RootFramework): Boolean {
        // Check Zygisk module directory
        if (File(ZYGISK_PATH).exists()) return true

        // Check Magisk Zygisk flag
        val magiskDb = File("/data/adb/magisk.db")
        if (magiskDb.exists()) {
            // Zygisk enabled if denylist or zygisk setting is on
            val zygiskFlag = File("/data/adb/magisk/zygisk")
            if (zygiskFlag.exists()) return true
        }

        // Check for Zygisk Next (works with KernelSU/APatch)
        val zygiskNext = File("/data/adb/modules/zygisksu")
        if (zygiskNext.exists()) return true

        return false
    }

    /**
     * Detect LSPosed installation and version.
     * @return Pair(isInstalled, versionCode)
     */
    private fun detectLSPosed(): Pair<Boolean, Int?> {
        // Check LSPosed module directory
        val lsposedExists = File(LSPOSED_MODULE).exists()
                || File(LSPOSED_MODULE_ALT).exists()

        if (!lsposedExists) return Pair(false, null)

        // Try to read version from module.prop
        val versionCode = readLSPosedVersion()
        return Pair(true, versionCode)
    }

    /**
     * Read LSPosed version code from module.prop.
     */
    private fun readLSPosedVersion(): Int? {
        val modulePropPaths = listOf(
            "/data/adb/modules/lsposed/module.prop",
            "/data/adb/lspd/module.prop"
        )

        for (path in modulePropPaths) {
            val file = File(path)
            if (!file.exists()) continue

            try {
                file.readLines().forEach { line ->
                    if (line.startsWith("versionCode=")) {
                        return line.substringAfter("=").trim().toIntOrNull()
                    }
                }
            } catch (_: Exception) {
                // Permission denied or IO error — skip
            }
        }
        return null
    }

    // ========================================================================
    // Shell Utilities
    // ========================================================================

    /**
     * Execute a command and return true if it exits with code 0.
     */
    private fun execSucceeds(command: String): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            process.waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Execute a command and return its stdout, or null on failure.
     */
    private fun execOutput(command: String): String? {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                process.inputStream.bufferedReader().readText()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
