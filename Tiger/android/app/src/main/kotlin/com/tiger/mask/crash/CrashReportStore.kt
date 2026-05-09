package com.tiger.mask.crash

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.tencent.bugly.crashreport.CrashReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * CrashReportStore — Handles PII sanitization, batch partitioning, local storage
 * with retention policy, and network-aware upload logic for crash reports.
 *
 * Responsibilities:
 * 1. PII Sanitization: Regex-based replacement of UUIDs, IMEIs, MACs, package names
 * 2. Batch Partitioning: Split reports into batches where each batch ≤ 1MB
 * 3. Local Storage: Store reports in app's cache directory with 7-day retention and 10MB cap
 * 4. Upload Logic: Upload when network available, queue when offline
 *
 * Privacy guarantees:
 * - All crash messages are sanitized before storage or transmission
 * - UUIDs → [UUID_REDACTED]
 * - IMEIs (15 digits) → [IMEI_REDACTED]
 * - MAC addresses → [MAC_REDACTED]
 * - Package names (com.xxx.yyy) → [PKG_REDACTED]
 *
 * Requirements: 12.4, 12.5, 12.6
 */
class CrashReportStore(private val context: Context) {

    companion object {
        private const val TAG = "Tiger.CrashReportStore"

        /** Subdirectory within cache for crash reports */
        private const val CRASH_DIR = "crash_reports"

        /** File extension for stored crash reports */
        private const val REPORT_EXTENSION = ".crash"

        /** Maximum batch size: 1MB (1,048,576 bytes) — Requirement 12.4 */
        const val MAX_BATCH_SIZE_BYTES = 1_048_576

        /** Maximum local storage: 10MB — Requirement 12.6 */
        const val MAX_STORAGE_SIZE_BYTES = 10L * 1_048_576

        /** Maximum retention: 7 days in milliseconds — Requirement 12.6 */
        const val MAX_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        // ====================================================================
        // PII Regex Patterns (Requirement 12.5)
        // ====================================================================

        /**
         * UUID pattern: 8-4-4-4-12 hex characters separated by hyphens.
         * Example: 550e8400-e29b-41d4-a716-446655440000
         */
        private val UUID_PATTERN = Regex(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
        )

        /**
         * IMEI pattern: exactly 15 consecutive digits at word boundaries.
         * Example: 353456789012345
         */
        private val IMEI_PATTERN = Regex(
            "\\b\\d{15}\\b"
        )

        /**
         * MAC address pattern: six groups of two hex chars separated by colons or hyphens.
         * Example: AA:BB:CC:DD:EE:FF or AA-BB-CC-DD-EE-FF
         */
        private val MAC_PATTERN = Regex(
            "([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}"
        )

        /**
         * Package name pattern: com.xxx.yyy (Java/Android package name format).
         * Must start with "com." followed by at least two dot-separated segments.
         * Example: com.example.app, com.android.settings
         */
        private val PACKAGE_PATTERN = Regex(
            "com\\.\\w+(\\.\\w+)+"
        )

        /** Placeholder tokens for redacted PII */
        private const val UUID_PLACEHOLDER = "[UUID_REDACTED]"
        private const val IMEI_PLACEHOLDER = "[IMEI_REDACTED]"
        private const val MAC_PLACEHOLDER = "[MAC_REDACTED]"
        private const val PKG_PLACEHOLDER = "[PKG_REDACTED]"
    }

    /** Coroutine scope for background upload operations */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Mutex for thread-safe file operations */
    private val storageMutex = Mutex()

    /** Queue for reports pending upload when offline */
    private val pendingQueue = ConcurrentLinkedQueue<File>()

    /** Directory for storing crash report files */
    private val crashDir: File by lazy {
        File(context.cacheDir, CRASH_DIR).also { dir ->
            if (!dir.exists()) {
                dir.mkdirs()
            }
        }
    }

    // ========================================================================
    // PII Sanitization (Requirement 12.5)
    // ========================================================================

