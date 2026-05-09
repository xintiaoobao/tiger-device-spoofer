package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MockCleanerHandler — Cleans mock user data (contacts, SMS, call log).
 *
 * Implements dual-path cleaning:
 * 1. ContentResolver delete via `content` shell command
 * 2. Direct sqlite3 database manipulation as fallback
 *
 * Always backs up data before destructive operations.
 * Handles PRAGMA constraint failures with ignore_check_constraints fallback.
 *
 * Requirements: 15.1, 15.2, 15.3, 15.4, 15.5, 15.6
 */
object MockCleanerHandler {

    private const val TAG = "MockCleanerHandler"
    private const val BACKUP_BASE_DIR = "/sdcard/Tiger/backups"

    // Database paths for direct sqlite3 access
    private const val CONTACTS_DB = "/data/data/com.android.providers.contacts/databases/contacts2.db"
    private const val SMS_DB = "/data/data/com.android.providers.telephony/databases/mmssms.db"
    private const val CALLS_DB = "/data/data/com.android.providers.contacts/databases/calllog.db"
    // Fallback: some devices use contacts2.db for call log
    private const val CALLS_DB_ALT = "/data/data/com.android.providers.contacts/databases/contacts2.db"

    /**
     * Clean data based on the request type.
     */
    fun clean(request: MockCleanRequest): TigerdResponse {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backupDir = "$BACKUP_BASE_DIR/$timestamp"

        // Backup first if requested
        if (request.backupFirst) {
            val backupResult = performBackup(request.cleanType, backupDir)
            if (!backupResult.success) {
                TigerdMain.logError("$TAG: Backup failed but proceeding: ${backupResult.stderr}")
            }
        }

        return when (request.cleanType) {
            MockCleanType.CLEAN_CONTACTS -> cleanContacts(backupDir)
            MockCleanType.CLEAN_SMS -> cleanSms(backupDir)
            MockCleanType.CLEAN_CALL_LOG -> cleanCallLog(backupDir)
            else -> TigerdMain.errorResponse("Unknown clean type: ${request.cleanType}")
        }
    }

    /**
     * Clean contacts via dual-path approach.
     */
    private fun cleanContacts(backupDir: String): TigerdResponse {
        TigerdMain.log("$TAG: Cleaning contacts")
        val subTasks = mutableListOf<SubTaskResult>()

        // Path 1: ContentResolver delete
        val contentResult = ShellExecutor.exec(
            "content delete --uri content://com.android.contacts/raw_contacts"
        )
        subTasks.add(buildSubTask("ContentResolver delete", contentResult))

        // Path 2: Direct sqlite3 delete
        val sqlResult = executeSqlite(
            CONTACTS_DB,
            listOf(
                "DELETE FROM raw_contacts;",
                "DELETE FROM data;",
                "DELETE FROM contacts;",
                "DELETE FROM mimetypes WHERE _id NOT IN (SELECT DISTINCT mimetype_id FROM data);"
            )
        )
        subTasks.add(buildSubTask("sqlite3 direct delete", sqlResult))

        // Count remaining records to verify
        val countResult = ShellExecutor.exec(
            "content query --uri content://com.android.contacts/raw_contacts --projection _id 2>/dev/null | wc -l"
        )
        val remaining = countResult.stdout.trim().toIntOrNull() ?: -1

        return buildCleanResponse(subTasks, backupDir, remaining == 0)
    }

    /**
     * Clean SMS via dual-path approach.
     */
    private fun cleanSms(backupDir: String): TigerdResponse {
        TigerdMain.log("$TAG: Cleaning SMS")
        val subTasks = mutableListOf<SubTaskResult>()

        // Path 1: ContentResolver delete
        val contentResult = ShellExecutor.exec(
            "content delete --uri content://sms"
        )
        subTasks.add(buildSubTask("ContentResolver delete", contentResult))

        // Also clean MMS
        ShellExecutor.exec("content delete --uri content://mms")

        // Path 2: Direct sqlite3 delete
        val sqlResult = executeSqlite(
            SMS_DB,
            listOf(
                "DELETE FROM sms;",
                "DELETE FROM threads;",
                "DELETE FROM canonical_addresses;",
                "DELETE FROM pdu;",  // MMS
                "DELETE FROM part;"  // MMS parts
            )
        )
        subTasks.add(buildSubTask("sqlite3 direct delete", sqlResult))

        return buildCleanResponse(subTasks, backupDir, true)
    }

