package com.tiger.xposed.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XposedBridge
import java.security.MessageDigest

/**
 * CrashReportBridge — Lightweight crash reporting from the Xposed module
 * (running in target app process) to the Tiger app's CrashReporter.
 *
 * Since the Xposed module runs in the target app's process, it cannot directly
 * access the Tiger app's CrashReporter singleton. Instead, this bridge:
 * 1. Sends hook exception data to the Tiger ConfigProvider via ContentResolver.call()
 * 2. The ConfigProvider forwards the exception to CrashReporter.reportHookException()
 *
 * Privacy guarantees:
 * - Target package names are SHA-256 hashed (first 8 chars) before transmission
 * - No user-identifiable information is included
 *
 * Requirements: 12.3 (Xposed hook exception capture)
 */
object CrashReportBridge {

    private const val TAG = "Tiger.CrashBridge"

    /** ContentProvider authority for Tiger config (same as ConfigBridge) */
    private const val AUTHORITY = "com.tiger.mask.config"
    private const val CRASH_URI = "content://$AUTHORITY/crash"

    /** ContentProvider call method for reporting hook exceptions */
    private const val METHOD_REPORT_HOOK_EXCEPTION = "reportHookException"

    /** Bundle keys for crash report data */
    private const val KEY_HOOK_CLASS = "hook_class"
    private const val KEY_TARGET_METHOD = "target_method"
    private const val KEY_TARGET_PKG_HASH = "target_pkg_hash"
    private const val KEY_EXCEPTION_CLASS = "exception_class"
    private const val KEY_EXCEPTION_MESSAGE = "exception_message"
    private const val KEY_STACK_TRACE = "stack_trace"

    /** Cached context from the target app (set during handleLoadPackage) */
    @Volatile
    private var appContext: Context? = null

    /**
     * Set the application context for ContentResolver access.
     * Called once during handleLoadPackage initialization.
     */
    fun setContext(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Report a hook installation or execution exception to the Tiger CrashReporter.
     *
     * This method is safe to call from any thread and will not throw exceptions.
     * If the ContentProvider is unreachable (Tiger app not running), the report
     * is silently dropped (XposedBridge.log still captures it locally).
     *
     * @param exception The exception that occurred during hook operation
     * @param hookClass The hook module class name (e.g., "DeviceMaskHook")
     * @param targetMethod The method being hooked (e.g., "Build.getSerial()")
     * @param targetPackage The target app's package name (will be hashed for privacy)
     */
    fun reportHookException(
        exception: Throwable,
        hookClass: String,
        targetMethod: String = "unknown",
        targetPackage: String = "unknown"
    ) {
        try {
            val context = appContext ?: run {
                XposedBridge.log("[$TAG] Cannot report crash: no context available")
                return
            }

            val extras = Bundle().apply {
                putString(KEY_HOOK_CLASS, hookClass)
                putString(KEY_TARGET_METHOD, targetMethod)
                putString(KEY_TARGET_PKG_HASH, hashPackageName(targetPackage))
                putString(KEY_EXCEPTION_CLASS, exception.javaClass.name)
                putString(KEY_EXCEPTION_MESSAGE, exception.message?.take(500) ?: "")
                putString(KEY_STACK_TRACE, exception.stackTraceToString().take(2000))
            }

            val uri = Uri.parse(CRASH_URI)
            context.contentResolver.call(uri, METHOD_REPORT_HOOK_EXCEPTION, null, extras)

            XposedBridge.log("[$TAG] Reported hook exception: $hookClass → ${exception.javaClass.simpleName}")
        } catch (e: Throwable) {
            // Silently fail — crash reporting should never crash the hook
            XposedBridge.log("[$TAG] Failed to report hook exception: ${e.message}")
        }
    }

    /**
     * Hash a package name using SHA-256 and return the first 8 hex characters.
     * Matches the same algorithm used by CrashReporter.hashPackageName().
     */
    private fun hashPackageName(packageName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(packageName.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }.take(8)
    }
}
