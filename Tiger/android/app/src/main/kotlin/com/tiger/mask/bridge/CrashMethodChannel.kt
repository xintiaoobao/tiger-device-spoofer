package com.tiger.mask.bridge

import android.util.Log
import com.tencent.bugly.crashreport.CrashReport
import com.tiger.mask.crash.CrashReporter
import com.tiger.mask.crash.PiiSanitizer
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * CrashMethodChannel — Flutter ↔ Native bridge for crash reporting.
 *
 * Receives Flutter/Dart exceptions from the Flutter error handlers
 * (FlutterError.onError, runZonedGuarded, PlatformDispatcher.onError)
 * and forwards them to the Bugly SDK via CrashReporter.
 *
 * All crash messages are PII-sanitized before being sent to Bugly.
 *
 * Channel name: "com.tiger.mask/crash"
 *
 * Methods:
 * - reportFlutterException: Report a Flutter framework or Dart async exception
 *   Args: { exception: String, stackTrace: String, library: String, context: String }
 *
 * Requirements: 12.1 (Flutter UI layer crash capture)
 */
class CrashMethodChannel(
    private val messenger: BinaryMessenger
) : MethodChannel.MethodCallHandler {

    companion object {
        private const val TAG = "Tiger.CrashChannel"
        const val CHANNEL_NAME = "com.tiger.mask/crash"
    }

    private val channel = MethodChannel(messenger, CHANNEL_NAME)

    /**
     * Register this handler with the MethodChannel.
     * Call this during Flutter engine initialization alongside TigerMethodChannel.
     */
    fun register() {
        channel.setMethodCallHandler(this)
        Log.d(TAG, "CrashMethodChannel registered")
    }

    /**
     * Unregister the handler. Call during cleanup/dispose.
     */
    fun unregister() {
        channel.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "reportFlutterException" -> handleReportFlutterException(call, result)
            else -> result.notImplemented()
        }
    }

    /**
     * Handle a Flutter exception report.
     *
     * Extracts exception details, sanitizes PII, and posts to Bugly SDK
     * as a caught exception with Flutter-specific context tags.
     *
     * @param call MethodCall with args: exception, stackTrace, library, context
     * @param result MethodChannel.Result to acknowledge receipt
     */
    private fun handleReportFlutterException(call: MethodCall, result: MethodChannel.Result) {
        try {
            val exceptionStr = call.argument<String>("exception") ?: "Unknown Flutter exception"
            val stackTrace = call.argument<String>("stackTrace") ?: ""
            val library = call.argument<String>("library") ?: "unknown"
            val context = call.argument<String>("context") ?: ""

            // Sanitize PII from exception message and stack trace (Requirement 12.5)
            val sanitizedException = PiiSanitizer.sanitize(exceptionStr)
            val sanitizedStack = PiiSanitizer.sanitize(stackTrace)
            val sanitizedContext = PiiSanitizer.sanitize(context)

            // Create a synthetic exception for Bugly
            val flutterException = FlutterCrashException(
                "$sanitizedException\n\nStack Trace:\n$sanitizedStack"
            )

            // Add Flutter-specific context tags
            CrashReport.putUserData("flutter_library", library)
            CrashReport.putUserData("flutter_context", sanitizedContext)
            CrashReport.putUserData("crash_source", "flutter_ui")

            // Post to Bugly as a caught exception (Requirement 12.1)
            CrashReport.postCatchedException(flutterException)

            Log.d(TAG, "Reported Flutter exception: library=$library, error=${sanitizedException.take(100)}")
            result.success(null)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to report Flutter exception", e)
            // Still return success — crash reporting failures should not propagate to Flutter
            result.success(null)
        }
    }

    /**
     * Synthetic exception class for Flutter crashes reported via Bugly.
     * Uses a distinct class name so Bugly groups Flutter crashes separately
     * from native Java/Kotlin crashes.
     */
    private class FlutterCrashException(message: String) : Exception(message)
}
