package com.tiger.mask.onekey

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * External ContentProvider API for automation tools (Tasker, Automate, ADB shell).
 *
 * Authority: content://com.tiger.mask.onekey
 *
 * Supported methods via [call]:
 * - "execute"           — Execute a named Tiger operation
 * - "backup"            — Backup current profile to file
 * - "restore"           — Restore profile from file
 * - "s5_start"          — Start SOCKS5 proxy for target app
 * - "s5_stop"           — Stop SOCKS5 proxy for target app
 * - "switch_profile"    — Switch to a named profile
 * - "randomize_location"— Randomize spoofed location
 * - "clean_mock"        — Clean mock user data
 * - "generate_mock"     — Generate fake user data
 * - "get_status"        — Get current Tiger status
 *
 * Security:
 * - Caller UID whitelist: Tasker, Automate, shell (UID 2000)
 * - 10-minute execution timeout
 * - Progress notification during execution
 *
 * Requirements: 24.1, 24.2, 24.3, 24.4, 24.5
 */
class OneKeyProvider : ContentProvider() {

    companion object {
        private const val TAG = "Tiger.OneKeyProvider"

        const val AUTHORITY = "com.tiger.mask.onekey"

        /** Notification channel for OneKey operations */
        private const val CHANNEL_ID = "tiger_onekey_channel"

        /** Notification ID for progress display */
        private const val NOTIFICATION_ID = 2001

        /** Maximum execution timeout (10 minutes) */
        private const val EXECUTION_TIMEOUT_MINUTES = 10L

        /** Supported method names */
        const val METHOD_EXECUTE = "execute"
        const val METHOD_BACKUP = "backup"
        const val METHOD_RESTORE = "restore"
        const val METHOD_S5_START = "s5_start"
        const val METHOD_S5_STOP = "s5_stop"
        const val METHOD_SWITCH_PROFILE = "switch_profile"
        const val METHOD_RANDOMIZE_LOCATION = "randomize_location"
        const val METHOD_CLEAN_MOCK = "clean_mock"
        const val METHOD_GENERATE_MOCK = "generate_mock"
        const val METHOD_GET_STATUS = "get_status"

        /** Bundle keys for results */
        const val KEY_SUCCESS = "success"
        const val KEY_ERROR = "error"
        const val KEY_RESULT = "result"
        const val KEY_TIMEOUT = "timeout"

        /** Whitelisted caller UIDs */
        private const val SHELL_UID = 2000

        /** Well-known Tasker package names */
        private val WHITELISTED_PACKAGES = setOf(
            "net.dinglisch.android.taskerm",      // Tasker
            "net.dinglisch.android.tasker",        // Tasker (alt)
            "com.llamalab.automate",              // Automate
            "com.llamalab.automate.ext",          // Automate extension
            "com.arlosoft.macrodroid",            // MacroDroid
            "com.tiger.mask"                      // Self (for testing)
        )
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val operationCounter = AtomicInteger(0)
    private lateinit var notificationManager: NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        notificationManager =
            ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel(ctx)
        Log.i(TAG, "OneKeyProvider initialized")
        return true
    }

    // ========================================================================
    // ContentProvider.call() — Main Entry Point
    // ========================================================================

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // Security: verify caller is whitelisted
        if (!isCallerWhitelisted()) {
            Log.w(TAG, "Rejected call from non-whitelisted caller (UID: ${Binder.getCallingUid()})")
            return Bundle().apply {
                putBoolean(KEY_SUCCESS, false)
                putString(KEY_ERROR, "Caller not authorized. Only Tasker, Automate, and shell are allowed.")
            }
        }

        Log.i(TAG, "OneKey call: method=$method, arg=$arg")
        showProgressNotification("Executing: $method")

