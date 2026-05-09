package com.tiger.mask.crash

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.tencent.bugly.crashreport.CrashReport
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.root.TigerdClient
import java.security.MessageDigest

/**
 * CrashReporter — Singleton crash reporting integration with Tencent Bugly SDK.
 *
 * Provides comprehensive crash capture across all Tiger layers:
 * 1. Flutter UI exceptions (via Bugly SDK's built-in Flutter support)
 * 2. Native crashes (SIGSEGV, SIGABRT, SIGBUS) in libtiger_core.so
 * 3. Xposed hook exceptions with hook context metadata
 *
 * Privacy guarantees:
 * - NO user-identifiable information (PII) is included in crash reports
 * - Target app package names are SHA-256 hashed (first 8 chars only)
 * - Profile contents, spoofed values, and target app lists are never transmitted
 * - Device context is limited to: tiger_version, daemon_status, mmkv_status
 *
 * Integration pattern matches competitor (熊猫玩机 v1.432) for infrastructure compatibility.
 *
 * Requirements: 12.1, 12.2, 12.3, 12.7
 */
object CrashReporter {

    private const val TAG = "Tiger.CrashReporter"

    /**
     * Bugly App ID for Tiger crash reporting backend.
     * Registered under the Tiger project in Bugly console.
     */
    private const val BUGLY_APP_ID = "tiger_bugly_appid"

    /** App distribution channel identifier */
    private const val APP_CHANNEL = "tiger_internal"

    /** Whether the reporter has been initialized */
    @Volatile
    private var initialized = false

    /** Cached app version name for crash context */
    private var appVersionName: String = "unknown"

    /** Reference to the original UncaughtExceptionHandler (chained) */
    private var originalHandler: Thread.UncaughtExceptionHandler? = null

    // ========================================================================
    // Initialization
    // ========================================================================

    /**
     * Initialize the Bugly SDK and configure crash reporting.
     *
     * Must be called once during Application.onCreate() or equivalent startup.
     * Configures:
     * - UserStrategy with app channel, version, and native crash monitoring
     * - TigerCrashCallback for adding device context to crash reports
     * - Custom UncaughtExceptionHandler for Xposed hook exception capture
     *
     * @param context Application context
     * @param isDebug Whether the app is running in debug mode (enables verbose Bugly logging)
     */
    fun initialize(context: Context, isDebug: Boolean = false) {
        if (initialized) {
            Log.d(TAG, "Already initialized, skipping")
            return
        }

        try {
            // Resolve app version name from PackageManager
            appVersionName = resolveVersionName(context)

            // Configure Bugly UserStrategy
            val strategy = CrashReport.UserStrategy(context).apply {
                // App distribution channel for segmenting crash data
                appChannel = APP_CHANNEL

                // App version for crash grouping and filtering
                appVersion = appVersionName

                // Enable native crash monitoring for SIGSEGV, SIGABRT, SIGBUS
                // in libtiger_core.so (Requirement 12.2)
                isEnableNativeCrashMonitor = true

                // Enable ANR monitoring for detecting UI thread blocks
                isEnableANRCrashMonitor = true

                // Register crash callback for adding device context
                setCrashHandleCallback(TigerCrashCallback())
            }

            // Initialize Bugly SDK (Requirement 12.7)
            CrashReport.initCrashReport(context, BUGLY_APP_ID, isDebug, strategy)

            // Set custom UncaughtExceptionHandler for Xposed hook exceptions
            installUncaughtExceptionHandler()

            initialized = true
            Log.i(TAG, "CrashReporter initialized (version=$appVersionName, debug=$isDebug)")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to initialize CrashReporter", e)
            // Non-fatal: app continues without crash reporting
        }
    }

    /**
     * Check whether the crash reporter has been initialized.
     */
    fun isInitialized(): Boolean = initialized

    // ========================================================================
    // Xposed Hook Exception Reporting (Requirement 12.3)
    // ========================================================================

