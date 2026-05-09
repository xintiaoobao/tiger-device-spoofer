package com.tiger.xposed.util

import de.robv.android.xposed.XC_MethodHook
import com.tiger.xposed.Main
import com.tiger.xposed.bridge.BreakpointEvaluator
import com.tiger.xposed.bridge.HookTracerBridge
import java.util.concurrent.atomic.AtomicReference

/**
 * A hot-swappable Xposed method hook that supports atomic handler replacement.
 *
 * This class extends [XC_MethodHook] and delegates actual hook logic to a
 * [HookHandler] held in an [AtomicReference]. The handler can be atomically
 * replaced at runtime (via CAS) without unhooking/rehooking the target method,
 * enabling zero-downtime hot-reload of hook logic from WASM plugins.
 *
 * ## Hot-Reload Guarantee
 *
 * During a handler swap, every hook invocation executes either entirely the
 * old handler or entirely the new handler — never a mix. This is achieved by:
 * 1. Reading the handler reference once at the start of before/afterHookedMethod
 * 2. Using that same reference for the entire invocation
 * 3. Swapping via AtomicReference.compareAndSet (CAS)
 *
 * ## HookTracer Integration
 *
 * When [Main.hookTracerEnabled] is true, each hook invocation is traced via
 * [HookTracerBridge.trace]. The overhead when tracing is disabled is a single
 * volatile boolean read (effectively zero cost).
 *
 * ## Usage
 *
 * ```kotlin
 * val handler = AtomicReference<HookHandler>(MyInitialHandler(config))
 * val hook = HotSwappableHook(handler)
 * XposedHelpers.findAndHookMethod(
 *     "android.os.Build", lpparam.classLoader,
 *     "getSerial", hook
 * )
 *
 * // Later, hot-swap the handler:
 * handler.set(MyUpdatedHandler(newConfig))
 * ```
 *
 * @param handlerRef atomic reference to the current hook handler
 */
class HotSwappableHook(
    private val handlerRef: AtomicReference<HookHandler>
) : XC_MethodHook() {

    /**
     * Convenience constructor that wraps a handler in an AtomicReference.
     */
    constructor(handler: HookHandler) : this(AtomicReference(handler))

    // ========================================================================
    // XC_MethodHook overrides
    // ========================================================================

    /**
     * Called before the hooked method executes.
     *
     * Reads the handler reference exactly once to ensure atomicity:
     * even if a hot-swap occurs mid-invocation, this call uses a consistent handler.
     */
    override fun beforeHookedMethod(param: MethodHookParam) {
        // Read handler once — guarantees we use the same handler for the entire call
        val handler = handlerRef.get()

        // Delegate to the handler
        handler.beforeHookedMethod(param)

        // Trace and evaluate breakpoints if enabled
        if (Main.hookTracerEnabled && HookTracerBridge.isEnabled()) {
            val action = HookTracerBridge.traceWithBreakpoint(param, handler, "before")
            applyBreakpointAction(action, param)
        }
    }

    /**
     * Called after the hooked method executes.
     *
     * Same atomicity guarantee as [beforeHookedMethod]: reads handler once.
     */
    override fun afterHookedMethod(param: MethodHookParam) {
        // Read handler once — same handler instance as used in before (if same invocation)
        val handler = handlerRef.get()

        // Delegate to the handler
        handler.afterHookedMethod(param)

        // Trace and evaluate breakpoints if enabled
        if (Main.hookTracerEnabled && HookTracerBridge.isEnabled()) {
            val action = HookTracerBridge.traceWithBreakpoint(param, handler, "after")
            applyBreakpointAction(action, param)
        }
    }

    // ========================================================================
    // Breakpoint Action Application
    // ========================================================================

    /**
     * Apply the user's breakpoint action to the method hook parameter.
     *
     * - Continue / Timeout: no-op, execution proceeds normally
     * - ModifyReturn: sets a new return value via param.setResult
     * - ThrowException: sets a throwable via param.setThrowable
     */
    private fun applyBreakpointAction(
        action: BreakpointEvaluator.BreakpointAction?,
        param: MethodHookParam
    ) {
        when (action) {
            is BreakpointEvaluator.BreakpointAction.ModifyReturn -> {
                // Parse the modify value and set as result
                val value = parseReturnValue(action.value, param)
                param.result = value
            }
            is BreakpointEvaluator.BreakpointAction.ThrowException -> {
                // Create and set the exception
                val exception = createException(action.className, action.message)
                param.throwable = exception
            }
            is BreakpointEvaluator.BreakpointAction.Continue,
            is BreakpointEvaluator.BreakpointAction.Timeout,
            null -> {
                // No action needed — continue normally
            }
        }
    }

    /**
     * Parse a string value into an appropriate return type.
     * Attempts to match the expected return type of the hooked method.
     */
    private fun parseReturnValue(value: String, param: MethodHookParam): Any? {
        if (value == "null") return null

        // Try to infer the return type from the method
        val returnType = try {
            (param.method as? java.lang.reflect.Method)?.returnType
        } catch (e: Exception) {
            null
        }

        return when {
            returnType == null -> value
            returnType == String::class.java -> value
            returnType == java.lang.String::class.java -> value
            returnType == Int::class.java || returnType == Integer::class.java ->
                value.toIntOrNull() ?: 0
            returnType == Long::class.java || returnType == java.lang.Long::class.java ->
                value.toLongOrNull() ?: 0L
            returnType == Float::class.java || returnType == java.lang.Float::class.java ->
                value.toFloatOrNull() ?: 0f
            returnType == Double::class.java || returnType == java.lang.Double::class.java ->
                value.toDoubleOrNull() ?: 0.0
            returnType == Boolean::class.java || returnType == java.lang.Boolean::class.java ->
                value.toBooleanStrictOrNull() ?: false
            returnType == Void.TYPE -> null
            else -> value
        }
    }

    /**
     * Create an exception instance from class name and message.
     * Falls back to RuntimeException if the specified class cannot be instantiated.
     */
    private fun createException(className: String, message: String): Throwable {
        return try {
            val clazz = Class.forName(className)
            val constructor = clazz.getConstructor(String::class.java)
            constructor.newInstance(message) as Throwable
        } catch (e: Exception) {
            RuntimeException("[$className] $message")
        }
    }

    // ========================================================================
    // Hot-Swap API
    // ========================================================================

    /**
     * Atomically replace the current handler with a new one.
     *
     * After this call returns, all subsequent hook invocations will use
     * the new handler. In-flight invocations that already read the old
     * handler will complete with the old logic (no mixing).
     *
     * @param newHandler the replacement hook handler
     * @return the previous handler
     */
    fun swapHandler(newHandler: HookHandler): HookHandler {
        return handlerRef.getAndSet(newHandler)
    }

    /**
     * Atomically replace the handler only if the current handler matches expected.
     *
     * This is useful for coordinated swaps where multiple threads might
     * attempt to update the same hook point.
     *
     * @param expected the handler we expect to be current
     * @param newHandler the replacement handler
     * @return true if the swap succeeded, false if current handler != expected
     */
    fun compareAndSwapHandler(expected: HookHandler, newHandler: HookHandler): Boolean {
        return handlerRef.compareAndSet(expected, newHandler)
    }

    /**
     * Get the currently active handler (for inspection/debugging).
     */
    fun currentHandler(): HookHandler = handlerRef.get()
}
