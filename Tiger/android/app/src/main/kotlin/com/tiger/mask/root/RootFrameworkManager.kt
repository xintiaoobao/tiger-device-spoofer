package com.tiger.mask.root

import java.io.File

/**
 * Central manager for detecting and accessing the active root framework.
 *
 * Implements a priority-based detection chain that probes for root frameworks
 * in the following order:
 *
 * 1. **Magisk** — `/data/adb/magisk`
 * 2. **KernelSU** — `/data/adb/ksu`
 * 3. **KernelPatch** — `/data/adb/kpatch`
 * 4. **APatch** — `/data/adb/apatch`
 *
 * If none are found, [detect] throws [NoRootException].
 *
 * Usage:
 * ```kotlin
 * val manager = RootFrameworkManager()
 * val adapter = manager.detect() // throws NoRootException if no root
 * println("Detected: ${adapter.frameworkType} v${adapter.version}")
 * println("Capabilities: ${adapter.capabilities}")
 *
 * // Use the adapter
 * val modules = adapter.listModules().getOrThrow()
 * adapter.executeCommand("id").onSuccess { output ->
 *     println("uid: ${output.stdout}")
 * }
 * ```
 *
 * The detection priority is chosen to match the most common deployment scenario:
 * Magisk is the most widely used root framework, followed by KernelSU, then the
 * newer KernelPatch and APatch. This order ensures that if multiple framework
 * artifacts coexist (e.g., APatch may leave Magisk-compatible paths), the primary
 * framework is correctly identified.
 *
 * @see RootFrameworkAdapter for the unified API exposed by detected frameworks
 * @see FrameworkType for the enumeration of supported frameworks
 */
class RootFrameworkManager {

    companion object {
        /** Detection path for Magisk */
        internal const val MAGISK_PATH = "/data/adb/magisk"

        /** Detection path for KernelSU */
        internal const val KERNELSU_PATH = "/data/adb/ksu"

        /** Detection path for KernelPatch */
        internal const val KERNELPATCH_PATH = "/data/adb/kpatch"

        /** Detection path for APatch */
        internal const val APATCH_PATH = "/data/adb/apatch"
    }

    /** The currently active adapter, set after [detect] is called */
    private var activeAdapter: RootFrameworkAdapter? = null

    /**
     * Detect the active root framework by probing known filesystem paths.
     *
     * Detection priority: Magisk → KernelSU → KernelPatch → APatch
     *
     * @return the [RootFrameworkAdapter] for the detected framework
     * @throws NoRootException if no supported root framework is detected
     */
    fun detect(): RootFrameworkAdapter {
        val adapter = when {
            File(MAGISK_PATH).exists() -> MagiskAdapter()
            File(KERNELSU_PATH).exists() -> KernelSUAdapter()
            File(KERNELPATCH_PATH).exists() -> KernelPatchAdapter()
            File(APATCH_PATH).exists() -> APatchAdapter()
            else -> throw NoRootException(
                "No supported root framework detected. " +
                    "Supported frameworks: Magisk, KernelSU, KernelPatch, APatch. " +
                    "Please install one of these root solutions."
            )
        }
        activeAdapter = adapter
        return adapter
    }

    /**
     * Get the previously detected framework adapter.
     *
     * @return the active [RootFrameworkAdapter]
     * @throws IllegalStateException if [detect] has not been called yet
     */
    fun getActiveFramework(): RootFrameworkAdapter =
        activeAdapter ?: throw IllegalStateException(
            "No active framework. Call detect() first to probe for root frameworks."
        )

    /**
     * Check whether a root framework has been detected.
     *
     * @return true if [detect] has been called and found a framework
     */
    fun isDetected(): Boolean = activeAdapter != null

    /**
     * Reset the detected framework state.
     * Useful for re-detection after framework installation/removal.
     */
    fun reset() {
        activeAdapter = null
    }
}