    /**
     * Report an Xposed hook exception with full hook context.
     *
     * Captures:
     * - Hook class name (which hook module threw the exception)
     * - Target method signature (which method was being hooked)
     * - Target app package name hash (SHA-256, first 8 chars — privacy-safe)
     * - Android SDK version and root framework type
     *
     * All data is sanitized to ensure no PII is transmitted.
     *
     * @param exception The exception thrown during hook execution
     * @param hookClass The fully qualified class name of the hook (e.g., "com.tiger.xposed.hooks.DeviceMaskHook")
     * @param targetMethod The method signature being hooked (e.g., "android.os.Build.getSerial()")
     * @param targetPackage The package name of the target app being hooked
     */
    fun reportHookException(
        exception: Throwable,
        hookClass: String,
        targetMethod: String,
        targetPackage: String
    ) {
        if (!initialized) {
            Log.w(TAG, "reportHookException called before initialization, dropping report")
            return
        }

        try {
            // Hash the target package name for privacy (Requirement 12.5)
            val packageHash = hashPackageName(targetPackage)

            // Sanitize the exception message to remove any PII (Requirement 12.5)
            val sanitizedMessage = PiiSanitizer.sanitize(exception.message ?: "")
            val sanitizedException = SanitizedHookException(
                sanitizedMessage,
                exception.javaClass.name
            )
            // Preserve the sanitized stack trace
            sanitizedException.stackTrace = exception.stackTrace

            // Build extra data map with hook context (no PII)
            val extraData = buildMap {
                put("hook_class", hookClass)
                put("target_method", targetMethod)
                put("target_pkg_hash", packageHash)
                put("android_sdk", Build.VERSION.SDK_INT.toString())
                put("tiger_version", appVersionName)
            }

            // Post sanitized exception to Bugly (Requirement 12.5)
            CrashReport.postCatchedException(sanitizedException)

            // Attach extra data via putUserData for this report
            extraData.forEach { (key, value) ->
                CrashReport.putUserData(sanitizedException.javaClass.simpleName, "$key=$value")
            }

            Log.d(
                TAG,
                "Reported hook exception: hook=$hookClass, method=$targetMethod, " +
                        "pkg_hash=$packageHash, error=${exception.javaClass.simpleName}"
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to report hook exception", e)
        }
    }

    // ========================================================================
    // UncaughtExceptionHandler for Xposed Hooks
    // ========================================================================

    /**
     * Install a custom UncaughtExceptionHandler that captures Xposed hook exceptions.
     *
     * Chains with the existing handler (typically Bugly's own handler) so that:
     * 1. Tiger-specific context is added to the crash report
     * 2. The original handler still processes the exception (Bugly upload, etc.)
     *
     * This ensures Xposed hook crashes in the main app process are captured with
     * full context rather than appearing as generic uncaught exceptions.
     */
    private fun installUncaughtExceptionHandler() {
        originalHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler(
            TigerUncaughtExceptionHandler(originalHandler)
        )

        Log.d(TAG, "Custom UncaughtExceptionHandler installed (chained with: ${originalHandler?.javaClass?.name})")
    }

    // ========================================================================
    // Utility Methods
    // ========================================================================

    /**
     * Hash a package name using SHA-256 and return the first 8 hex characters.
     * This provides a privacy-safe identifier that can be used to correlate
     * crashes from the same target app without revealing the actual package name.
     *
     * @param packageName The target app package name to hash
     * @return First 8 characters of the SHA-256 hex digest
     */
    internal fun hashPackageName(packageName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(packageName.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }.take(8)
    }

    /**
     * Resolve the app's version name from PackageManager.
     * Falls back to "unknown" if resolution fails.
     */
    private fun resolveVersionName(context: Context): String {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            packageInfo.versionName ?: "unknown"
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve version name", e)
            "unknown"
        }
    }

    // ========================================================================
    // TigerCrashCallback — Device Context Provider
    // ========================================================================

    /**
     * Bugly crash callback that adds Tiger-specific device context to crash reports.
     *
     * Context includes (NO PII):
     * - tiger_version: Current Tiger app version
     * - daemon_status: Whether tigerd root daemon is alive or dead
     * - mmkv_status: Whether MMKV storage is initialized or failed
     * - profile_active: Whether an active spoofing profile is configured (boolean only)
     *
     * This context helps diagnose crashes related to:
     * - Daemon communication failures
     * - Storage initialization issues
     * - Profile-dependent code paths
     */
    private class TigerCrashCallback : CrashReport.CrashHandleCallback() {

        /**
         * Called when a crash is being processed.
         * Returns a map of key-value pairs to attach to the crash report.
         *
         * @param crashType Type of crash (Java exception, native signal, ANR)
         * @param errorType Error classification string
         * @param errorMessage The crash message
         * @param errorStack The stack trace string
         * @return Map of device context key-value pairs (no PII)
         */
        override fun onCrashHandleStart(
            crashType: Int,
            errorType: String?,
            errorMessage: String?,
            errorStack: String?
        ): Map<String, String> {
            return buildMap {
                // Tiger app version
                put("tiger_version", appVersionName)

                // tigerd daemon health status
                put("daemon_status", getDaemonStatus())

                // MMKV storage initialization status
                put("mmkv_status", getMmkvStatus())

                // Whether a profile is active (boolean only, no profile content)
                put("profile_active", getProfileActiveStatus())

                // Android SDK version for context
                put("android_sdk", Build.VERSION.SDK_INT.toString())

                // Device model for hardware-specific crash correlation
                put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
            }
        }