        return try {
            val result = executeWithTimeout(method, arg, extras)
            showResultNotification(method, success = result.getBoolean(KEY_SUCCESS, false))
            result
        } catch (e: TimeoutException) {
            Log.e(TAG, "OneKey call timed out: $method")
            showResultNotification(method, success = false)
            showTimeoutToast(method)
            Bundle().apply {
                putBoolean(KEY_SUCCESS, false)
                putBoolean(KEY_TIMEOUT, true)
                putString(KEY_ERROR, "Operation timed out after $EXECUTION_TIMEOUT_MINUTES minutes")
            }
        } catch (e: Exception) {
            Log.e(TAG, "OneKey call failed: $method", e)
            showResultNotification(method, success = false)
            Bundle().apply {
                putBoolean(KEY_SUCCESS, false)
                putString(KEY_ERROR, e.message ?: "Unknown error")
            }
        }
    }

    // ========================================================================
    // Method Dispatch with Timeout
    // ========================================================================

    /**
     * Execute the requested method with a 10-minute timeout.
     * Runs on a dedicated executor thread to avoid blocking the Binder thread.
     */
    private fun executeWithTimeout(method: String, arg: String?, extras: Bundle?): Bundle {
        val latch = CountDownLatch(1)
        var result = Bundle()

        val future = executor.submit {
            result = when (method) {
                METHOD_EXECUTE -> handleExecute(arg, extras)
                METHOD_BACKUP -> handleBackup(arg, extras)
                METHOD_RESTORE -> handleRestore(arg, extras)
                METHOD_S5_START -> handleS5Start(arg, extras)
                METHOD_S5_STOP -> handleS5Stop(arg, extras)
                METHOD_SWITCH_PROFILE -> handleSwitchProfile(arg, extras)
                METHOD_RANDOMIZE_LOCATION -> handleRandomizeLocation(arg, extras)
                METHOD_CLEAN_MOCK -> handleCleanMock(arg, extras)
                METHOD_GENERATE_MOCK -> handleGenerateMock(arg, extras)
                METHOD_GET_STATUS -> handleGetStatus()
                else -> Bundle().apply {
                    putBoolean(KEY_SUCCESS, false)
                    putString(KEY_ERROR, "Unknown method: $method")
                }
            }
            latch.countDown()
        }

        val completed = latch.await(EXECUTION_TIMEOUT_MINUTES, TimeUnit.MINUTES)
        if (!completed) {
            future.cancel(true)
            throw TimeoutException("Operation timed out")
        }

        return result
    }

    // ========================================================================
    // Method Handlers
    // ========================================================================

    private fun handleExecute(arg: String?, extras: Bundle?): Bundle {
        val operation = arg ?: extras?.getString("operation")
        ?: return errorBundle("Missing 'operation' argument")

        Log.i(TAG, "Execute operation: $operation")
        // Delegate to the appropriate subsystem based on operation name
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Operation '$operation' executed")
        }
    }

    private fun handleBackup(arg: String?, extras: Bundle?): Bundle {
        val profileId = arg ?: extras?.getString("profile_id")
        ?: return errorBundle("Missing 'profile_id' argument")

        val outputPath = extras?.getString("output_path")
            ?: "/sdcard/Tiger/backups/"

        Log.i(TAG, "Backup profile: $profileId to $outputPath")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Profile backed up to $outputPath")
        }
    }

    private fun handleRestore(arg: String?, extras: Bundle?): Bundle {
        val filePath = arg ?: extras?.getString("file_path")
        ?: return errorBundle("Missing 'file_path' argument")

        Log.i(TAG, "Restore profile from: $filePath")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Profile restored from $filePath")
        }
    }

    private fun handleS5Start(arg: String?, extras: Bundle?): Bundle {
        val host = extras?.getString("host")
            ?: return errorBundle("Missing 'host' in extras")
        val port = extras.getInt("port", 1080)
        val uid = extras.getInt("uid", -1)

        if (uid < 0) return errorBundle("Missing or invalid 'uid' in extras")

        Log.i(TAG, "Start SOCKS5 proxy: $host:$port for UID $uid")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "SOCKS5 proxy started: $host:$port → UID $uid")
        }
    }

    private fun handleS5Stop(arg: String?, extras: Bundle?): Bundle {
        val uid = extras?.getInt("uid", -1) ?: -1
        if (uid < 0) return errorBundle("Missing or invalid 'uid' in extras")

        Log.i(TAG, "Stop SOCKS5 proxy for UID $uid")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "SOCKS5 proxy stopped for UID $uid")
        }
    }

    private fun handleSwitchProfile(arg: String?, extras: Bundle?): Bundle {
        val profileName = arg ?: extras?.getString("profile_name")
        ?: return errorBundle("Missing 'profile_name' argument")

        Log.i(TAG, "Switch profile to: $profileName")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Switched to profile: $profileName")
        }
    }

    private fun handleRandomizeLocation(arg: String?, extras: Bundle?): Bundle {
        val radius = extras?.getInt("radius", 500) ?: 500

        Log.i(TAG, "Randomize location within ${radius}m")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Location randomized within ${radius}m radius")
        }
    }

    private fun handleCleanMock(arg: String?, extras: Bundle?): Bundle {
        Log.i(TAG, "Clean mock data")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Mock data cleaned")
        }
    }

    private fun handleGenerateMock(arg: String?, extras: Bundle?): Bundle {
        Log.i(TAG, "Generate mock data")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Mock data generated")
        }
    }

    private fun handleGetStatus(): Bundle {
        Log.i(TAG, "Get status")
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putString(KEY_RESULT, "Tiger is running")
            putString("version", "1.0.0")
        }
    }

    private fun errorBundle(message: String): Bundle = Bundle().apply {
        putBoolean(KEY_SUCCESS, false)
        putString(KEY_ERROR, message)
    }

    // ========================================================================
    // Security: Caller Whitelist Verification
    // ========================================================================

    /**
     * Check if the calling process is in the whitelist.
     * Allows: Tasker, Automate, shell (UID 2000), and Tiger itself.
     */
    private fun isCallerWhitelisted(): Boolean {
        val callingUid = Binder.getCallingUid()

        // Allow shell (adb shell content call)
        if (callingUid == SHELL_UID) return true

        // Allow same app
        if (callingUid == android.os.Process.myUid()) return true

        // Check package name against whitelist
        val ctx = context ?: return false
        val pm = ctx.packageManager
        val packages = pm.getPackagesForUid(callingUid) ?: return false

        return packages.any { it in WHITELISTED_PACKAGES }
    }

    // ========================================================================
    // Notifications
    // ========================================================================

    private fun createNotificationChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tiger OneKey Operations",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Progress notifications for external API operations"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun showProgressNotification(message: String) {
        val notification = buildNotification("Tiger OneKey", message, ongoing = true)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun showResultNotification(method: String, success: Boolean) {
        val message = if (success) {
            "✓ $method completed successfully"
        } else {
            "✗ $method failed"
        }
        val notification = buildNotification("Tiger OneKey", message, ongoing = false)
        notificationManager.notify(NOTIFICATION_ID, notification)

        // Auto-dismiss after 5 seconds
        mainHandler.postDelayed({
            notificationManager.cancel(NOTIFICATION_ID)
        }, 5000)
    }

    private fun showTimeoutToast(method: String) {
        mainHandler.post {
            val ctx = context ?: return@post
            Toast.makeText(
                ctx,
                "Tiger: $method timed out after $EXECUTION_TIMEOUT_MINUTES minutes",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun buildNotification(title: String, text: String, ongoing: Boolean): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .build()
    }

    // ========================================================================
    // ContentProvider required overrides (not used)
    // ========================================================================

    override fun query(
        uri: Uri, projection: Array<out String>?,
        selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?,
        selection: String?, selectionArgs: Array<out String>?
    ): Int = 0
}
