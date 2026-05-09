package com.tiger.xposed.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Conditional breakpoint evaluator for the HookTracer system.
 *
 * Implements a lightweight SpEL-like expression language for defining breakpoint
 * conditions on hook calls. When a condition matches, the calling thread is frozen
 * (via Object.wait()) and the Tiger app UI is notified via ContentProvider. The user
 * can then choose to Continue, Modify the return value, or Throw an exception.
 *
 * ## Expression Language
 *
 * Supported expressions (SpEL-like subset):
 * - `args[N] == 'value'`       — Nth argument equals string value
 * - `args[N] != 'value'`       — Nth argument does not equal string value
 * - `args[N] == null`          — Nth argument is null
 * - `args[N] != null`          — Nth argument is not null
 * - `args.length == N`         — Argument count equals N
 * - `result == 'value'`        — Return value equals string value
 * - `result != null`           — Return value is not null
 * - `result == null`           — Return value is null
 * - `method == 'methodName'`   — Target method name matches
 * - `class == 'className'`     — Target class name matches
 * - `caller == 'callerClass'`  — Caller class matches (contains)
 * - `args[N].contains('sub')`  — Nth argument (as string) contains substring
 * - `result.contains('sub')`   — Return value (as string) contains substring
 * - `args[N] > N`              — Numeric comparison (>, <, >=, <=)
 * - `true`                     — Always match (unconditional breakpoint)
 *
 * Compound expressions:
 * - `expr1 && expr2`           — Logical AND
 * - `expr1 || expr2`           — Logical OR
 *
 * ## Thread Freezing
 *
 * When a breakpoint condition matches:
 * 1. The calling thread is frozen using `Object.wait()` on a per-breakpoint lock
 * 2. The Tiger app is notified via ContentProvider call (METHOD_BREAKPOINT_HIT)
 * 3. The thread waits for user action or 60-second timeout
 * 4. On timeout, auto-continues to prevent permanent freezes
 *
 * ## User Actions
 *
 * - **Continue**: Resume execution normally
 * - **Modify Return**: Set a new return value (param.setResult)
 * - **Throw Exception**: Throw a specified exception (param.setThrowable)
 *
 * Requirements: 27.7
 */
object BreakpointEvaluator {

    private const val TAG = "Tiger.Breakpoint"

    /** ContentProvider authority */
    private const val AUTHORITY = "com.tiger.mask.config"
    private const val CONFIG_URI = "content://$AUTHORITY/tracer"

    /** ContentProvider call method for breakpoint hit notification */
    private const val METHOD_BREAKPOINT_HIT = "breakpointHit"

    /** ContentProvider call method for breakpoint action response */
    private const val METHOD_BREAKPOINT_ACTION = "getBreakpointAction"

    /** Bundle keys for breakpoint notification */
    private const val KEY_BREAKPOINT_ID = "breakpoint_id"
    private const val KEY_HIT_ID = "hit_id"
    private const val KEY_TARGET_PKG = "target_pkg"
    private const val KEY_TARGET_CLASS = "target_class"
    private const val KEY_TARGET_METHOD = "target_method"
    private const val KEY_CALLER_CLASS = "caller_class"
    private const val KEY_ARGS_PREVIEW = "args_preview"
    private const val KEY_RESULT_PREVIEW = "result_preview"
    private const val KEY_THREAD_NAME = "thread_name"
    private const val KEY_TIMESTAMP = "timestamp"
    private const val KEY_CONDITION = "condition"
    private const val KEY_PHASE = "phase"

    /** Bundle keys for user action response */
    private const val KEY_ACTION = "action"
    private const val KEY_MODIFY_VALUE = "modify_value"
    private const val KEY_EXCEPTION_CLASS = "exception_class"
    private const val KEY_EXCEPTION_MESSAGE = "exception_message"

    /** User action constants */
    const val ACTION_CONTINUE = "continue"
    const val ACTION_MODIFY_RETURN = "modify_return"
    const val ACTION_THROW = "throw_exception"
    const val ACTION_TIMEOUT = "timeout"

    /** Maximum wait time before auto-continue (60 seconds) */
    private const val BREAKPOINT_TIMEOUT_MS = 60_000L

    /** Poll interval for checking user action response (500ms) */
    private const val POLL_INTERVAL_MS = 500L

    /** Monotonically increasing hit ID for unique identification */
    private val hitIdCounter = AtomicLong(0)