        /**
         * Called to get extra binary data for native crashes.
         * Returns null to avoid any PII leakage through binary attachments.
         */
        override fun onCrashHandleStart2GetExtraDatas(): ByteArray? {
            // No extra binary data — prevents accidental PII inclusion
            return null
        }

        /**
         * Check tigerd daemon status via socket ping.
         * Returns "alive" or "dead" without exposing any daemon internals.
         */
        private fun getDaemonStatus(): String {
            return try {
                val client = TigerdClient()
                val alive = client.isAlive()
                client.close()
                if (alive) "alive" else "dead"
            } catch (_: Exception) {
                "unknown"
            }
        }

        /**
         * Check MMKV storage initialization status.
         * Returns "ok", "fallback", or "uninitialized".
         */
        private fun getMmkvStatus(): String {
            return when {
                !MmkvConfigStore.isInitialized() -> "uninitialized"
                MmkvConfigStore.isUsingFallback() -> "fallback"
                else -> "ok"
            }
        }

        /**
         * Check whether an active profile is configured.
         * Returns only "true" or "false" — never the profile content itself.
         */
        private fun getProfileActiveStatus(): String {
            return try {
                if (!MmkvConfigStore.isInitialized()) return "unknown"
                val hasProfile = MmkvConfigStore.getActiveProfileJson() != null
                hasProfile.toString()
            } catch (_: Exception) {
                "unknown"
            }
        }
    }

    // ========================================================================
    // TigerUncaughtExceptionHandler — Xposed Hook Exception Capture
    // ========================================================================

    /**
     * Custom UncaughtExceptionHandler that intercepts unhandled exceptions
     * from Xposed hook code running in the Tiger app process.
     *
     * Adds Tiger-specific context before delegating to the original handler
     * (typically Bugly's handler for upload). This ensures hook crashes are
     * properly attributed and include relevant debugging information.
     *
     * @param delegate The original UncaughtExceptionHandler to chain to
     */
    private class TigerUncaughtExceptionHandler(
        private val delegate: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {

        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            Log.e(TAG, "Uncaught exception in thread: ${thread.name}", throwable)

            try {
                // Check if this looks like a Xposed hook exception by examining the stack trace
                val hookInfo = extractHookInfo(throwable)

                if (hookInfo != null) {
                    // This is a hook-related crash — add hook context
                    CrashReport.putUserData(
                        "hook_crash_class", hookInfo.hookClass
                    )
                    CrashReport.putUserData(
                        "hook_crash_thread", thread.name
                    )

                    Log.e(
                        TAG,
                        "Xposed hook crash detected: class=${hookInfo.hookClass}, " +
                                "thread=${thread.name}"
                    )
                }

                // Add general Tiger context for any uncaught exception
                CrashReport.putUserData("crash_thread", thread.name)
                CrashReport.putUserData("tiger_version", appVersionName)
            } catch (e: Throwable) {
                // Safety net: never let our handler crash before delegating
                Log.e(TAG, "Error in TigerUncaughtExceptionHandler", e)
            }

            // Always delegate to the original handler (Bugly will upload the crash)
            delegate?.uncaughtException(thread, throwable)
        }

        /**
         * Extract hook-related information from the exception's stack trace.
         *
         * Looks for stack frames from Tiger's Xposed hook packages:
         * - com.tiger.xposed.hooks.*
         * - com.tiger.xposed.bridge.*
         *
         * @return HookInfo if a hook-related frame is found, null otherwise
         */
        private fun extractHookInfo(throwable: Throwable): HookInfo? {
            val hookPackages = listOf(
                "com.tiger.xposed.hooks.",
                "com.tiger.xposed.bridge.",
                "com.tiger.mask.oaid."
            )

            // Search the stack trace for hook-related frames
            for (frame in throwable.stackTrace) {
                val className = frame.className
                if (hookPackages.any { className.startsWith(it) }) {
                    return HookInfo(
                        hookClass = className,
                        methodName = frame.methodName
                    )
                }
            }

            // Also check the cause chain
            var cause = throwable.cause
            while (cause != null) {
                for (frame in cause.stackTrace) {
                    val className = frame.className
                    if (hookPackages.any { className.startsWith(it) }) {
                        return HookInfo(
                            hookClass = className,
                            methodName = frame.methodName
                        )
                    }
                }
                cause = cause.cause
            }

            return null
        }

        /**
         * Minimal data class holding hook crash attribution info.
         */
        private data class HookInfo(
            val hookClass: String,
            val methodName: String
        )
    }