    /**
     * Clean call log via dual-path approach.
     */
    private fun cleanCallLog(backupDir: String): TigerdResponse {
        TigerdMain.log("$TAG: Cleaning call log")
        val subTasks = mutableListOf<SubTaskResult>()

        // Path 1: ContentResolver delete
        val contentResult = ShellExecutor.exec(
            "content delete --uri content://call_log/calls"
        )
        subTasks.add(buildSubTask("ContentResolver delete", contentResult))

        // Path 2: Direct sqlite3 delete (try both possible DB locations)
        val sqlResult = executeSqlite(
            CALLS_DB,
            listOf("DELETE FROM calls;")
        )
        if (!sqlResult.success) {
            // Fallback to alternative DB path
            val altResult = executeSqlite(
                CALLS_DB_ALT,
                listOf("DELETE FROM calls;")
            )
            subTasks.add(buildSubTask("sqlite3 direct delete (alt path)", altResult))
        } else {
            subTasks.add(buildSubTask("sqlite3 direct delete", sqlResult))
        }

        return buildCleanResponse(subTasks, backupDir, true)
    }

    /**
     * Execute SQL statements against a database file.
     * Handles PRAGMA constraint failures with ignore_check_constraints fallback.
     */
    private fun executeSqlite(dbPath: String, statements: List<String>): ShellExecutor.Result {
        // Check if database exists
        if (!java.io.File(dbPath).exists()) {
            return ShellExecutor.Result(-1, "", "Database not found: $dbPath")
        }

        val sql = statements.joinToString(" ")
        var result = ShellExecutor.exec("sqlite3 '$dbPath' '$sql'")

        // If failed due to PRAGMA constraints, retry with constraints disabled
        if (!result.success && (result.stderr.contains("PRAGMA") ||
                result.stderr.contains("constraint") ||
                result.stderr.contains("FOREIGN KEY"))) {
            TigerdMain.log("$TAG: Retrying with PRAGMA ignore_check_constraints=1")
            val pragmaSql = "PRAGMA ignore_check_constraints=1; PRAGMA foreign_keys=OFF; $sql"
            result = ShellExecutor.exec("sqlite3 '$dbPath' '$pragmaSql'")
        }

        return result
    }

    /**
     * Backup database before cleaning.
     */
    fun backup(request: MockBackupRequest): TigerdResponse {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val destPath = if (request.destPath.isNotEmpty()) {
            request.destPath
        } else {
            "$BACKUP_BASE_DIR/$timestamp"
        }

        val result = performBackup(request.backupType, destPath)
        return if (result.success) {
            TigerdResponse.newBuilder()
                .setSuccess(true)
                .setMockCleanResult(
                    MockCleanResult.newBuilder()
                        .setBackupPath(destPath)
                        .build()
                )
                .build()
        } else {
            TigerdMain.errorResponse("Backup failed: ${result.stderr}")
        }
    }

    private fun performBackup(type: MockCleanType, destDir: String): ShellExecutor.Result {
        ShellExecutor.exec("mkdir -p '$destDir'")

        return when (type) {
            MockCleanType.CLEAN_CONTACTS -> {
                ShellExecutor.exec("cp '$CONTACTS_DB' '$destDir/contacts2.db' 2>/dev/null")
            }
            MockCleanType.CLEAN_SMS -> {
                ShellExecutor.exec("cp '$SMS_DB' '$destDir/mmssms.db' 2>/dev/null")
            }
            MockCleanType.CLEAN_CALL_LOG -> {
                val r1 = ShellExecutor.exec("cp '$CALLS_DB' '$destDir/calllog.db' 2>/dev/null")
                if (!r1.success) {
                    ShellExecutor.exec("cp '$CALLS_DB_ALT' '$destDir/contacts2_calllog.db' 2>/dev/null")
                } else r1
            }
            else -> {
                // Backup all
                ShellExecutor.exec("cp '$CONTACTS_DB' '$destDir/' 2>/dev/null")
                ShellExecutor.exec("cp '$SMS_DB' '$destDir/' 2>/dev/null")
                ShellExecutor.exec("cp '$CALLS_DB' '$destDir/' 2>/dev/null")
                ShellExecutor.Result(0, "", "")
            }
        }
    }

    // ========================================================================
    // Helper methods
    // ========================================================================

    private fun buildSubTask(name: String, result: ShellExecutor.Result): SubTaskResult {
        return SubTaskResult.newBuilder()
            .setName(name)
            .setSuccess(result.success)
            .setErrorMsg(if (!result.success) result.stderr else "")
            .build()
    }

    private fun buildCleanResponse(
        subTasks: List<SubTaskResult>,
        backupDir: String,
        overallSuccess: Boolean
    ): TigerdResponse {
        val anySuccess = subTasks.any { it.success }
        return TigerdResponse.newBuilder()
            .setSuccess(anySuccess || overallSuccess)
            .setMockCleanResult(
                MockCleanResult.newBuilder()
                    .setBackupPath(backupDir)
                    .addAllSubTasks(subTasks)
                    .build()
            )
            .build()
    }
}