    /**
     * Sanitize a crash message by replacing all PII patterns with placeholder tokens.
     *
     * Replacement order matters — UUIDs are replaced first to avoid partial matches
     * with other patterns (e.g., a UUID contains hex chars that could match MAC patterns).
     *
     * Patterns replaced:
     * - UUIDs: `[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}` → [UUID_REDACTED]
     * - IMEIs: `\b\d{15}\b` → [IMEI_REDACTED]
     * - MACs: `([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}` → [MAC_REDACTED]
     * - Package names: `com\.\w+(\.\w+)+` → [PKG_REDACTED]
     *
     * @param message The raw crash message potentially containing PII
     * @return Sanitized message with all PII patterns replaced by placeholders
     */
    fun sanitizeMessage(message: String): String {
        // Order: UUID first (contains hex that could partially match MAC),
        // then MAC (contains hex pairs), then IMEI (pure digits), then package names
        var sanitized = message
        sanitized = UUID_PATTERN.replace(sanitized, UUID_PLACEHOLDER)
        sanitized = MAC_PATTERN.replace(sanitized, MAC_PLACEHOLDER)
        sanitized = IMEI_PATTERN.replace(sanitized, IMEI_PLACEHOLDER)
        sanitized = PACKAGE_PATTERN.replace(sanitized, PKG_PLACEHOLDER)
        return sanitized
    }

    // ========================================================================
    // Batch Partitioning (Requirement 12.4)
    // ========================================================================

    /**
     * Partition a list of crash reports into batches where each batch's total size
     * does not exceed 1MB (1,048,576 bytes).
     *
     * Algorithm:
     * - Iterate through reports in order
     * - Add each report to the current batch if it fits within the 1MB limit
     * - If adding a report would exceed the limit, start a new batch
     * - If a single report exceeds 1MB, it gets its own batch (unavoidable)
     *
     * Guarantees:
     * - Each batch ≤ 1MB (unless a single report exceeds 1MB)
     * - Every report appears in exactly one batch
     * - Report order is preserved within and across batches
     *
     * @param reports List of crash report data (each element is one report's bytes)
     * @return List of batches, where each batch is a list of reports
     */
    fun <T> batchReports(reports: List<T>, sizeExtractor: (T) -> Int): List<List<T>> {
        if (reports.isEmpty()) return emptyList()

        val batches = mutableListOf<List<T>>()
        var currentBatch = mutableListOf<T>()
        var currentBatchSize = 0

        for (report in reports) {
            val reportSize = sizeExtractor(report)

            if (currentBatch.isNotEmpty() && currentBatchSize + reportSize > MAX_BATCH_SIZE_BYTES) {
                // Current batch is full, start a new one
                batches.add(currentBatch.toList())
                currentBatch = mutableListOf()
                currentBatchSize = 0
            }

            currentBatch.add(report)
            currentBatchSize += reportSize
        }

        // Add the last batch if non-empty
        if (currentBatch.isNotEmpty()) {
            batches.add(currentBatch.toList())
        }

        return batches
    }

    /**
     * Convenience overload for File-based reports using file length as size.
     */
    fun batchReportFiles(reports: List<File>): List<List<File>> {
        return batchReports(reports) { it.length().toInt() }
    }

    // ========================================================================
    // Local Storage with Retention Policy (Requirement 12.6)
    // ========================================================================

