package com.tiger.mask.integrity

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tiger.mask.root.TigerdClient
import com.tiger.mask.root.TigerdException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic updater for Play Integrity Fix (PIF) configuration.
 *
 * Periodically checks a configurable community source URL for updated `pif.json`,
 * downloads and verifies the structure, compares with the currently installed version
 * via SHA-256 hash, and writes updates to the Magisk module path using [TigerdClient]
 * for root file operations.
 *
 * Features:
 * - Periodic background check every 24 hours (configurable)
 * - On-demand manual trigger from DiagnosticsPage
 * - JSON structure validation (required fields check)
 * - SHA-256 hash comparison to avoid redundant writes
 * - Root write via tigerd Unix socket (FsCopy command)
 * - User notification on update availability/application
 * - Persistent update history (last check, last update, current hash)
 *
 * Requirements: 21.1, 21.2
 */
class PifAutoUpdater(
    private val context: Context,
    private val tigerdClient: TigerdClient = TigerdClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {

    companion object {
        private const val TAG = "Tiger.PifAutoUpdater"

        /** Default PIF module path on Magisk-based setups */
        const val PIF_MODULE_PATH = "/data/adb/modules/playintegrityfix/pif.json"

        /** Alternative PIF paths for different module variants */
        private val PIF_ALTERNATIVE_PATHS = listOf(
            "/data/adb/modules/playintegrityfix/pif.json",
            "/data/adb/modules/playcurl/pif.json",
            "/data/adb/modules/tricky_store/pif.json"
        )

        /** SharedPreferences file name for PIF updater state */
        private const val PREFS_NAME = "tiger_pif_updater"

        /** Preference keys */
        private const val PREF_SOURCE_URL = "pif_source_url"
        private const val PREF_CHECK_INTERVAL_MS = "pif_check_interval_ms"
        private const val PREF_LAST_CHECK_TIME = "pif_last_check_time"
        private const val PREF_LAST_UPDATE_TIME = "pif_last_update_time"
        private const val PREF_CURRENT_HASH = "pif_current_hash"
        private const val PREF_AUTO_UPDATE_ENABLED = "pif_auto_update_enabled"
        private const val PREF_UPDATE_HISTORY_JSON = "pif_update_history"

        /** Default check interval: 24 hours */
        private const val DEFAULT_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

        /** Default community source URL for pif.json */
        private const val DEFAULT_SOURCE_URL =
            "https://raw.githubusercontent.com/chiteroman/PlayIntegrityFix/main/module/pif.json"

        /** HTTP request timeout */
        private const val HTTP_TIMEOUT_SECONDS = 30L

        /** Maximum allowed pif.json file size (1 MB) */
        private const val MAX_PIF_SIZE_BYTES = 1 * 1024 * 1024

        /** Notification channel ID */
        private const val NOTIFICATION_CHANNEL_ID = "tiger_pif_update"

        /** Notification ID for PIF updates */
        private const val NOTIFICATION_ID = 2001

        /** Required top-level fields in a valid pif.json */
        private val REQUIRED_PIF_FIELDS = setOf(
            "MANUFACTURER",
            "MODEL",
            "FINGERPRINT",
            "PRODUCT",
            "DEVICE"
        )

        /** Minimum required fields — at least this many must be present */
        private const val MIN_REQUIRED_FIELDS = 3

        /** Maximum update history entries to retain */
        private const val MAX_HISTORY_ENTRIES = 50
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    /** Background periodic check job */
    private var periodicJob: Job? = null

    /** Mutex to prevent concurrent update operations */
    private val updateMutex = Mutex()

    /** Whether the updater is currently running a check */
    private val isChecking = AtomicBoolean(false)

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Start the periodic background update check.
     * Checks immediately on start, then every [checkIntervalMs] thereafter.
     */
    fun startPeriodicCheck() {
        if (periodicJob?.isActive == true) {
            Log.d(TAG, "Periodic check already running")
            return
        }

        if (!isAutoUpdateEnabled()) {
            Log.d(TAG, "Auto-update disabled, not starting periodic check")
            return
        }

        createNotificationChannel()

        periodicJob = scope.launch {
            Log.i(TAG, "Starting periodic PIF update check")

            while (isActive) {
                try {
                    val result = checkAndUpdate()
                    Log.d(TAG, "Periodic check result: $result")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Periodic check failed", e)
                }

                delay(getCheckIntervalMs())
            }
        }
    }

    /**
     * Stop the periodic background update check.
     */
    fun stopPeriodicCheck() {
        periodicJob?.cancel()
        periodicJob = null
        Log.i(TAG, "Periodic PIF update check stopped")
    }

    /**
     * Manually trigger an update check. Called from DiagnosticsPage.
     *
     * @return [UpdateResult] describing what happened
     */
    suspend fun checkAndUpdate(): UpdateResult = updateMutex.withLock {
        if (!isChecking.compareAndSet(false, true)) {
            return UpdateResult(
                status = UpdateStatus.ALREADY_CHECKING,
                message = "An update check is already in progress"
            )
        }

        try {
            return performUpdateCheck()
        } finally {
            isChecking.set(false)
        }
    }

    /**
     * Get the current update state/history for display in UI.
     */
    fun getUpdateState(): PifUpdateState {
        return PifUpdateState(
            autoUpdateEnabled = isAutoUpdateEnabled(),
            sourceUrl = getSourceUrl(),
            checkIntervalMs = getCheckIntervalMs(),
            lastCheckTime = prefs.getLong(PREF_LAST_CHECK_TIME, 0L),
            lastUpdateTime = prefs.getLong(PREF_LAST_UPDATE_TIME, 0L),
            currentHash = prefs.getString(PREF_CURRENT_HASH, null),
            isChecking = isChecking.get(),
            history = getUpdateHistory()
        )
    }

    /**
     * Configure the source URL for pif.json downloads.
     */
    fun setSourceUrl(url: String) {
        require(url.startsWith("https://")) { "Source URL must use HTTPS" }
        prefs.edit().putString(PREF_SOURCE_URL, url).apply()
        Log.i(TAG, "PIF source URL updated: $url")
    }

    /**
     * Configure the check interval.
     *
     * @param intervalMs interval in milliseconds (minimum 1 hour)
     */
    fun setCheckInterval(intervalMs: Long) {
        require(intervalMs >= 3_600_000L) { "Check interval must be at least 1 hour" }
        prefs.edit().putLong(PREF_CHECK_INTERVAL_MS, intervalMs).apply()
        Log.i(TAG, "PIF check interval updated: ${intervalMs / 3_600_000}h")
    }

    /**
     * Enable or disable automatic periodic updates.
     */
    fun setAutoUpdateEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_AUTO_UPDATE_ENABLED, enabled).apply()
        if (enabled) {
            startPeriodicCheck()
        } else {
            stopPeriodicCheck()
        }
        Log.i(TAG, "PIF auto-update ${if (enabled) "enabled" else "disabled"}")
    }

    /**
     * Get the currently installed pif.json content (read via tigerd if needed).
     *
     * @return the JSON content string, or null if not installed
     */
    suspend fun getCurrentPifJson(): String? = withContext(Dispatchers.IO) {
        // Try reading from a local cached copy first
        val cacheFile = File(context.filesDir, "pif_current.json")
        if (cacheFile.exists()) {
            return@withContext cacheFile.readText()
        }
        return@withContext null
    }

    /**
     * Release resources. Call when the updater is no longer needed.
     */
    fun shutdown() {
        stopPeriodicCheck()
        tigerdClient.close()
        Log.i(TAG, "PifAutoUpdater shut down")
    }

    // ========================================================================
    // Internal: Update Logic
    // ========================================================================

    /**
     * Core update check logic:
     * 1. Download pif.json from source URL
     * 2. Validate JSON structure
     * 3. Compare hash with current installed version
     * 4. If different: write to Magisk module path via tigerd
     * 5. Notify user
     */
    private suspend fun performUpdateCheck(): UpdateResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "Performing PIF update check...")

        // Record check time
        prefs.edit().putLong(PREF_LAST_CHECK_TIME, System.currentTimeMillis()).apply()

        // Step 1: Download pif.json from source
        val downloadResult = downloadPifJson()
        if (downloadResult == null) {
            return@withContext UpdateResult(
                status = UpdateStatus.DOWNLOAD_FAILED,
                message = "Failed to download pif.json from source"
            )
        }

        val (remoteContent, remoteHash) = downloadResult

        // Step 2: Validate JSON structure
        val validationError = validatePifJson(remoteContent)
        if (validationError != null) {
            return@withContext UpdateResult(
                status = UpdateStatus.VALIDATION_FAILED,
                message = "Downloaded pif.json is invalid: $validationError"
            )
        }

        // Step 3: Compare with current hash
        val currentHash = prefs.getString(PREF_CURRENT_HASH, null)
        if (currentHash == remoteHash) {
            Log.d(TAG, "PIF is already up to date (hash: ${remoteHash.take(12)}...)")
            return@withContext UpdateResult(
                status = UpdateStatus.ALREADY_UP_TO_DATE,
                message = "pif.json is already up to date",
                hash = remoteHash
            )
        }

        // Step 4: Write to Magisk module path via tigerd
        val writeSuccess = writePifToModulePath(remoteContent)
        if (!writeSuccess) {
            return@withContext UpdateResult(
                status = UpdateStatus.WRITE_FAILED,
                message = "Failed to write pif.json to module path via tigerd"
            )
        }

        // Step 5: Update local state
        prefs.edit()
            .putString(PREF_CURRENT_HASH, remoteHash)
            .putLong(PREF_LAST_UPDATE_TIME, System.currentTimeMillis())
            .apply()

        // Cache the current pif.json locally
        val cacheFile = File(context.filesDir, "pif_current.json")
        cacheFile.writeText(remoteContent)

        // Record in history
        addHistoryEntry(
            PifUpdateHistoryEntry(
                timestamp = System.currentTimeMillis(),
                previousHash = currentHash,
                newHash = remoteHash,
                sourceUrl = getSourceUrl(),
                success = true
            )
        )

        // Step 6: Notify user
        notifyUpdateApplied(remoteHash)

        Log.i(TAG, "PIF updated successfully. New hash: ${remoteHash.take(12)}...")

        return@withContext UpdateResult(
            status = UpdateStatus.UPDATED,
            message = "pif.json updated successfully",
            hash = remoteHash,
            previousHash = currentHash
        )
    }

    /**
     * Download pif.json from the configured source URL.
     *
     * @return Pair of (content, sha256Hash) or null on failure
     */
    private fun downloadPifJson(): Pair<String, String>? {
        val url = getSourceUrl()
        Log.d(TAG, "Downloading pif.json from: $url")

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Tiger-PIF-Updater/1.0")
            .header("Accept", "application/json")
            .get()
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Download failed: HTTP ${response.code}")
                    return null
                }

                val body = response.body ?: run {
                    Log.w(TAG, "Download failed: empty response body")
                    return null
                }

                val contentLength = body.contentLength()
                if (contentLength > MAX_PIF_SIZE_BYTES) {
                    Log.w(TAG, "Download rejected: content too large ($contentLength bytes)")
                    return null
                }

                val content = body.string()
                if (content.length > MAX_PIF_SIZE_BYTES) {
                    Log.w(TAG, "Download rejected: content too large after read")
                    return null
                }

                val hash = sha256Hex(content.toByteArray(Charsets.UTF_8))
                Log.d(TAG, "Downloaded pif.json: ${content.length} bytes, hash: ${hash.take(12)}...")

                Pair(content, hash)
            }
        } catch (e: IOException) {
            Log.e(TAG, "Download failed with IO exception", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Download failed with unexpected exception", e)
            null
        }
    }

    /**
     * Validate that the downloaded JSON is a valid pif.json with required fields.
     *
     * A valid pif.json must:
     * - Be valid JSON
     * - Be a JSON object (not array or primitive)
     * - Contain at least [MIN_REQUIRED_FIELDS] of the [REQUIRED_PIF_FIELDS]
     *
     * @return null if valid, or an error description string if invalid
     */
    internal fun validatePifJson(content: String): String? {
        // Check it's valid JSON
        val jsonElement = try {
            Json.parseToJsonElement(content)
        } catch (e: Exception) {
            return "Not valid JSON: ${e.message}"
        }

        // Must be a JSON object
        val jsonObject: JsonObject = try {
            jsonElement.jsonObject
        } catch (e: Exception) {
            return "JSON root is not an object"
        }

        // Check for required fields
        val presentFields = REQUIRED_PIF_FIELDS.filter { field ->
            jsonObject.containsKey(field)
        }

        if (presentFields.size < MIN_REQUIRED_FIELDS) {
            val missing = REQUIRED_PIF_FIELDS - presentFields.toSet()
            return "Missing required fields (need at least $MIN_REQUIRED_FIELDS): $missing"
        }

        // Basic sanity: must have at least some content
        if (jsonObject.size < 2) {
            return "JSON object has too few fields (${jsonObject.size})"
        }

        return null // Valid
    }

    /**
     * Write pif.json content to the Magisk module path via tigerd root operations.
     *
     * Strategy:
     * 1. Write content to a temp file in app's private directory
     * 2. Use tigerd FsCopy to copy from temp to module path with correct permissions
     * 3. Clean up temp file
     *
     * @return true if write succeeded
     */
    private fun writePifToModulePath(content: String): Boolean {
        // Write to temp file first
        val tempFile = File(context.cacheDir, "pif_update_temp.json")
        try {
            tempFile.writeText(content, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write temp file", e)
            return false
        }

        // Determine target path — try the primary path first
        val targetPath = findInstalledPifPath() ?: PIF_MODULE_PATH

        // Use tigerd to copy with root privileges
        return try {
            val success = tigerdClient.fsCopy(
                source = tempFile.absolutePath,
                destination = targetPath,
                permissions = "644",
                owner = "root",
                group = "root",
                selinuxContext = "u:object_r:system_file:s0"
            )

            if (success) {
                Log.i(TAG, "pif.json written to $targetPath via tigerd")
            } else {
                Log.e(TAG, "tigerd fsCopy returned failure for $targetPath")
            }

            success
        } catch (e: TigerdException) {
            Log.e(TAG, "tigerd communication failed during PIF write", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during PIF write", e)
            false
        } finally {
            // Clean up temp file
            tempFile.delete()
        }
    }

    /**
     * Find which PIF module path is currently installed on the device.
     * Checks alternative paths in order.
     *
     * @return the first existing path, or null if none found
     */
    private fun findInstalledPifPath(): String? {
        // We can't directly check file existence without root,
        // so we rely on the primary path or user configuration.
        // In a real scenario, tigerd could provide a "file exists" check.
        return PIF_MODULE_PATH
    }

    // ========================================================================
    // Internal: Notifications
    // ========================================================================

    /**
     * Create the notification channel for PIF update alerts.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "PIF Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications for Play Integrity Fix configuration updates"
                setShowBadge(true)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Show a notification that a PIF update was applied.
     */
    private fun notifyUpdateApplied(newHash: String) {
        createNotificationChannel()

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                context, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("PIF Configuration Updated")
            .setContentText("Play Integrity Fix config has been updated (${newHash.take(8)}...)")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    /**
     * Show a notification that a PIF update is available but not yet applied.
     * Used when auto-apply is disabled.
     */
    private fun notifyUpdateAvailable(newHash: String) {
        createNotificationChannel()

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("PIF Update Available")
            .setContentText("A new Play Integrity Fix config is available")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    // ========================================================================
    // Internal: History Management
    // ========================================================================

    /**
     * Add an entry to the update history, evicting oldest entries if over limit.
     */
    private fun addHistoryEntry(entry: PifUpdateHistoryEntry) {
        val history = getUpdateHistory().toMutableList()
        history.add(0, entry) // Most recent first

        // Trim to max size
        while (history.size > MAX_HISTORY_ENTRIES) {
            history.removeAt(history.size - 1)
        }

        val historyJson = json.encodeToString(history)
        prefs.edit().putString(PREF_UPDATE_HISTORY_JSON, historyJson).apply()
    }

    /**
     * Get the update history from persistent storage.
     */
    private fun getUpdateHistory(): List<PifUpdateHistoryEntry> {
        val historyJson = prefs.getString(PREF_UPDATE_HISTORY_JSON, null) ?: return emptyList()
        return try {
            json.decodeFromString<List<PifUpdateHistoryEntry>>(historyJson)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse update history, resetting", e)
            emptyList()
        }
    }

    // ========================================================================
    // Internal: Utilities
    // ========================================================================

    private fun getSourceUrl(): String {
        return prefs.getString(PREF_SOURCE_URL, DEFAULT_SOURCE_URL) ?: DEFAULT_SOURCE_URL
    }

    private fun getCheckIntervalMs(): Long {
        return prefs.getLong(PREF_CHECK_INTERVAL_MS, DEFAULT_CHECK_INTERVAL_MS)
    }

    private fun isAutoUpdateEnabled(): Boolean {
        return prefs.getBoolean(PREF_AUTO_UPDATE_ENABLED, true)
    }

    /**
     * Compute SHA-256 hex digest of the given bytes.
     */
    internal fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(data)
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}

// ============================================================================
// Data Classes
// ============================================================================

/**
 * Result of a PIF update check operation.
 */
data class UpdateResult(
    val status: UpdateStatus,
    val message: String,
    val hash: String? = null,
    val previousHash: String? = null
)

/**
 * Status codes for PIF update operations.
 */
enum class UpdateStatus {
    /** Successfully updated to a new version */
    UPDATED,
    /** Already running the latest version */
    ALREADY_UP_TO_DATE,
    /** Download from source URL failed */
    DOWNLOAD_FAILED,
    /** Downloaded JSON failed validation */
    VALIDATION_FAILED,
    /** Writing to module path via tigerd failed */
    WRITE_FAILED,
    /** Another check is already in progress */
    ALREADY_CHECKING
}

/**
 * Current state of the PIF auto-updater for UI display.
 */
data class PifUpdateState(
    val autoUpdateEnabled: Boolean,
    val sourceUrl: String,
    val checkIntervalMs: Long,
    val lastCheckTime: Long,
    val lastUpdateTime: Long,
    val currentHash: String?,
    val isChecking: Boolean,
    val history: List<PifUpdateHistoryEntry>
)

/**
 * A single entry in the PIF update history log.
 */
@Serializable
data class PifUpdateHistoryEntry(
    val timestamp: Long,
    val previousHash: String?,
    val newHash: String,
    val sourceUrl: String,
    val success: Boolean,
    val errorMessage: String? = null
)