    /**
     * Active breakpoints: breakpointId -> BreakpointDefinition.
     * Thread-safe for concurrent add/remove/evaluate operations.
     */
    private val breakpoints = ConcurrentHashMap<String, BreakpointDefinition>()

    /**
     * Pending breakpoint hits awaiting user action: hitId -> BreakpointHitState.
     * Used to coordinate between the frozen thread and the UI action response.
     */
    private val pendingHits = ConcurrentHashMap<Long, BreakpointHitState>()

    /** Target package name (set during initialization) */
    @Volatile
    private var targetPackageName: String = ""

    // ========================================================================
    // Data Classes
    // ========================================================================

    /**
     * Definition of a conditional breakpoint.
     *
     * @param id unique identifier for this breakpoint
     * @param condition the expression to evaluate (SpEL-like)
     * @param targetMethod optional: only trigger on this method name (null = any)
     * @param targetClass optional: only trigger on this class name (null = any)
     * @param phase "before", "after", or "both" — when to evaluate
     * @param enabled whether this breakpoint is currently active
     * @param hitCount number of times this breakpoint has been hit
     */
    data class BreakpointDefinition(
        val id: String,
        val condition: String,
        val targetMethod: String? = null,
        val targetClass: String? = null,
        val phase: String = "both",
        val enabled: Boolean = true,
        val hitCount: AtomicLong = AtomicLong(0)
    )

    /**
     * State of a breakpoint hit that is waiting for user action.
     * The frozen thread waits on [lock] until [action] is set.
     */
    class BreakpointHitState(
        val hitId: Long,
        val breakpointId: String,
        val lock: Object = Object(),
        @Volatile var action: String = "",
        @Volatile var modifyValue: String? = null,
        @Volatile var exceptionClass: String? = null,
        @Volatile var exceptionMessage: String? = null,
        @Volatile var resolved: Boolean = false
    )

    /**
     * Context for evaluating breakpoint conditions.
     * Captures all relevant information about the current hook call.
     */
    data class EvalContext(
        val methodName: String,
        val className: String,
        val callerClass: String,
        val args: Array<Any?>?,
        val result: Any?,
        val phase: String,
        val throwable: Throwable?
    )

    /**
     * Result of a breakpoint evaluation and user action.
     */
    sealed class BreakpointAction {
        /** Continue execution normally */
        object Continue : BreakpointAction()

        /** Modify the return value */
        data class ModifyReturn(val value: String) : BreakpointAction()

        /** Throw an exception */
        data class ThrowException(val className: String, val message: String) : BreakpointAction()

        /** Timed out waiting for user action (auto-continue) */
        object Timeout : BreakpointAction()
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Initialize the breakpoint evaluator for the target package.
     * Called from HookTracerBridge.installTracer or Main.handleLoadPackage.
     */
    fun initialize(targetPkg: String) {
        targetPackageName = targetPkg
        log("BreakpointEvaluator initialized for $targetPkg")
    }

    /**
     * Add a new breakpoint at runtime.
     *
     * @param id unique breakpoint identifier
     * @param condition SpEL-like expression string
     * @param targetMethod optional method name filter
     * @param targetClass optional class name filter
     * @param phase "before", "after", or "both"
     * @return true if added successfully, false if ID already exists
     */
    fun addBreakpoint(
        id: String,
        condition: String,
        targetMethod: String? = null,
        targetClass: String? = null,
        phase: String = "both"
    ): Boolean {
        if (breakpoints.containsKey(id)) {
            log("Breakpoint $id already exists, use removeBreakpoint first")
            return false
        }

        val bp = BreakpointDefinition(
            id = id,
            condition = condition,
            targetMethod = targetMethod,
            targetClass = targetClass,
            phase = phase
        )
        breakpoints[id] = bp
        log("Breakpoint added: id=$id, condition='$condition', method=$targetMethod, class=$targetClass, phase=$phase")
        return true
    }

    /**
     * Remove a breakpoint by ID.
     *
     * @param id the breakpoint identifier to remove
     * @return true if removed, false if not found
     */
    fun removeBreakpoint(id: String): Boolean {
        val removed = breakpoints.remove(id)
        if (removed != null) {
            log("Breakpoint removed: id=$id")
            return true
        }
        return false
    }

