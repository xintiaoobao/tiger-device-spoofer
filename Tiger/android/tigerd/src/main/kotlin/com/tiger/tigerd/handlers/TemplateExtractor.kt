package com.tiger.tigerd.handlers

import com.tiger.tigerd.TigerdMain
import java.io.File
import java.util.UUID
import java.util.regex.Pattern

/**
 * TemplateExtractor — Extracts replay templates from captured HTTP traffic.
 *
 * Processes raw captured request/response pairs and produces structured
 * template entries suitable for storage in the replay_templates database.
 *
 * Extraction includes:
 * - URL pattern extraction (exact URL or generalized pattern)
 * - HTTP method capture
 * - Request/response header structure (with sensitive values sanitized)
 * - Request/response body structure (with sensitive fields replaced by {{placeholder}})
 * - Timing information (latency)
 *
 * Requirements: 29.1, 29.3
 */
object TemplateExtractor {

    private const val TAG = "TemplateExtractor"

    /**
     * Represents a single extracted template from captured traffic.
     */
    data class ExtractedTemplate(
        val id: String,
        val url: String,
        val method: String,
        val requestHeaders: Map<String, String>,
        val requestBody: String,
        val responseStatus: Int,
        val responseHeaders: Map<String, String>,
        val responseBody: String,
        val capturedAt: Long,
        val latencyMs: Int,
        val contentType: String
    )

    /**
     * Extract templates from all JSON files in a recording session directory.
     *
     * @param sessionDir path to the recording session directory
     * @return list of extracted templates
     */
    fun extractFromSession(sessionDir: String): List<ExtractedTemplate> {
        val dir = File(sessionDir)
        if (!dir.exists() || !dir.isDirectory) return emptyList()

        val jsonFiles = dir.listFiles { file ->
            file.extension == "json" && !file.name.startsWith("capture_addon")
        } ?: return emptyList()

        val templates = mutableListOf<ExtractedTemplate>()
        for (file in jsonFiles) {
            try {
                val template = extractFromFile(file)
                if (template != null) {
                    templates.add(template)
                }
            } catch (e: Exception) {
                TigerdMain.logError("$TAG: Failed to extract from ${file.name}: ${e.message}")
            }
        }

        TigerdMain.log("$TAG: Extracted ${templates.size} templates from $sessionDir")
        return templates
    }

    /**
     * Extract a single template from a captured entry JSON file.
     *
     * Expected JSON format (produced by mitmdump addon or built-in proxy):
     * {
     *   "id": "uuid",
     *   "url": "https://api.example.com/v1/login",
     *   "method": "POST",
     *   "request_headers": {"Content-Type": "application/json", ...},
     *   "request_body": "{\"username\":\"user\",\"password\":\"secret\"}",
     *   "response_status": 200,
     *   "response_headers": {"Content-Type": "application/json", ...},
     *   "response_body": "{\"token\":\"abc123\",\"expires_in\":3600}",
     *   "captured_at": 1705000000000,
     *   "latency_ms": 150,
     *   "content_type": "application/json"
     * }
     */
    private fun extractFromFile(file: File): ExtractedTemplate? {
        val content = file.readText(Charsets.UTF_8).trim()
        if (content.isEmpty() || !content.startsWith("{")) return null

        // Simple JSON parsing (no external dependency in tigerd)
        val url = extractJsonString(content, "url") ?: return null
        val method = extractJsonString(content, "method") ?: "GET"
        val requestBody = extractJsonString(content, "request_body") ?: ""
        val responseBody = extractJsonString(content, "response_body") ?: ""
        val responseStatus = extractJsonInt(content, "response_status") ?: 200
        val capturedAt = extractJsonLong(content, "captured_at") ?: System.currentTimeMillis()
        val latencyMs = extractJsonInt(content, "latency_ms") ?: 0
        val contentType = extractJsonString(content, "content_type") ?: ""
        val id = extractJsonString(content, "id") ?: UUID.randomUUID().toString()

        // Extract headers as maps
        val requestHeaders = extractJsonObject(content, "request_headers")
        val responseHeaders = extractJsonObject(content, "response_headers")

        // Apply sanitization
        val sanitizedRequestHeaders = Sanitizer.sanitizeHeaderMap(requestHeaders)
        val sanitizedResponseHeaders = Sanitizer.sanitizeHeaderMap(responseHeaders)
        val sanitizedRequestBody = Sanitizer.sanitizeBody(requestBody)
        val sanitizedResponseBody = Sanitizer.sanitizeBody(responseBody)

        return ExtractedTemplate(
            id = id,
            url = url,
            method = method.uppercase(),
            requestHeaders = sanitizedRequestHeaders,
            requestBody = sanitizedRequestBody,
            responseStatus = responseStatus,
            responseHeaders = sanitizedResponseHeaders,
            responseBody = sanitizedResponseBody,
            capturedAt = capturedAt,
            latencyMs = latencyMs,
            contentType = contentType
        )
    }

