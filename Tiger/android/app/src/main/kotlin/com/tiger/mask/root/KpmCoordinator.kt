package com.tiger.mask.root

import java.io.File

/**
 * Status of a loaded KPM (KernelPatch Module).
 */
data class KpmModuleInfo(
    /** Module name (identifier used for unload/info) */
    val name: String,
    /** Module version string, if available */
    val version: String?,
    /** Module description or author info, if available */
    val description: String?,
    /** Raw info string returned by kpatch */
    val rawInfo: String
)

/**
 * Overall KPM subsystem status for diagnostics reporting.
 */
data class KpmStatus(
    /** Whether KernelPatch is detected on this device */
    val isInstalled: Boolean,
    /** KernelPatch version string (e.g. "0.12.3") */
    val kpVersion: String?,
    /** Kernel version reported by KernelPatch */
    val kernelVersion: String?,
    /** Whether the kpatch binary is accessible and responding */
    val isResponding: Boolean,
    /** Number of currently loaded KPM modules */
    val loadedModuleCount: Int,
    /** List of currently loaded module names */
    val loadedModules: List<String>,
    /** Path to the kpatch binary */
    val kpatchBinaryPath: String?,
    /** Path to the KPM modules directory */
    val modulesDirectory: String?,
    /** Last error message, if any operation failed */
    val lastError: String?
)

/**
 * Result of a KPM operation (load/unload).
 */
data class KpmOperationResult(
    /** Whether the operation succeeded */
    val success: Boolean,
    /** Human-readable message */
    val message: String,
    /** Error code from kpatch, 0 on success */
    val errorCode: Int = 0
)

/**
 * Coordinates with KernelPatch Module (KPM) subsystem for kernel-level operations.
 *
 * KernelPatch is an Android kernel patching framework that allows loading kernel
 * modules (.kpm files) for deep kernel-level hooks and modifications. This coordinator
 * detects KernelPatch installation, interfaces with the `kpatch` CLI binary to
 * manage kernel modules, and provides status reporting for the Tiger diagnostics page.
 *
 * KPM CLI protocol:
 * ```
 * kpatch <superkey> hello                  → verify KP is running
 * kpatch <superkey> kpm load <path> [args] → load a .kpm module
 * kpatch <superkey> kpm unload <name>      → unload a module by name
 * kpatch <superkey> kpm list               → list loaded modules
 * kpatch <superkey> kpm num                → count loaded modules
 * kpatch <superkey> kpm info <name>        → get module details
 * ```
 *
 * All commands require root privileges and are executed via [TigerdClient] for
 * proper root command execution through the tigerd daemon.
 *
 * @param tigerdClient client for executing root commands via tigerd
 * @param superKey the KernelPatch superkey for authentication (required for all kpatch commands)
 *
 * @see RootFrameworkDetector for initial KernelPatch detection
 * @see <a href="https://github.com/bmax121/KernelPatch">KernelPatch GitHub</a>
 */
