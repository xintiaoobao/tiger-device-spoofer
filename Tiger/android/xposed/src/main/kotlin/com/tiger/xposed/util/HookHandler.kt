package com.tiger.xposed.util

import de.robv.android.xposed.XC_MethodHook

/**
 * Abstract base class for all Tiger hook handlers.
 *
 * Hook handlers encapsulate the logic for intercepting a specific method.
 * They are designed to be hot-swappable: a running hook can have its handler
 * atomically replaced without unhooking/rehooking the target method.
 *
 * Subclasses implement [beforeHookedMethod] and/or [afterHookedMethod]
 * to modify method behavior. The default implementations are no-ops,
 * so subclasses only need to override the phase they care about.
 *
 * Thread safety: Handlers may be called concurrently from multiple threads.
 * Implementations must be thread-safe (no mutable shared state without synchronization).
 */
abstract class HookHandler {

    /**
     * Called before the hooked method executes.
     *
     * Use [XC_MethodHook.MethodHookParam.setResult] to short-circuit the method
     * (prevent original execution and return a custom value).
     *
     * @param param the method hook parameter containing args, thisObject, etc.
     */
    open fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
        // Default: no-op — subclasses override as needed
    }

    /**
     * Called after the hooked method executes (or after beforeHookedMethod
     * short-circuits it).
     *
     * Use [XC_MethodHook.MethodHookParam.setResult] to replace the return value.
     * Use [XC_MethodHook.MethodHookParam.getResult] to read the original return value.
     *
     * @param param the method hook parameter containing result, args, thisObject, etc.
     */
    open fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
        // Default: no-op — subclasses override as needed
    }

    /**
     * Human-readable name for this handler, used in trace logs.
     * Defaults to the simple class name.
     */
    open val handlerName: String
        get() = this::class.java.simpleName
}