    /**
     * Store a sanitized crash report to local storage.
     *
     * The report is written to the crash directory with a timestamp-based filename.
     * After writing, the retention policy is enforced (prune old + cap size).
     *
     * @param reportContent The sanitized crash report content
     * @return The file where the report was stored, or null if storage failed
     */
    suspend fun storeReport(reportContent: String): File? = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            try {
                // Generate unique filename with timestamp for ordering
                val timestamp = System.currentTimeMillis()
                val filename = "${timestamp}_${System.nanoTime()}$REPORT_EXTENSION"
                val reportFile = File(crashDir, filename)

                // Write sanitized content
                reportFile.writeText(reportContent, Charsets.UTF_8)

                Log.d(TAG, "Stored crash report: ${reportFile.name} (${reportFile.length()} bytes)")

                // Enforce retention policy after storing
                enforceRetentionPolicy()

                // Queue for upload
                pendingQueue.add(reportFile)

                reportFile
            } catch (e: Exception) {
                Log.e(TAG, "Failed to store crash report", e)
                null
            }
        }
    }

    /**
     * Enforce the retention policy on stored crash reports:
     * 1. Discard reports older than 7 days
     * 2. If remaining reports exceed 10MB total, discard oldest until within budget
     *
     * Reports are never discarded if they are within 7 days AND within the 10MB budget.
     */
    internal suspend fun enforceRetentionPolicy() {
        val now = System.currentTimeMillis()
        val allFiles = getStoredReports()

        // Phase 1: Remove reports older than 7 days
        val expiredFiles = allFiles.filter { file ->
            val fileAge = now - file.lastModified()
            fileAge > MAX_RETENTION_MS
        }

        for (file in expiredFiles) {
            if (file.delete()) {
                Log.d(TAG, "Pruned expired report: ${file.name}")
            }
        }

        // Phase 2: Cap total storage at 10MB (discard oldest first)
        val remainingFiles = getStoredReports().sortedBy { it.lastModified() }
        var totalSize = remainingFiles.sumOf { it.length() }

        if (totalSize > MAX_STORAGE_SIZE_BYTES) {
            Log.d(TAG, "Storage exceeds 10MB cap ($totalSize bytes), pruning oldest...")

            for (file in remainingFiles) {
                if (totalSize <= MAX_STORAGE_SIZE_BYTES) break
                val fileSize = file.length()
                if (file.delete()) {
                    totalSize -= fileSize
                    Log.d(TAG, "Pruned for size cap: ${file.name} ($fileSize bytes)")
                }
            }
        }
    }

    /**
     * Get all stored crash report files, sorted by modification time (oldest first).
     *
     * @return List of crash report files in the storage directory
     */
    fun getStoredReports(): List<File> {
        return crashDir.listFiles { file ->
            file.isFile && file.name.endsWith(REPORT_EXTENSION)
        }?.sortedBy { it.lastModified() } ?: emptyList()
    }

    /**
     * Get the total size of all stored crash reports in bytes.
     */
    fun getStorageUsedBytes(): Long {
        return getStoredReports().sumOf { it.length() }
    }

    /**
     * Get the count of stored crash reports.
     */
    fun getStoredReportCount(): Int {
        return getStoredReports().size
    }

    // ========================================================================
    // Upload Logic (Requirements 12.4, 12.6)
    // ========================================================================

    /**
     * Attempt to upload all pending crash reports.
     *
     * Behavior:
     * - If network is available: batch reports and upload each batch via Bugly
     * - If network is unavailable: reports remain queued for later upload
     *
     * This method is safe to call repeatedly — it's idempotent and non-blocking.
     * Upload happens on a background coroutine.
     */
    fun triggerUpload() {
        scope.launch {
            uploadPendingReports()
        }
    }

    /**
     * Upload pending crash reports if network is available.
     *
     * Algorithm:
     * 1. Check network connectivity
     * 2. If offline, return (reports stay queued)
     * 3. If online, gather all stored reports
     * 4. Partition into batches ≤ 1MB
     * 5. Upload each batch via Bugly SDK
     * 6. Delete successfully uploaded reports
     */
    suspend fun uploadPendingReports(): Boolean = withContext(Dispatchers.IO) {
        if (!isNetworkAvailable()) {
            Log.d(TAG, "Network unavailable, reports remain queued for later upload")
            return@withContext false
        }

        storageMutex.withLock {
            val reports = getStoredReports()
            if (reports.isEmpty()) {
                Log.d(TAG, "No pending reports to upload")
                return@withContext true
            }

            Log.i(TAG, "Uploading ${reports.size} pending crash reports...")

            // Partition into batches ≤ 1MB
            val batches = batchReportFiles(reports)
            Log.d(TAG, "Partitioned into ${batches.size} batches")

            var allSuccess = true
            for ((index, batch) in batches.withIndex()) {
                val batchSize = batch.sumOf { it.length() }
                Log.d(TAG, "Uploading batch ${index + 1}/${batches.size} ($batchSize bytes, ${batch.size} reports)")

                val success = uploadBatch(batch)
                if (success) {
                    // Delete successfully uploaded reports
                    for (file in batch) {
                        if (file.delete()) {
                            pendingQueue.remove(file)
                        }
                    }
                    Log.d(TAG, "Batch ${index + 1} uploaded and cleaned up")
                } else {
                    Log.w(TAG, "Batch ${index + 1} upload failed, will retry later")
                    allSuccess = false
                    // Stop uploading remaining batches on failure (retry later)
                    break
                }
            }

            allSuccess
        }
    }

    /**
     * Upload a single batch of crash reports via Bugly SDK.
     *
     * Each report in the batch is posted as a caught exception with the sanitized
     * crash content attached as extra data.
     *
     * @param batch List of report files to upload in this batch
     * @return true if all reports in the batch were uploaded successfully
     */
    private fun uploadBatch(batch: List<File>): Boolean {
        return try {
            for (file in batch) {
                val content = file.readText(Charsets.UTF_8)
                // Post via Bugly as a custom log/exception
                CrashReport.postCatchedException(
                    CrashReportUploadException(content)
                )
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upload batch", e)
            false
        }
    }

    // ========================================================================
    // Network Connectivity Check
    // ========================================================================

    /**
     * Check if network connectivity is available for uploading crash reports.
     *
     * Uses ConnectivityManager with NetworkCapabilities API (Android M+) for
     * accurate connectivity detection including WiFi, cellular, and ethernet.
     *
     * @return true if the device has active internet connectivity
     */
    fun isNetworkAvailable(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            @Suppress("DEPRECATION")
            val networkInfo = connectivityManager.activeNetworkInfo
            @Suppress("DEPRECATION")
            return networkInfo?.isConnected == true
        }
    }

    // ========================================================================
    // Lifecycle
    // ========================================================================

    /**
     * Called when network connectivity changes.
     * Triggers upload of any pending reports when connectivity is restored.
     */
    fun onNetworkAvailable() {
        Log.d(TAG, "Network available, triggering pending report upload")
        triggerUpload()
    }

    /**
     * Store and optionally upload a crash report.
     *
     * This is the primary entry point for the crash reporting pipeline:
     * 1. Sanitize the message (remove PII)
     * 2. Store locally (with retention enforcement)
     * 3. Attempt upload if network is available
     *
     * @param rawMessage The raw crash report message (may contain PII)
     * @param metadata Additional metadata to include (already sanitized by caller)
     */
    suspend fun processReport(rawMessage: String, metadata: Map<String, String> = emptyMap()) {
        // 1. Sanitize PII from the message
        val sanitizedMessage = sanitizeMessage(rawMessage)

        // 2. Build the full report content with metadata
        val reportContent = buildReportContent(sanitizedMessage, metadata)

        // 3. Store locally
        storeReport(reportContent)

        // 4. Attempt upload (non-blocking)
        triggerUpload()
    }

    /**
     * Build the full report content string from sanitized message and metadata.
     */
    private fun buildReportContent(
        sanitizedMessage: String,
        metadata: Map<String, String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("--- Tiger Crash Report ---")
        sb.appendLine("timestamp=${System.currentTimeMillis()}")

        for ((key, value) in metadata) {
            sb.appendLine("$key=$value")
        }

        sb.appendLine("---")
        sb.appendLine(sanitizedMessage)
        return sb.toString()
    }

    /**
     * Clear all stored crash reports. Used for testing or user-initiated cleanup.
     */
    suspend fun clearAll() = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val files = getStoredReports()
            var deleted = 0
            for (file in files) {
                if (file.delete()) deleted++
            }
            pendingQueue.clear()
            Log.i(TAG, "Cleared $deleted crash reports")
        }
    }

    // ========================================================================
    // Internal Exception Type for Bugly Upload
    // ========================================================================

    /**
     * Lightweight exception wrapper used to upload crash report content via Bugly's
     * `postCatchedException` API. The message contains the sanitized report content.
     */
    private class CrashReportUploadException(
        message: String
    ) : Exception("CrashReport: ${message.take(256)}")
}