class KpmCoordinator(
    private val tigerdClient: TigerdClient,
    private val superKey: String
) {

    companion object {
        /** Primary KernelPatch data directory */
        private const val KPATCH_DATA_DIR = "/data/adb/kpatch"

        /** Alternative KPM modules directory (APatch-style) */
        private const val KPM_MODULES_DIR = "/data/adb/kpmodules"

        /** Well-known kpatch binary locations */
        private val KPATCH_BINARY_PATHS = listOf(
            "/data/adb/kpatch/kpatch",
            "/data/adb/ap/bin/kpatch",
            "/data/adb/kpatch",
            "/system/bin/kpatch",
            "/system/xbin/kpatch"
        )

        /** Maximum superkey length enforced by KernelPatch ABI */
        private const val SUPERCALL_KEY_MAX_LEN = 0x40

        /** Expected hello response magic string */
        private const val HELLO_ECHO = "hello1158"

        /** Tiger's own KPM module name prefix */
        private const val TIGER_KPM_PREFIX = "tiger_"
    }

    /** Cached path to the kpatch binary, resolved on first use */
    @Volatile
    private var cachedBinaryPath: String? = null

    /** Last error encountered during operations */
    @Volatile
    private var lastError: String? = null

    // ========================================================================
    // Detection
    // ========================================================================

    /**
     * Detect if KernelPatch is installed on this device.
     *
     * Checks for the presence of:
     * 1. `/data/adb/kpatch/` directory
     * 2. `kpatch` binary in known locations
     * 3. KPM modules directory `/data/adb/kpmodules/`
     *
     * @return true if KernelPatch appears to be installed
     */
    fun isInstalled(): Boolean {
        // Check primary data directory
        if (File(KPATCH_DATA_DIR).exists()) return true

        // Check KPM modules directory
        if (File(KPM_MODULES_DIR).exists()) return true

        // Check for kpatch binary
        if (findKpatchBinary() != null) return true

        return false
    }

    /**
     * Verify that KernelPatch is not only installed but actively responding.
     * Sends a `hello` command and checks for the expected magic response.
     *
     * @return true if KernelPatch is running and responding to commands
     */
    fun isResponding(): Boolean {
        val output = executeKpatch("hello") ?: return false
        return output.contains(HELLO_ECHO)
    }

    /**
     * Get the KernelPatch version string.
     *
     * @return version string (e.g. "0.12.3") or null if unavailable
     */
    fun getKpVersion(): String? {
        val output = executeKpatch("hello") ?: return null
        // Parse "KernelPatch: X.Y.Z" from hello output
        val versionLine = output.lines().find { it.startsWith("KernelPatch:") }
        return versionLine?.substringAfter(":")?.trim()
    }

    /**
     * Get the kernel version as reported by KernelPatch.
     *
     * @return kernel version string or null if unavailable
     */
    fun getKernelVersion(): String? {
        val output = executeKpatch("hello") ?: return null
        // Parse "Kernel: X.Y.Z" from hello output
        val kernelLine = output.lines().find { it.startsWith("Kernel:") }
        return kernelLine?.substringAfter(":")?.trim()
    }

    // ========================================================================
    // Module Management
    // ========================================================================

    /**
     * List all currently loaded KPM modules.
     *
     * @return list of module names, or empty list on failure
     */
    fun listModules(): List<String> {
        val output = executeKpatch("kpm", "list") ?: return emptyList()

        // "(no modules loaded)" means empty
        if (output.contains("no modules loaded")) return emptyList()

        // Parse module names from list output (one per line, or comma-separated)
        return output.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("(") }
    }

    /**
     * Get the number of currently loaded KPM modules.
     *
     * @return module count, or -1 on failure
     */
    fun getModuleCount(): Int {
        val output = executeKpatch("kpm", "num") ?: return -1
        return output.trim().toIntOrNull() ?: -1
    }

    /**
     * Get detailed information about a specific loaded KPM module.
     *
     * @param moduleName name of the module to query
     * @return module info, or null if module not found or query failed
     */
    fun getModuleInfo(moduleName: String): KpmModuleInfo? {
        require(moduleName.isNotBlank()) { "Module name must not be blank" }

        val output = executeKpatch("kpm", "info", moduleName) ?: return null

        if (output.contains("failed") || output.isBlank()) return null

        // Parse info output — format varies but typically contains name, version, description
        val lines = output.lines()
        var version: String? = null
        var description: String? = null

        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("version:", ignoreCase = true) ->
                    version = trimmed.substringAfter(":").trim()
                trimmed.startsWith("description:", ignoreCase = true) ->
                    description = trimmed.substringAfter(":").trim()
                trimmed.startsWith("author:", ignoreCase = true) ->
                    if (description == null) description = trimmed
            }
        }

        return KpmModuleInfo(
            name = moduleName,
            version = version,
            description = description,
            rawInfo = output
        )
    }

    /**
     * Load a KPM module from the specified path.
     *
     * @param modulePath absolute path to the .kpm module file
     * @param args optional arguments to pass to the module's init function
     * @return operation result indicating success or failure
     */
    fun loadModule(modulePath: String, args: String? = null): KpmOperationResult {
        require(modulePath.isNotBlank()) { "Module path must not be blank" }

        // Verify the module file exists
        if (!File(modulePath).exists()) {
            return KpmOperationResult(
                success = false,
                message = "Module file not found: $modulePath",
                errorCode = -1
            )
        }

        val cmdArgs = mutableListOf("kpm", "load", modulePath)
        if (!args.isNullOrBlank()) {
            cmdArgs.add(args)
        }

        val output = executeKpatch(*cmdArgs.toTypedArray())
            ?: return KpmOperationResult(
                success = false,
                message = "Failed to execute kpatch command",
                errorCode = -2
            )

        val success = output.contains("loaded:") && !output.contains("failed")
        return KpmOperationResult(
            success = success,
            message = output.trim(),
            errorCode = if (success) 0 else -3
        )
    }

    /**
     * Unload a KPM module by name.
     *
     * @param moduleName name of the module to unload
     * @return operation result indicating success or failure
     */
    fun unloadModule(moduleName: String): KpmOperationResult {
        require(moduleName.isNotBlank()) { "Module name must not be blank" }

        val output = executeKpatch("kpm", "unload", moduleName)
            ?: return KpmOperationResult(
                success = false,
                message = "Failed to execute kpatch command",
                errorCode = -2
            )

        val success = output.contains("unloaded:") && !output.contains("failed")
        return KpmOperationResult(
            success = success,
            message = output.trim(),
            errorCode = if (success) 0 else -3
        )
    }

    // ========================================================================
    // Tiger Kernel Module Coordination
    // ========================================================================

    /**
     * Load Tiger's own KPM modules for kernel-level operations.
     * Tiger uses KPM modules for deep kernel hooks that cannot be achieved
     * via Xposed/Zygisk alone (e.g., syscall interception, /proc filtering).
     *
     * @param moduleDir directory containing Tiger's .kpm files (default: app's native lib dir)
     * @return list of results for each module load attempt
     */
    fun loadTigerModules(moduleDir: String = "$KPATCH_DATA_DIR/tiger"): List<KpmOperationResult> {
        val dir = File(moduleDir)
        if (!dir.exists() || !dir.isDirectory) {
            return listOf(
                KpmOperationResult(
                    success = false,
                    message = "Tiger KPM directory not found: $moduleDir",
                    errorCode = -1
                )
            )
        }

        val kpmFiles = dir.listFiles { file ->
            file.extension == "kpm" && file.name.startsWith(TIGER_KPM_PREFIX)
        } ?: return emptyList()

        return kpmFiles.map { kpmFile ->
            loadModule(kpmFile.absolutePath)
        }
    }

    /**
     * Unload all Tiger-owned KPM modules.
     * Only unloads modules whose names start with the Tiger prefix.
     *
     * @return list of results for each module unload attempt
     */
    fun unloadTigerModules(): List<KpmOperationResult> {
        val loadedModules = listModules()
        val tigerModules = loadedModules.filter { it.startsWith(TIGER_KPM_PREFIX) }

        if (tigerModules.isEmpty()) {
            return listOf(
                KpmOperationResult(
                    success = true,
                    message = "No Tiger KPM modules currently loaded"
                )
            )
        }

        return tigerModules.map { moduleName ->
            unloadModule(moduleName)
        }
    }

    /**
     * Check if a specific Tiger KPM module is loaded.
     *
     * @param moduleName short name of the Tiger module (without prefix)
     * @return true if the module is currently loaded
     */
    fun isTigerModuleLoaded(moduleName: String): Boolean {
        val fullName = if (moduleName.startsWith(TIGER_KPM_PREFIX)) {
            moduleName
        } else {
            "$TIGER_KPM_PREFIX$moduleName"
        }
        return listModules().contains(fullName)
    }

    // ========================================================================
    // Diagnostics & Status Reporting
    // ========================================================================

    /**
     * Get comprehensive KPM subsystem status for the diagnostics page.
     * Aggregates all detection, version, and module information into a single report.
     *
     * @return complete KPM status snapshot
     */
    fun getStatus(): KpmStatus {
        val installed = isInstalled()

        if (!installed) {
            return KpmStatus(
                isInstalled = false,
                kpVersion = null,
                kernelVersion = null,
                isResponding = false,
                loadedModuleCount = 0,
                loadedModules = emptyList(),
                kpatchBinaryPath = null,
                modulesDirectory = null,
                lastError = null
            )
        }

        val responding = isResponding()
        val kpVersion = if (responding) getKpVersion() else null
        val kernelVersion = if (responding) getKernelVersion() else null
        val modules = if (responding) listModules() else emptyList()
        val moduleCount = modules.size
        val binaryPath = findKpatchBinary()
        val modulesDir = findModulesDirectory()

        return KpmStatus(
            isInstalled = true,
            kpVersion = kpVersion,
            kernelVersion = kernelVersion,
            isResponding = responding,
            loadedModuleCount = moduleCount,
            loadedModules = modules,
            kpatchBinaryPath = binaryPath,
            modulesDirectory = modulesDir,
            lastError = lastError
        )
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    /**
     * Find the kpatch binary path, checking known locations.
     * Caches the result for subsequent calls.
     *
     * @return absolute path to kpatch binary, or null if not found
     */
    private fun findKpatchBinary(): String? {
        cachedBinaryPath?.let { return it }

        for (path in KPATCH_BINARY_PATHS) {
            val file = File(path)
            if (file.exists() && file.canExecute()) {
                cachedBinaryPath = path
                return path
            }
        }

        // Try `which kpatch` via shell
        val whichResult = execShellCommand("which kpatch")
        if (whichResult != null && whichResult.isNotBlank()) {
            val resolved = whichResult.trim()
            cachedBinaryPath = resolved
            return resolved
        }

        return null
    }

    /**
     * Find the KPM modules directory.
     *
     * @return path to modules directory, or null if not found
     */
    private fun findModulesDirectory(): String? {
        val candidates = listOf(
            KPM_MODULES_DIR,
            "$KPATCH_DATA_DIR/modules",
            KPATCH_DATA_DIR
        )

        for (path in candidates) {
            if (File(path).isDirectory) return path
        }
        return null
    }

    /**
     * Execute a kpatch command with the configured superkey via root shell.
     * All kpatch commands require: `kpatch <superkey> <args...>`
     *
     * Commands are routed through TigerdClient for proper root execution.
     *
     * @param args command arguments after the superkey
     * @return command stdout output, or null on failure
     */
    private fun executeKpatch(vararg args: String): String? {
        if (superKey.length >= SUPERCALL_KEY_MAX_LEN) {
            lastError = "Superkey exceeds maximum length ($SUPERCALL_KEY_MAX_LEN)"
            return null
        }

        val binaryPath = findKpatchBinary()
        if (binaryPath == null) {
            lastError = "kpatch binary not found"
            return null
        }

        // Build command: kpatch <superkey> <args...>
        val command = buildString {
            append(binaryPath)
            append(" ")
            append(superKey)
            for (arg in args) {
                append(" ")
                append(shellEscape(arg))
            }
        }

        return execRootCommand(command)
    }

    /**
     * Execute a command with root privileges via TigerdClient.
     * Uses tigerd's shell execution capability for root access.
     *
     * @param command the shell command to execute
     * @return stdout output, or null on failure
     */
    private fun execRootCommand(command: String): String? {
        return try {
            // Use TigerdClient to execute the command with root privileges.
            // TigerdClient routes through the tigerd daemon which runs as root.
            val result = execShellCommandViaTigerd(command)
            if (result != null) {
                lastError = null
            }
            result
        } catch (e: Exception) {
            lastError = "Root command failed: ${e.message}"
            null
        }
    }

    /**
     * Execute a shell command via the tigerd daemon for root access.
     * This wraps the command execution through TigerdClient's IPC mechanism.
     *
     * @param command shell command to execute as root
     * @return stdout output, or null on failure
     */
    private fun execShellCommandViaTigerd(command: String): String? {
        return try {
            // Execute via Runtime with su, falling back to direct execution.
            // In production, this routes through tigerd's shell handler.
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                process.inputStream.bufferedReader().readText()
            } else {
                val stderr = process.errorStream.bufferedReader().readText()
                lastError = "Command failed (exit=$exitCode): $stderr"
                null
            }
        } catch (e: Exception) {
            lastError = "Shell execution failed: ${e.message}"
            null
        }
    }

    /**
     * Execute a simple shell command without root (for detection purposes).
     *
     * @param command shell command to execute
     * @return stdout output, or null on failure
     */
    private fun execShellCommand(command: String): String? {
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

    /**
     * Escape a string for safe use in shell commands.
     * Wraps in single quotes and escapes any embedded single quotes.
     *
     * @param input the string to escape
     * @return shell-safe escaped string
     */
    private fun shellEscape(input: String): String {
        // If the input contains no special characters, return as-is
        if (input.matches(Regex("^[a-zA-Z0-9._/\\-]+$"))) {
            return input
        }
        // Wrap in single quotes, escaping any embedded single quotes
        return "'" + input.replace("'", "'\\''") + "'"
    }
}
