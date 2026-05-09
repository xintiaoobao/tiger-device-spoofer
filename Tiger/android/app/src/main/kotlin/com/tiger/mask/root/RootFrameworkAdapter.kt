package com.tiger.mask.root

/**
 * Unified interface for interacting with different Android root frameworks.
 *
 * Each root framework (Magisk, KernelSU, KernelPatch, APatch) implements this
 * interface to provide a consistent API for module management, command execution,
 * and capability querying. This abstraction allows Tiger to operate transparently
 * across all supported root solutions without framework-specific code in the
 * upper layers.
 *
 * Implementations:
 * - [MagiskAdapter] — Magisk (magiskd socket, Magisk modules)
 * - [KernelSUAdapter] — KernelSU (ksud, KSU modules)
 * - [KernelPatchAdapter] — KernelPatch (kpatch CLI, KPM modules)
 * - [APatchAdapter] — APatch (apd, APatch modules)
 *
 * @see RootFrameworkManager for detection and lifecycle management
 * @see Capability for queryable framework features
 */
interface RootFrameworkAdapter {

    /** The type of root framework this adapter represents */
    val frameworkType: FrameworkType

    /** Framework version string (e.g. "27.0" for Magisk, "0.12.3" for KernelPatch) */
    val version: String

    /** Set of capabilities supported by this framework on the current device */
    val capabilities: Set<Capability>

    /**
     * Install a module into the root framework.
     *
     * @param modulePath absolute path to the module file (ZIP for Magisk/KSU/APatch, KPM for KernelPatch)
     * @param verifyHash optional SHA-256 hash to verify module integrity before installation.
     *                   If provided and the hash doesn't match, installation is rejected with [IntegrityException].
     * @return [Result.success] if the module was installed, [Result.failure] with the error otherwise
     */
    suspend fun installModule(modulePath: String, verifyHash: String? = null): Result<Unit>

    /**
     * Uninstall/remove a module from the root framework.
     *
     * @param moduleId the unique identifier of the module to remove
     * @return [Result.success] if the module was removed, [Result.failure] with the error otherwise
     */
    suspend fun uninstallModule(moduleId: String): Result<Unit>

    /**
     * List all modules currently installed in the root framework.
     *
     * @return [Result] containing the list of [ModuleInfo] for all installed modules,
     *         or a failure if the listing could not be performed
     */
    suspend fun listModules(): Result<List<ModuleInfo>>

    /**
     * Execute a shell command with root privileges via this framework's su binary.
     *
     * @param command the shell command to execute
     * @return [Result] containing [CommandOutput] with exit code, stdout, and stderr
     */
    suspend fun executeCommand(command: String): Result<CommandOutput>

    /**
     * Get the absolute path to this framework's su binary.
     *
     * @return absolute path to the su binary (e.g. "/data/adb/magisk/su", "/data/adb/ksu/bin/su")
     */
    fun getSuBinaryPath(): String
}