    /**
     * Remove all breakpoints.
     */
    fun clearBreakpoints() {
        val count = breakpoints.size
        breakpoints.clear()
        log("All breakpoints cleared ($count removed)")
    }

    /**
     * Get all currently defined breakpoints.
     */
    fun getBreakpoints(): List<BreakpointDefinition> {
        return breakpoints.values.toList()
    }

    /**
     * Check if any breakpoints are defined (fast path for skip).
     */
    fun hasBreakpoints(): Boolean {
        return breakpoints.isNotEmpty()
    }

    /**
     * Evaluate all breakpoints against the current hook call context.
     * If a breakpoint condition matches, freezes the calling thread and
     * notifies the UI.
     *
     * This is the main entry point called from HookTracerBridge or HotSwappableHook.
     *
     * @param param the Xposed method hook parameter
     * @param phase "before" or "after"
     * @return [BreakpointAction] indicating what the user chose, or null if no breakpoint matched
     */
    fun evaluateAndFreeze(
        param: XC_MethodHook.MethodHookParam,
        phase: String
    ): BreakpointAction? {
        if (breakpoints.isEmpty()) return null

        // Build evaluation context
        val evalCtx = buildEvalContext(param, phase)

        // Check each breakpoint
        for ((_, bp) in breakpoints) {
            if (!bp.enabled) continue

            // Phase filter
            if (bp.phase != "both" && bp.phase != phase) continue

            // Quick method/class filter before expensive expression evaluation
            if (bp.targetMethod != null && bp.targetMethod != evalCtx.methodName) continue
            if (bp.targetClass != null && bp.targetClass != evalCtx.className) continue

            // Evaluate the condition expression
            val matches = try {
                evaluateExpression(bp.condition, evalCtx)
            } catch (e: Exception) {
                logError("Expression evaluation failed for breakpoint ${bp.id}: '${bp.condition}'", e)
                false
            }

            if (matches) {
                bp.hitCount.incrementAndGet()
                log("Breakpoint HIT: id=${bp.id}, condition='${bp.condition}', " +
                    "method=${evalCtx.className}.${evalCtx.methodName}, phase=$phase")

                // Freeze thread and wait for user action
                return freezeAndWaitForAction(bp, evalCtx, param)
            }
        }

        return null
    }

    /**
     * Resolve a pending breakpoint hit with a user action.
     * Called from the Tiger app side (via ContentProvider response or direct call).
     *
     * @param hitId the unique hit identifier
     * @param action one of ACTION_CONTINUE, ACTION_MODIFY_RETURN, ACTION_THROW
     * @param modifyValue the new return value (for ACTION_MODIFY_RETURN)
     * @param exceptionClass the exception class name (for ACTION_THROW)
     * @param exceptionMessage the exception message (for ACTION_THROW)
     */
    fun resolveBreakpointHit(
        hitId: Long,
        action: String,
        modifyValue: String? = null,
        exceptionClass: String? = null,
        exceptionMessage: String? = null
    ) {
        val hitState = pendingHits[hitId] ?: run {
            log("resolveBreakpointHit: Hit $hitId not found (may have timed out)")
            return
        }

        synchronized(hitState.lock) {
            hitState.action = action
            hitState.modifyValue = modifyValue
            hitState.exceptionClass = exceptionClass
            hitState.exceptionMessage = exceptionMessage
            hitState.resolved = true
            hitState.lock.notifyAll()
        }

        log("Breakpoint hit $hitId resolved with action: $action")
    }

    // ========================================================================
    // Thread Freezing
    // ========================================================================

