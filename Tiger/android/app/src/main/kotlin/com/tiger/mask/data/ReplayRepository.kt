package com.tiger.mask.data

import android.content.Context
import com.tiger.mask.data.db.ProfileDatabase
import com.tiger.mask.data.db.ReplayDao
import com.tiger.mask.data.db.ReplayTemplateEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.UUID

/**
 * Repository for managing network traffic replay templates.
 *
 * Bridges between:
 * - tigerd recording output (JSON files in /data/adb/tiger/recordings/)
 * - Room database (replay_templates table)
 * - Xposed module (via ConfigProvider → NetworkReplayHook)
 *
 * Responsibilities:
 * - Import captured entries from tigerd recording sessions into Room
 * - CRUD operations on replay templates
 * - Sanitize captured entries (auto-detect sensitive fields)
 * - Export templates for sharing
 *
 * Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
 */
class ReplayRepository(private val context: Context) {

    private val db: ProfileDatabase by lazy { ProfileDatabase.getInstance(context) }
    private val dao: ReplayDao by lazy { db.replayDao() }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    companion object {
        private const val RECORDING_DIR = "/data/adb/tiger/recordings"

        /** Sensitive field patterns for auto-sanitization (Requirement 29.3) */
        private val SENSITIVE_BODY_PATTERNS = listOf(
            Regex(""""password"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"password": "{{password}}"""",
            Regex(""""passwd"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"passwd": "{{password}}"""",
            Regex(""""token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"token": "{{token}}"""",
            Regex(""""access_token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"access_token": "{{access_token}}"""",
            Regex(""""refresh_token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"refresh_token": "{{refresh_token}}"""",
            Regex(""""session_id"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"session_id": "{{session_id}}"""",
            Regex(""""otp"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"otp": "{{otp}}"""",
            Regex(""""verification_code"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"verification_code": "{{verification_code}}"""",
            Regex(""""secret"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"secret": "{{secret}}"""",
            Regex(""""api_key"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"api_key": "{{api_key}}"""",
            Regex("""Bearer\s+[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE) to "Bearer {{bearer_token}}"
        )

        private val SENSITIVE_HEADER_KEYS = setOf(
            "authorization", "cookie", "set-cookie", "x-auth-token",
            "x-api-key", "x-session-id", "x-csrf-token", "x-request-id"
        )
    }

    // ========================================================================
    // Import from Recording Sessions
    // ========================================================================

    /**
     * Import captured entries from a recording session directory into Room.
     *
     * Reads JSON files produced by the mitmdump addon script (or built-in proxy),
     * sanitizes sensitive fields, and inserts as replay templates.
     *
     * @param sessionDir path to the recording session directory
     * @param targetPkg package name of the recorded app
     * @return number of entries imported
     */
    suspend fun importFromRecordingSession(sessionDir: String, targetPkg: String): Int {
        val dir = File(sessionDir)
        if (!dir.exists() || !dir.isDirectory) return 0

        val jsonFiles = dir.listFiles { file ->
            file.extension == "json" && file.name != "capture_addon.py"
        } ?: return 0

        var imported = 0
        for (file in jsonFiles) {
            try {
                val entry = parseAndSanitizeCapturedEntry(file, targetPkg)
                if (entry != null) {
                    dao.insert(entry)
                    imported++
                }
            } catch (_: Exception) {
                // Skip malformed entries
            }
        }
        return imported
    }

    /**
     * Scan all recording session directories and import any new entries.
     *
     * @return total number of new entries imported
     */
    suspend fun importAllPendingRecordings(): Int {
        val recordingsDir = File(RECORDING_DIR)
        if (!recordingsDir.exists()) return 0

        var totalImported = 0
        val sessionDirs = recordingsDir.listFiles { file -> file.isDirectory } ?: return 0

        for (sessionDir in sessionDirs) {
            // Extract package name from directory name (format: "pkg_timestamp")
            val dirName = sessionDir.name
            val underscoreIdx = dirName.lastIndexOf('_')
            val targetPkg = if (underscoreIdx > 0) {
                dirName.substring(0, underscoreIdx)
            } else {
                dirName
            }
            totalImported += importFromRecordingSession(sessionDir.absolutePath, targetPkg)
        }
        return totalImported
    }

    // ========================================================================
    // CRUD Operations
    // ========================================================================

    /**
     * Get all replay templates, ordered by recording time (newest first).
     */
    suspend fun listAll(): List<ReplayTemplateEntity> {
        return dao.listAll()
    }

    /**
     * Get replay templates for a specific package.
     */
    suspend fun getByPackage(packageName: String): List<ReplayTemplateEntity> {
        return dao.getByPkg(packageName)
    }

    /**
     * Get only enabled replay templates.
     */
    suspend fun getEnabled(): List<ReplayTemplateEntity> {
        return dao.getEnabled()
    }

    /**
     * Get enabled templates for a specific package.
     */
    suspend fun getEnabledByPackage(packageName: String): List<ReplayTemplateEntity> {
        return dao.getEnabledByPkg(packageName)
    }

    /**
     * Get a single template by ID.
     */
    suspend fun getById(templateId: String): ReplayTemplateEntity? {
        return dao.getById(templateId)
    }

    /**
     * Insert a new replay template.
     */
    suspend fun insert(template: ReplayTemplateEntity) {
        dao.insert(template)
    }

    /**
     * Update an existing replay template.
     */
    suspend fun update(template: ReplayTemplateEntity) {
        dao.update(template)
    }

    /**
     * Delete a template by ID.
     */
    suspend fun deleteById(templateId: String) {
        dao.deleteById(templateId)
    }

    /**
     * Delete all templates for a package.
     */
    suspend fun deleteByPackage(packageName: String) {
        dao.deleteByPkg(packageName)
    }

    /**
     * Enable/disable a template.
     */
    suspend fun setEnabled(templateId: String, enabled: Boolean) {
        dao.setEnabled(templateId, enabled)
    }

    /**
     * Disable all templates.
     */
    suspend fun disableAll() {
        dao.disableAll()
    }

    /**
     * Get template count.
     */
    suspend fun count(): Int {
        return dao.count()
    }

    /**
     * Get enabled template count.
     */
    suspend fun countEnabled(): Int {
        return dao.countEnabled()
    }

    // ========================================================================
    // Template Matching (for ConfigProvider to serve to Xposed)
    // ========================================================================

    /**
     * Find a matching template for a URL and method.
     * Used by ModuleConfigProvider to build the ReplayConfig for Xposed.
     */
    suspend fun findMatchingTemplate(url: String, method: String): ReplayTemplateEntity? {
        // Try exact match first
        return dao.findMatchingTemplate(url, method)
            ?: dao.findMatchingTemplateByPattern(url, method)
    }

    // ========================================================================
    // Sanitization (Requirement 29.3)
    // ========================================================================

    /**
     * Sanitize a body string by replacing sensitive fields with {{placeholder}} tokens.
     */
    fun sanitizeBody(body: String?): String {
        if (body.isNullOrEmpty()) return ""
        var result: String = body
        for ((pattern, replacement) in SENSITIVE_BODY_PATTERNS) {
            result = pattern.replace(result, replacement)
        }
        return result
    }

    /**
     * Sanitize headers by replacing sensitive header values with {{placeholder}} tokens.
     */
    fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
        return headers.mapValues { (key, value) ->
            if (key.lowercase() in SENSITIVE_HEADER_KEYS) {
                "{{${key.lowercase().replace('-', '_')}}}"
            } else {
                value
            }
        }
    }

    // ========================================================================
    // Internal: Parsing & Sanitization
    // ========================================================================

    /**
     * Parse a captured entry JSON file and convert to a sanitized ReplayTemplateEntity.
     */
    private fun parseAndSanitizeCapturedEntry(
        file: File,
        targetPkg: String
    ): ReplayTemplateEntity? {
        val content = file.readText(Charsets.UTF_8)
        val jsonElement = json.parseToJsonElement(content)
        val obj = jsonElement.jsonObject

        val url = obj["url"]?.jsonPrimitive?.content ?: return null
        val method = obj["method"]?.jsonPrimitive?.content ?: "GET"

        // Parse headers
        val requestHeaders = parseJsonHeaders(obj["request_headers"])
        val responseHeaders = parseJsonHeaders(obj["response_headers"])

        // Get bodies
        val requestBody = obj["request_body"]?.jsonPrimitive?.content
        val responseBody = obj["response_body"]?.jsonPrimitive?.content

        // Sanitize sensitive fields (Requirement 29.3)
        val sanitizedRequestHeaders = sanitizeHeaders(requestHeaders)
        val sanitizedResponseHeaders = sanitizeHeaders(responseHeaders)
        val sanitizedRequestBody = sanitizeBody(requestBody)
        val sanitizedResponseBody = sanitizeBody(responseBody)

        val responseStatus = obj["response_status"]?.jsonPrimitive?.intOrNull ?: 200
        val capturedAt = obj["captured_at"]?.jsonPrimitive?.longOrNull
            ?: System.currentTimeMillis()
        val latencyMs = obj["latency_ms"]?.jsonPrimitive?.intOrNull ?: 0
        val contentType = obj["content_type"]?.jsonPrimitive?.content

        return ReplayTemplateEntity(
            id = obj["id"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(),
            targetPkg = targetPkg,
            urlPattern = url,
            method = method,
            requestHeadersTemplate = json.encodeToString(
                kotlinx.serialization.json.JsonElement.serializer(),
                kotlinx.serialization.json.JsonObject(
                    sanitizedRequestHeaders.mapValues { (_, v) ->
                        kotlinx.serialization.json.JsonPrimitive(v)
                    }
                )
            ),
            requestBodyTemplate = sanitizedRequestBody,
            responseStatus = responseStatus,
            responseHeadersTemplate = json.encodeToString(
                kotlinx.serialization.json.JsonElement.serializer(),
                kotlinx.serialization.json.JsonObject(
                    sanitizedResponseHeaders.mapValues { (_, v) ->
                        kotlinx.serialization.json.JsonPrimitive(v)
                    }
                )
            ),
            responseBodyTemplate = sanitizedResponseBody,
            recordedAt = capturedAt,
            enabled = true,
            latencyMs = latencyMs,
            contentType = contentType
        )
    }

    /**
     * Parse a JSON element representing headers into a Map<String, String>.
     */
    private fun parseJsonHeaders(element: JsonElement?): Map<String, String> {
        if (element == null) return emptyMap()
        return try {
            element.jsonObject.mapValues { (_, v) -> v.jsonPrimitive.content }
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
