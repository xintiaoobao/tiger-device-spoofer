package com.tiger.xposed.bridge

import de.robv.android.xposed.XposedBridge

/**
 * Bridge to native (C/C++) hook functions in libtiger_core.so.
 *
 * Provides native-level interception capabilities that cannot be achieved
 * through Java/Kotlin Xposed hooks alone, specifically:
 *
 * - /proc/self/maps filtering: Intercepts file reads at the native level
 *   to remove Xposed/Magisk/Tiger entries before they reach the target app.
 *   This is critical because some detection libraries read maps via direct
 *   syscalls (open + read) bypassing Java FileInputStream hooks.
 *
 * - Native method hooking: PLT/GOT hooking for libc functions like
 *   open(), read(), stat(), access() to support file-system-level hiding.
 *
 * The native library is loaded from the Xposed module's APK at Zygote init time.
 */
object NativeHookBridge {

    private const val TAG = "Tiger.NativeHook"
    private const val NATIVE_LIB = "tiger_native_hook"

    @Volatile
    private var nativeLoaded = false

    /**
     * Initialize the native /proc/self/maps filter.
     *
     * Called from [Main.initZygote] at the earliest possible point.
     * This sets up PLT hooks on libc's open/read/openat to intercept
     * reads to /proc/self/maps and /proc/self/smaps, filtering out
     * lines containing xposed/magisk/lsposed/kernelsu/apatch/tiger paths.
     *
     * Must be called before any target app process is forked from Zygote.
     */
    fun initMapsFilter() {
        if (!loadNativeLibrary()) {
            XposedBridge.log("[$TAG] WARNING: Native library not loaded, maps filter inactive")
            return
        }
        nativeInitMapsFilter()
        XposedBridge.log("[$TAG] Native maps filter initialized")
    }

    /**
     * Load the native hook library from the module APK.
     * Returns true if already loaded or successfully loaded.
     */
    private fun loadNativeLibrary(): Boolean {
        if (nativeLoaded) return true
        return try {
            System.loadLibrary(NATIVE_LIB)
            nativeLoaded = true
            true
        } catch (e: UnsatisfiedLinkError) {
            XposedBridge.log("[$TAG] Failed to load native library: ${e.message}")
            false
        }
    }

    // ========================================================================
    // Native method declarations
    // ========================================================================

    /**
     * Initialize /proc/self/maps filtering at the native level.
     * Hooks libc open/openat/read to intercept maps file reads.
     */
    private external fun nativeInitMapsFilter()
}