    /**
     * Freeze the current thread and wait for user action from the UI.
     *
     * Flow:
     * 1. Create a BreakpointHitState with a unique hitId
     * 2. Notify the Tiger app via ContentProvider (METHOD_BREAKPOINT_HIT)
     * 3. Wait on the lock object with 60-second timeout
     * 4. On wake (user action or timeout), return the appropriate action
     *
     * @param bp the breakpoint that was hit
     * @param evalCtx the evaluation context
     * @param param the Xposed method hook parameter
     * @return the user's chosen action
     */
    private fun freezeAndWaitForAction(
        bp: BreakpointDefinition,
        evalCtx: EvalContext,
        param: XC_MethodHook.MethodHookParam
    ): BreakpointAction {
        val hitId = hitIdCounter.incrementAndGet()
        val hitState = BreakpointHitState(
            hitId = hitId,
            breakpointId = bp.id
        )
        pendingHits[hitId] = hitState

        // Notify the Tiger app UI about the breakpoint hit
        notifyBreakpointHit(hitId, bp, evalCtx)

        // Freeze the calling thread
        val startTime = System.currentTimeMillis()
        var action: BreakpointAction = BreakpointAction.Timeout

        synchronized(hitState.lock) {
            var remainingMs = BREAKPOINT_TIMEOUT_MS

            while (!hitState.resolved && remainingMs > 0) {
                try {
                    hitState.lock.wait(minOf(remainingMs, POLL_INTERVAL_MS))
                } catch (e: InterruptedException) {
                    log("Breakpoint wait interrupted for hit $hitId")
                    Thread.currentThread().interrupt()
                    break
                }

                val elapsed = System.currentTimeMillis() - startTime
                remainingMs = BREAKPOINT_TIMEOUT_MS - elapsed
            }

            // Determine the action
            action = if (hitState.resolved) {
                when (hitState.action) {
                    ACTION_CONTINUE -> BreakpointAction.Continue
                    ACTION_MODIFY_RETURN -> BreakpointAction.ModifyReturn(
                        hitState.modifyValue ?: "null"
                    )
                    ACTION_THROW -> BreakpointAction.ThrowException(
                        hitState.exceptionClass ?: "java.lang.RuntimeException",
                        hitState.exceptionMessage ?: "Breakpoint: exception injected by user"
                    )
                    else -> BreakpointAction.Continue
                }
            } else {
                // Timeout — auto-continue
                log("Breakpoint hit $hitId timed out after ${BREAKPOINT_TIMEOUT_MS}ms, auto-continuing")
                BreakpointAction.Timeout
            }
        }

        // Cleanup
        pendingHits.remove(hitId)

        val elapsed = System.currentTimeMillis() - startTime
        log("Breakpoint hit $hitId resolved: action=${action::class.simpleName}, frozenFor=${elapsed}ms")

        return action
    }

    // ========================================================================
    // ContentProvider Notification
    // ========================================================================

    /**
     * Notify the Tiger app that a breakpoint was hit.
     * Sends trace details via ContentProvider call so the UI can display
     * the breakpoint dialog with Continue/Modify/Throw options.
     */
    private fun notifyBreakpointHit(
        hitId: Long,
        bp: BreakpointDefinition,
        evalCtx: EvalContext
    ) {
        val context = getHookContext() ?: run {
            logError("Cannot notify breakpoint hit: no context available")
            return
        }

        try {
            val uri = Uri.parse(CONFIG_URI)
            val extras = Bundle().apply {
                putLong(KEY_HIT_ID, hitId)
                putString(KEY_BREAKPOINT_ID, bp.id)
                putString(KEY_TARGET_PKG, targetPackageName)
                putString(KEY_TARGET_CLASS, evalCtx.className)
                putString(KEY_TARGET_METHOD, evalCtx.methodName)
                putString(KEY_CALLER_CLASS, evalCtx.callerClass)
                putString(KEY_ARGS_PREVIEW, summarizeArgs(evalCtx.args))
                putString(KEY_RESULT_PREVIEW, summarizeValue(evalCtx.result))
                putString(KEY_THREAD_NAME, Thread.currentThread().name)
                putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                putString(KEY_CONDITION, bp.condition)
                putString(KEY_PHASE, evalCtx.phase)
            }

            context.contentResolver.call(
                uri,
                METHOD_BREAKPOINT_HIT,
                null,
                extras
            )

            log("Notified UI of breakpoint hit: hitId=$hitId, bp=${bp.id}")
        } catch (e: Exception) {
            logError("Failed to notify breakpoint hit via ContentProvider", e)
        }
    }

    // ========================================================================
    // Expression Evaluation Engine
    // ========================================================================