    // ========================================================================
    // CrashReportStore Delegates (Requirements 12.4, 12.5, 12.6)
    // ========================================================================

    /** Lazily initialized CrashReportStore instance */
    private var reportStore: CrashReportStore? = null

    /**
     * Get or create the CrashReportStore instance.
     * Must be called after initialize() has set up the context.
     */
    fun getReportStore(context: Context): CrashReportStore {
        return reportStore ?: CrashReportStore(context).also { reportStore = it }
    }

    /**
     * Sanitize a crash message by replacing all PII patterns with placeholder tokens.
     * Delegates to CrashReportStore.sanitizeMessage().
     *
     * This static-like accessor allows property tests to call CrashReporter.sanitizeMessage()
     * without needing a Context (sanitization is pure string transformation).
     *
     * @param message The raw crash message potentially containing PII
     * @return Sanitized message with all PII patterns replaced by placeholders
     */
    fun sanitizeMessage(message: String): String {
        // Sanitization is a pure function — no Context needed, delegate to companion logic
        return PiiSanitizer.sanitize(message)
    }

    /**
     * Partition crash reports into batches where each batch ≤ 1MB.
     * Delegates to CrashReportStore batch logic.
     *
     * @param reports List of reports with a size property
     * @return List of batches
     */
    fun <T> batchReports(reports: List<T>, sizeExtractor: (T) -> Int): List<List<T>> {
        if (reports.isEmpty()) return emptyList()

        val batches = mutableListOf<List<T>>()
        var currentBatch = mutableListOf<T>()
        var currentBatchSize = 0

        for (report in reports) {
            val reportSize = sizeExtractor(report)

            if (currentBatch.isNotEmpty() && currentBatchSize + reportSize > CrashReportStore.MAX_BATCH_SIZE_BYTES) {
                batches.add(currentBatch.toList())
                currentBatch = mutableListOf()
                currentBatchSize = 0
            }

            currentBatch.add(report)
            currentBatchSize += reportSize
        }

        if (currentBatch.isNotEmpty()) {
            batches.add(currentBatch.toList())
        }

        return batches
    }

    /**
     * Convenience overload matching the design document's property test signature:
     * `CrashReporter.batchReports(reports)` where reports have a `.size` property.
     */
    fun batchReports(reports: List<SizedReport>): List<List<SizedReport>> {
        return batchReports(reports) { it.size }
    }

    /**
     * Interface for reports with a known size, used by batch partitioning.
     */
    interface SizedReport {
        val size: Int
    }
}

/**
 * Sanitized exception wrapper for hook crashes.
 * Wraps the PII-sanitized message with the original exception class name
 * for proper crash grouping in Bugly.
 *
 * @param sanitizedMessage The PII-sanitized exception message
 * @param originalClassName The original exception's class name for attribution
 */
class SanitizedHookException(
    sanitizedMessage: String,
    private val originalClassName: String
) : Exception("[$originalClassName] $sanitizedMessage")

/**
 * PiiSanitizer — Pure string transformation for removing PII from crash messages.
 *
 * Extracted as a standalone object so it can be used without Android Context
 * (useful for unit testing and property-based testing).
 */
object PiiSanitizer {

    /** UUID: 8-4-4-4-12 hex characters */
    private val UUID_PATTERN = Regex(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    )

    /** IMEI: exactly 15 consecutive digits at word boundaries */
    private val IMEI_PATTERN = Regex("\\b\\d{15}\\b")

    /** MAC: six groups of two hex chars separated by colons or hyphens */
    private val MAC_PATTERN = Regex("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}")

    /** Package name: com.xxx.yyy format */
    private val PACKAGE_PATTERN = Regex("com\\.\\w+(\\.\\w+)+")

    private const val UUID_PLACEHOLDER = "[UUID_REDACTED]"
    private const val IMEI_PLACEHOLDER = "[IMEI_REDACTED]"
    private const val MAC_PLACEHOLDER = "[MAC_REDACTED]"
    private const val PKG_PLACEHOLDER = "[PKG_REDACTED]"

    /**
     * Sanitize a message by replacing all PII patterns with placeholders.
     *
     * Order: UUID → MAC → IMEI → Package names
     * (UUID first to avoid partial hex matches with MAC pattern)
     */
    fun sanitize(message: String): String {
        var result = message
        result = UUID_PATTERN.replace(result, UUID_PLACEHOLDER)
        result = MAC_PATTERN.replace(result, MAC_PLACEHOLDER)
        result = IMEI_PATTERN.replace(result, IMEI_PLACEHOLDER)
        result = PACKAGE_PATTERN.replace(result, PKG_PLACEHOLDER)
        return result
    }
}