    /**
     * Generate a URL pattern from a concrete URL.
     *
     * Heuristics:
     * - UUIDs in path segments → replaced with *
     * - Numeric IDs in path segments → replaced with *
     * - Query parameters preserved as-is (they're part of the match)
     *
     * @param url the concrete URL to generalize
     * @return a pattern string suitable for matching
     */
    fun generalizeUrlPattern(url: String): String {
        // Split URL into base and query
        val queryIdx = url.indexOf('?')
        val basePath = if (queryIdx > 0) url.substring(0, queryIdx) else url
        val query = if (queryIdx > 0) url.substring(queryIdx) else ""

        // Replace UUID-like segments
        var pattern = UUID_PATTERN.matcher(basePath).replaceAll("*")

        // Replace pure numeric segments (likely IDs)
        pattern = NUMERIC_ID_PATTERN.matcher(pattern).replaceAll("/*")

        return pattern + query
    }

    // ========================================================================
    // Sanitizer — Auto-detect and replace sensitive fields
    // ========================================================================

    /**
     * Sanitizer for auto-detecting and replacing sensitive fields.
     * Implements Requirement 29.3.
     */
    object Sanitizer {

        private val SENSITIVE_BODY_PATTERNS = listOf(
            Pattern.compile(""""password"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"password": "{{password}}"""",
            Pattern.compile(""""passwd"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"passwd": "{{password}}"""",
            Pattern.compile(""""token"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"token": "{{token}}"""",
            Pattern.compile(""""access_token"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"access_token": "{{access_token}}"""",
            Pattern.compile(""""refresh_token"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"refresh_token": "{{refresh_token}}"""",
            Pattern.compile(""""session_id"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"session_id": "{{session_id}}"""",
            Pattern.compile(""""sessionId"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"sessionId": "{{session_id}}"""",
            Pattern.compile(""""otp"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"otp": "{{otp}}"""",
            Pattern.compile(""""verification_code"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"verification_code": "{{verification_code}}"""",
            Pattern.compile(""""verifyCode"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"verifyCode": "{{otp}}"""",
            Pattern.compile(""""smsCode"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"smsCode": "{{otp}}"""",
            Pattern.compile(""""secret"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"secret": "{{secret}}"""",
            Pattern.compile(""""api_key"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"api_key": "{{api_key}}"""",
            Pattern.compile(""""apiKey"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"apiKey": "{{api_key}}"""",
            Pattern.compile(""""authorization"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"authorization": "{{authorization}}"""",
            Pattern.compile("""Bearer\s+[A-Za-z0-9\-._~+/]+=*""", Pattern.CASE_INSENSITIVE) to "Bearer {{bearer_token}}",
            Pattern.compile(""""id_token"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"id_token": "{{id_token}}"""",
            Pattern.compile(""""csrf"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"csrf": "{{csrf}}"""",
            Pattern.compile(""""csrfToken"\s*:\s*"[^"]*"""", Pattern.CASE_INSENSITIVE) to """"csrfToken": "{{csrf}}"""",
        )

        private val SENSITIVE_HEADER_KEYS = setOf(
            "authorization", "cookie", "set-cookie", "x-auth-token",
            "x-api-key", "x-session-id", "x-csrf-token", "x-request-id",
            "x-access-token", "proxy-authorization"
        )

        /**
         * Sanitize a request/response body by replacing sensitive fields with placeholders.
         */
        fun sanitizeBody(body: String?): String {
            if (body.isNullOrEmpty()) return ""
            var result = body
            for ((pattern, replacement) in SENSITIVE_BODY_PATTERNS) {
                result = pattern.matcher(result).replaceAll(replacement)
            }
            return result
        }

        /**
         * Sanitize a header map by replacing sensitive header values with placeholders.
         */
        fun sanitizeHeaderMap(headers: Map<String, String>): Map<String, String> {
            return headers.mapValues { (key, value) ->
                if (key.lowercase() in SENSITIVE_HEADER_KEYS) {
                    "{{${key.lowercase().replace('-', '_')}}}"
                } else {
                    value
                }
            }
        }
    }

    // ========================================================================
    // Simple JSON Parsing Utilities (no external dependencies in tigerd)
    // ========================================================================

    private val UUID_PATTERN = Pattern.compile(
        "/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
        Pattern.CASE_INSENSITIVE
    )

    private val NUMERIC_ID_PATTERN = Pattern.compile("/\\d{4,}")

    /**
     * Extract a string value from a JSON object by key.
     * Simple regex-based extraction (no full JSON parser in tigerd).
     */
    private fun extractJsonString(json: String, key: String): String? {
        // Match "key": "value" (handling escaped quotes in value)
        val pattern = Pattern.compile(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val matcher = pattern.matcher(json)
        if (matcher.find()) {
            return matcher.group(1)?.replace("\\\"", "\"")?.replace("\\\\", "\\")
        }
        return null
    }

    /**
     * Extract an integer value from a JSON object by key.
     */
    private fun extractJsonInt(json: String, key: String): Int? {
        val pattern = Pattern.compile(""""$key"\s*:\s*(\d+)""")
        val matcher = pattern.matcher(json)
        if (matcher.find()) {
            return matcher.group(1)?.toIntOrNull()
        }
        return null
    }

    /**
     * Extract a long value from a JSON object by key.
     */
    private fun extractJsonLong(json: String, key: String): Long? {
        val pattern = Pattern.compile(""""$key"\s*:\s*(\d+)""")
        val matcher = pattern.matcher(json)
        if (matcher.find()) {
            return matcher.group(1)?.toLongOrNull()
        }
        return null
    }

    /**
     * Extract a JSON object (as Map<String, String>) from a JSON string by key.
     * Only handles flat string-value objects.
     */
    private fun extractJsonObject(json: String, key: String): Map<String, String> {
        // Find the object start
        val keyPattern = """"$key"\s*:\s*\{"""
        val keyMatcher = Pattern.compile(keyPattern).matcher(json)
        if (!keyMatcher.find()) return emptyMap()

        val startIdx = keyMatcher.end() - 1 // Position of '{'
        var depth = 0
        var endIdx = startIdx

        // Find matching closing brace
        for (i in startIdx until json.length) {
            when (json[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        endIdx = i
                        break
                    }
                }
            }
        }

        if (endIdx <= startIdx) return emptyMap()

        val objectContent = json.substring(startIdx + 1, endIdx).trim()
        if (objectContent.isEmpty()) return emptyMap()

        // Parse key-value pairs
        val result = mutableMapOf<String, String>()
        val pairPattern = Pattern.compile(""""([^"]+)"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val pairMatcher = pairPattern.matcher(objectContent)
        while (pairMatcher.find()) {
            val k = pairMatcher.group(1) ?: continue
            val v = pairMatcher.group(2)?.replace("\\\"", "\"")?.replace("\\\\", "\\") ?: ""
            result[k] = v
        }

        return result
    }
}