    /**
     * Evaluate a SpEL-like expression against the hook call context.
     *
     * Supports:
     * - Simple comparisons: ==, !=, >, <, >=, <=
     * - String method: .contains('...')
     * - Null checks: == null, != null
     * - Array access: args[N]
     * - Compound: && (AND), || (OR)
     * - Literal: true, false
     *
     * @param expression the condition expression string
     * @param ctx the evaluation context
     * @return true if the condition is satisfied
     */
    internal fun evaluateExpression(expression: String, ctx: EvalContext): Boolean {
        val trimmed = expression.trim()

        // Handle compound expressions (split on || first, then &&)
        if (trimmed.contains("||")) {
            return trimmed.split("||").any { part ->
                evaluateExpression(part.trim(), ctx)
            }
        }
        if (trimmed.contains("&&")) {
            return trimmed.split("&&").all { part ->
                evaluateExpression(part.trim(), ctx)
            }
        }

        // Literal booleans
        if (trimmed == "true") return true
        if (trimmed == "false") return false

        // .contains() method call
        val containsPattern = Regex("""^(.+?)\.contains\(\s*'([^']*)'\s*\)$""")
        containsPattern.matchEntire(trimmed)?.let { match ->
            val target = resolveValue(match.groupValues[1].trim(), ctx)
            val substring = match.groupValues[2]
            return target?.toString()?.contains(substring) == true
        }

        // Comparison operators: ==, !=, >=, <=, >, <
        val comparisonPattern = Regex("""^(.+?)\s*(==|!=|>=|<=|>|<)\s*(.+)$""")
        comparisonPattern.matchEntire(trimmed)?.let { match ->
            val leftExpr = match.groupValues[1].trim()
            val operator = match.groupValues[2]
            val rightExpr = match.groupValues[3].trim()

            val leftValue = resolveValue(leftExpr, ctx)
            val rightValue = resolveValue(rightExpr, ctx)

            return compareValues(leftValue, operator, rightValue)
        }

        // If nothing matched, treat as false
        logError("Unrecognized expression: '$trimmed'")
        return false
    }

    /**
     * Resolve a value reference from the expression to an actual value.
     *
     * Supported references:
     * - args[N]        → param.args[N]
     * - args.length    → param.args.size
     * - result         → param.result
     * - method         → method name
     * - class          → class name
     * - caller         → caller class
     * - 'string'       → string literal
     * - null           → null
     * - numeric        → parsed number
     */
    private fun resolveValue(expr: String, ctx: EvalContext): Any? {
        val trimmed = expr.trim()

        // Null literal
        if (trimmed == "null") return null

        // String literal (single-quoted)
        if (trimmed.startsWith("'") && trimmed.endsWith("'")) {
            return trimmed.substring(1, trimmed.length - 1)
        }

        // Double-quoted string literal
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length - 1)
        }

        // args[N] — array element access
        val argsIndexPattern = Regex("""^args\[(\d+)]$""")
        argsIndexPattern.matchEntire(trimmed)?.let { match ->
            val index = match.groupValues[1].toInt()
            val args = ctx.args ?: return null
            return if (index in args.indices) args[index] else null
        }

        // args.length — argument count
        if (trimmed == "args.length") {
            return ctx.args?.size ?: 0
        }

        // result — return value
        if (trimmed == "result") {
            return ctx.result
        }

        // method — target method name
        if (trimmed == "method") {
            return ctx.methodName
        }

        // class — target class name
        if (trimmed == "class") {
            return ctx.className
        }

        // caller — caller class
        if (trimmed == "caller") {
            return ctx.callerClass
        }

        // Boolean literals
        if (trimmed == "true") return true
        if (trimmed == "false") return false

        // Numeric literal (integer or floating point)
        trimmed.toLongOrNull()?.let { return it }
        trimmed.toDoubleOrNull()?.let { return it }

        // Unknown reference — return as-is string for comparison
        return trimmed
    }

    /**
     * Compare two values using the specified operator.
     */
    private fun compareValues(left: Any?, operator: String, right: Any?): Boolean {
        return when (operator) {
            "==" -> valuesEqual(left, right)
            "!=" -> !valuesEqual(left, right)
            ">" -> numericCompare(left, right) > 0
            "<" -> numericCompare(left, right) < 0
            ">=" -> numericCompare(left, right) >= 0
            "<=" -> numericCompare(left, right) <= 0
            else -> false
        }
    }

    /**
     * Check equality between two values with type coercion.
     * Handles null, String, Number comparisons gracefully.
     */
    private fun valuesEqual(left: Any?, right: Any?): Boolean {
        // Both null
        if (left == null && right == null) return true
        // One null
        if (left == null || right == null) return false

        // Direct equality
        if (left == right) return true

        // String comparison (toString for non-string values)
        val leftStr = left.toString()
        val rightStr = right.toString()
        if (leftStr == rightStr) return true

        // Numeric comparison attempt
        val leftNum = toNumber(left)
        val rightNum = toNumber(right)
        if (leftNum != null && rightNum != null) {
            return leftNum.toDouble() == rightNum.toDouble()
        }

        return false
    }

    /**
     * Numeric comparison between two values.
     * Returns negative if left < right, 0 if equal, positive if left > right.
     * Returns 0 if comparison is not possible.
     */
    private fun numericCompare(left: Any?, right: Any?): Int {
        val leftNum = toNumber(left) ?: return 0
        val rightNum = toNumber(right) ?: return 0
        return leftNum.toDouble().compareTo(rightNum.toDouble())
    }

    /**
     * Attempt to convert a value to a Number.
     */
    private fun toNumber(value: Any?): Number? {
        return when (value) {
            null -> null
            is Number -> value
            is String -> value.toLongOrNull() ?: value.toDoubleOrNull()
            else -> value.toString().toLongOrNull() ?: value.toString().toDoubleOrNull()
        }
    }

    // ========================================================================
    // Context Building
    // ========================================================================

    /**
     * Build an evaluation context from the Xposed method hook parameter.
     */
    private fun buildEvalContext(
        param: XC_MethodHook.MethodHookParam,
        phase: String
    ): EvalContext {
        val methodName = param.method.name
        val className = param.method.declaringClass.name
        val callerClass = extractCallerInfo()

        return EvalContext(
            methodName = methodName,
            className = className,
            callerClass = callerClass,
            args = param.args,
            result = if (phase == "after") param.result else null,
            phase = phase,
            throwable = param.throwable
        )
    }

    /**
     * Extract caller information from the current stack trace.
     * Skips Xposed/Tiger framework frames to find the actual caller.
     */
    private fun extractCallerInfo(): String {
        val stackTrace = Thread.currentThread().stackTrace
        for (i in 4 until minOf(stackTrace.size, 20)) {
            val frame = stackTrace[i]
            val className = frame.className
            if (className.startsWith("com.tiger.xposed") ||
                className.startsWith("de.robv.android.xposed") ||
                className.startsWith("LSPHooker_")
            ) continue
            return "${frame.className}.${frame.methodName}"
        }
        return "unknown"
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /**
     * Summarize method arguments for the breakpoint notification.
     */
    private fun summarizeArgs(args: Array<Any?>?): String {
        if (args == null || args.isEmpty()) return "()"
        val sb = StringBuilder(256)
        sb.append('(')
        for (i in args.indices) {
            if (i > 0) sb.append(", ")
            if (sb.length > 200) {
                sb.append("...")
                break
            }
            val arg = args[i]
            when (arg) {
                null -> sb.append("null")
                is String -> {
                    sb.append('"')
                    sb.append(arg.take(50))
                    if (arg.length > 50) sb.append("...")
                    sb.append('"')
                }
                is ByteArray -> sb.append("byte[${arg.size}]")
                is Number -> sb.append(arg)
                is Boolean -> sb.append(arg)
                is Array<*> -> sb.append("Array[${arg.size}]")
                is Collection<*> -> sb.append("${arg.javaClass.simpleName}[${arg.size}]")
                else -> sb.append("${arg.javaClass.simpleName}@${arg.hashCode().toString(16)}")
            }
        }
        sb.append(')')
        return sb.toString()
    }

    /**
     * Summarize a value for the breakpoint notification.
     */
    private fun summarizeValue(value: Any?): String {
        return when (value) {
            null -> "null"
            is String -> "\"${value.take(100)}${if (value.length > 100) "..." else ""}\""
            is ByteArray -> "byte[${value.size}]"
            is Number -> value.toString()
            is Boolean -> value.toString()
            is Array<*> -> "Array[${value.size}]"
            is Collection<*> -> "${value.javaClass.simpleName}[${value.size}]"
            else -> "${value.javaClass.simpleName}@${value.hashCode().toString(16)}"
        }
    }

    /**
     * Get an Android Context from the hooked application process.
     */
    private fun getHookContext(): Context? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApp = activityThread.getMethod("currentApplication")
            currentApp.invoke(null) as? Context
        } catch (e: Exception) {
            null
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Exception? = null) {
        if (e != null) {
            XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
        } else {
            XposedBridge.log("[$TAG] ERROR: $message")
        }
    }

    private fun logError(message: String) {
        XposedBridge.log("[$TAG] ERROR: $message")
    }
}
