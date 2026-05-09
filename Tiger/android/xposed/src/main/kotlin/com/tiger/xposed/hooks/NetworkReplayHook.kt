package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * Network Traffic Replay Hook — Intercepts HTTP requests in target apps and
 * returns pre-recorded template responses when URL matches the replay database.
 *
 * Hooks:
 * 1. OkHttp3 Interceptor Chain — Intercepts at the application interceptor level
 * 2. HttpURLConnection — Intercepts getInputStream/getResponseCode
 *
 * Placeholder substitution supports:
 * - {{timestamp}} → current epoch millis
 * - {{uuid}} → random UUID
 * - {{bearer_token}} → configured auth token
 * - {{date}} → current ISO date
 * - Custom placeholders from config
 *
 * Requirements: 29.2, 29.5
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object NetworkReplayHook {

    private const val TAG = "Tiger.NetworkReplay"

    /**
     * Cached replay templates loaded from the Tiger app's Room database
     * via ContentProvider. Key = "METHOD:URL_PATTERN"
     */
    private val replayCache = ConcurrentHashMap<String, ReplayTemplate>()

    /** Whether replay mode is currently active */
    @Volatile
    private var replayEnabled = false

    /** Custom placeholder values for substitution */
    private val placeholderValues = ConcurrentHashMap<String, String>()

    /**
     * A replay template loaded from the database.
     */
    data class ReplayTemplate(
        val id: String,
        val urlPattern: String,
        val method: String,
        val responseStatus: Int,
        val responseHeaders: Map<String, String>,
        val responseBody: String,
        val latencyMs: Int,
        val contentType: String?
    )

    /**
     * Install replay hooks for the target package.
     *
     * Loads replay templates from the Tiger ConfigProvider via ContentResolver query.
     * If no enabled templates are found, hooks are still installed but remain dormant
     * (zero overhead — just a boolean check on each request).
     *
     * @param lpparam the loaded package parameters
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Try to load replay templates from ConfigProvider
        val context = try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApp = activityThread.getMethod("currentApplication")
            currentApp.invoke(null) as? android.content.Context
        } catch (_: Exception) { null }

        if (context != null) {
            refreshCache(context)
        }

        // Also load from config payload if available (backward compatibility)
        val replayConfig = config.replay
        if (replayConfig != null && replayConfig.enabled) {
            loadTemplatesFromConfig(replayConfig)
            replayConfig.placeholders.forEach { (key, value) ->
                placeholderValues[key] = value
            }
        }

        // If no templates loaded from either source, remain dormant
        if (replayCache.isEmpty()) {
            log("install: No replay templates found for ${lpparam.packageName}, hooks dormant")
        } else {
            replayEnabled = true
            log("install: ${replayCache.size} replay templates active for ${lpparam.packageName}")
        }

        // Hook OkHttp3 interceptor chain
        hookOkHttp3(lpparam.classLoader)

        // Hook HttpURLConnection
        hookHttpURLConnection(lpparam.classLoader)

        log("install: Replay hooks installed for ${lpparam.packageName}")
    }

    /**
     * Load replay templates from the config payload into the cache.
     */
    private fun loadTemplatesFromConfig(replayConfig: ConfigBridge.ReplayConfig) {
        replayCache.clear()
        for (templateConfig in replayConfig.templates) {
            val template = ReplayTemplate(
                id = templateConfig.id,
                urlPattern = templateConfig.urlPattern,
                method = templateConfig.method,
                responseStatus = templateConfig.responseStatus,
                responseHeaders = templateConfig.responseHeaders,
                responseBody = templateConfig.responseBody,
                latencyMs = templateConfig.latencyMs,
                contentType = templateConfig.contentType
            )
            val key = "${template.method}:${template.urlPattern}"
            replayCache[key] = template
        }
    }

    /**
     * Refresh replay cache from ContentProvider (called on config change notification).
     */
    fun refreshCache(context: Context) {
        try {
            val uri = Uri.parse("content://com.tiger.mask.config/replay_templates")
            val resolver: ContentResolver = context.contentResolver
            val cursor: Cursor? = resolver.query(uri, null, null, null, null)
            cursor?.use {
                replayCache.clear()
                while (it.moveToNext()) {
                    val template = cursorToTemplate(it)
                    if (template != null) {
                        val key = "${template.method}:${template.urlPattern}"
                        replayCache[key] = template
                    }
                }
            }
            log("refreshCache: Loaded ${replayCache.size} templates")
        } catch (e: Exception) {
            log("refreshCache: Failed - ${e.message}")
        }
    }

    private fun cursorToTemplate(cursor: Cursor): ReplayTemplate? {
        return try {
            ReplayTemplate(
                id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
                urlPattern = cursor.getString(cursor.getColumnIndexOrThrow("url_pattern")),
                method = cursor.getString(cursor.getColumnIndexOrThrow("method")),
                responseStatus = cursor.getInt(cursor.getColumnIndexOrThrow("response_status")),
                responseHeaders = parseHeadersJson(
                    cursor.getString(cursor.getColumnIndexOrThrow("response_headers_template"))
                ),
                responseBody = cursor.getString(cursor.getColumnIndexOrThrow("response_body_template")) ?: "",
                latencyMs = cursor.getInt(cursor.getColumnIndexOrThrow("latency_ms")),
                contentType = cursor.getString(cursor.getColumnIndexOrThrow("content_type"))
            )
        } catch (e: Exception) {
            log("cursorToTemplate: Failed - ${e.message}")
            null
        }
    }

    // ========================================================================
    // URL Matching
    // ========================================================================

    /**
     * Find a matching replay template for the given URL and method.
     * Supports exact match and wildcard patterns.
     */
    private fun findMatchingTemplate(url: String, method: String): ReplayTemplate? {
        if (!replayEnabled || replayCache.isEmpty()) return null

        // Try exact match first
        val exactKey = "$method:$url"
        replayCache[exactKey]?.let { return it }

        // Try pattern matching (URL patterns may contain wildcards)
        for ((key, template) in replayCache) {
            if (!key.startsWith("$method:")) continue
            val pattern = template.urlPattern
            if (urlMatchesPattern(url, pattern)) {
                return template
            }
        }

        return null
    }

    /**
     * Check if a URL matches a pattern. Supports:
     * - Exact match
     * - Wildcard (*) matching
     * - Regex patterns (prefixed with "regex:")
     */
    private fun urlMatchesPattern(url: String, pattern: String): Boolean {
        if (url == pattern) return true

        // Regex pattern
        if (pattern.startsWith("regex:")) {
            return try {
                Pattern.matches(pattern.removePrefix("regex:"), url)
            } catch (_: Exception) {
                false
            }
        }

        // Wildcard pattern: convert * to regex .*
        if (pattern.contains("*")) {
            val regex = pattern
                .replace(".", "\\.")
                .replace("*", ".*")
            return try {
                Pattern.matches(regex, url)
            } catch (_: Exception) {
                false
            }
        }

        // URL prefix match (pattern without trailing path matches any sub-path)
        if (!pattern.contains("*") && url.startsWith(pattern)) {
            return true
        }

        return false
    }

    // ========================================================================
    // Placeholder Substitution
    // ========================================================================

    /**
     * Replace {{placeholder}} tokens in the response body/headers with actual values.
     */
    private fun substitutePlaceholders(text: String): String {
        if (!text.contains("{{")) return text

        var result = text

        // Built-in placeholders
        result = result.replace("{{timestamp}}", System.currentTimeMillis().toString())
        result = result.replace("{{uuid}}", java.util.UUID.randomUUID().toString())
        result = result.replace("{{date}}", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'",
            java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date()))
        result = result.replace("{{unix_time}}", (System.currentTimeMillis() / 1000).toString())

        // Custom placeholders from config
        for ((key, value) in placeholderValues) {
            result = result.replace("{{$key}}", value)
        }

        return result
    }

    // ========================================================================
    // OkHttp3 Hooks
    // ========================================================================

    /**
     * Hook OkHttp3's RealInterceptorChain.proceed() to intercept requests
     * before they reach the network and return template responses.
     */
    private fun hookOkHttp3(classLoader: ClassLoader) {
        try {
            // Hook okhttp3.internal.http.RealInterceptorChain or
            // okhttp3.internal.connection.RealInterceptorChain (varies by version)
            val chainClasses = listOf(
                "okhttp3.internal.http.RealInterceptorChain",
                "okhttp3.internal.connection.RealInterceptorChain",
                "com.squareup.okhttp.internal.http.HttpEngine"
            )

            for (className in chainClasses) {
                try {
                    val chainClass = XposedHelpers.findClass(className, classLoader)
                    hookOkHttpChainClass(chainClass, classLoader)
                    log("hookOkHttp3: Hooked $className")
                    return
                } catch (_: XposedHelpers.ClassNotFoundError) {
                    // Try next class name
                }
            }

            // Alternative: Hook OkHttpClient.newCall() to add our interceptor
            try {
                val clientClass = XposedHelpers.findClass("okhttp3.OkHttpClient", classLoader)
                hookOkHttpClientNewCall(clientClass, classLoader)
                log("hookOkHttp3: Hooked OkHttpClient.newCall()")
            } catch (_: XposedHelpers.ClassNotFoundError) {
                log("hookOkHttp3: OkHttp3 not found in classloader")
            }
        } catch (e: Exception) {
            log("hookOkHttp3: Failed - ${e.message}")
        }
    }

    /**
     * Hook the OkHttp interceptor chain's proceed method.
     */
    private fun hookOkHttpChainClass(chainClass: Class<*>, classLoader: ClassLoader) {
        XposedBridge.hookAllMethods(chainClass, "proceed", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val request = param.args[0] ?: return
                    val requestClass = request.javaClass

                    // Extract URL and method from the OkHttp Request object
                    val urlObj = XposedHelpers.callMethod(request, "url")
                    val url = urlObj.toString()
                    val method = XposedHelpers.callMethod(request, "method") as String

                    // Check if we have a matching replay template
                    val template = findMatchingTemplate(url, method) ?: return

                    log("hookOkHttp3: Replaying response for $method $url")

                    // Simulate network latency
                    if (template.latencyMs > 0) {
                        Thread.sleep(template.latencyMs.toLong())
                    }

                    // Build a fake OkHttp Response
                    val response = buildOkHttpResponse(request, template, classLoader)
                    if (response != null) {
                        param.result = response
                    }
                } catch (e: Exception) {
                    // Don't break the app if replay fails — let request proceed normally
                    log("hookOkHttp3.proceed: Error - ${e.message}")
                }
            }
        })
    }

    /**
     * Hook OkHttpClient.newCall() to wrap with our replay interceptor.
     */
    private fun hookOkHttpClientNewCall(clientClass: Class<*>, classLoader: ClassLoader) {
        XposedBridge.hookAllMethods(clientClass, "newCall", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val request = param.args[0] ?: return
                    val urlObj = XposedHelpers.callMethod(request, "url")
                    val url = urlObj.toString()
                    val method = XposedHelpers.callMethod(request, "method") as String

                    // Store URL info for later interception in execute()
                    // This is a lighter approach — we tag the request
                    val template = findMatchingTemplate(url, method)
                    if (template != null) {
                        // Store template reference for this request
                        pendingReplays["$method:$url"] = template
                    }
                } catch (e: Exception) {
                    log("hookOkHttp3.newCall: Error - ${e.message}")
                }
            }
        })
    }

    /** Pending replay templates for requests in flight */
    private val pendingReplays = ConcurrentHashMap<String, ReplayTemplate>()

    /**
     * Build an OkHttp3 Response object from a replay template.
     */
    private fun buildOkHttpResponse(
        request: Any,
        template: ReplayTemplate,
        classLoader: ClassLoader
    ): Any? {
        return try {
            val responseBuilderClass = XposedHelpers.findClass(
                "okhttp3.Response\$Builder", classLoader
            )
            val protocolClass = XposedHelpers.findClass("okhttp3.Protocol", classLoader)
            val responseBodyClass = XposedHelpers.findClass("okhttp3.ResponseBody", classLoader)
            val mediaTypeClass = XposedHelpers.findClass("okhttp3.MediaType", classLoader)

            // Substitute placeholders in response body
            val body = substitutePlaceholders(template.responseBody)
            val contentType = template.contentType ?: "application/json; charset=utf-8"

            // Create MediaType
            val mediaType = XposedHelpers.callStaticMethod(
                mediaTypeClass, "parse", contentType
            )

            // Create ResponseBody
            val responseBody = XposedHelpers.callStaticMethod(
                responseBodyClass, "create", mediaType, body
            )

            // Get HTTP/1.1 protocol
            val protocol = XposedHelpers.getStaticObjectField(protocolClass, "HTTP_1_1")

            // Build Response
            val builder = responseBuilderClass.getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(builder, "request", request)
            XposedHelpers.callMethod(builder, "protocol", protocol)
            XposedHelpers.callMethod(builder, "code", template.responseStatus)
            XposedHelpers.callMethod(builder, "message", "OK")
            XposedHelpers.callMethod(builder, "body", responseBody)

            // Add response headers
            val substitutedHeaders = template.responseHeaders.mapValues { (_, v) ->
                substitutePlaceholders(v)
            }
            for ((key, value) in substitutedHeaders) {
                XposedHelpers.callMethod(builder, "addHeader", key, value)
            }

            XposedHelpers.callMethod(builder, "build")
        } catch (e: Exception) {
            log("buildOkHttpResponse: Failed - ${e.message}")
            null
        }
    }

    // ========================================================================
    // HttpURLConnection Hooks
    // ========================================================================

    /**
     * Hook HttpURLConnection to intercept getInputStream/getResponseCode
     * and return template responses for matching URLs.
     */
    private fun hookHttpURLConnection(classLoader: ClassLoader) {
        try {
            // Hook URL.openConnection() to wrap the returned connection
            val urlClass = XposedHelpers.findClass("java.net.URL", classLoader)

            XposedBridge.hookAllMethods(urlClass, "openConnection", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val connection = param.result as? HttpURLConnection ?: return
                        val url = (param.thisObject as URL).toString()

                        // We'll intercept later when getInputStream is called
                        // Tag this connection for potential replay
                        connectionUrlMap[System.identityHashCode(connection)] = url
                    } catch (_: Exception) {}
                }
            })

            // Hook HttpURLConnection.getInputStream()
            val httpConnClass = XposedHelpers.findClass(
                "java.net.HttpURLConnection", classLoader
            )

            XposedBridge.hookAllMethods(httpConnClass, "getInputStream", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val connection = param.thisObject as HttpURLConnection
                        val connId = System.identityHashCode(connection)
                        val url = connectionUrlMap[connId] ?: connection.url?.toString() ?: return
                        val method = connection.requestMethod ?: "GET"

                        val template = findMatchingTemplate(url, method) ?: return

                        log("hookHttpURLConnection: Replaying for $method $url")

                        // Simulate latency
                        if (template.latencyMs > 0) {
                            Thread.sleep(template.latencyMs.toLong())
                        }

                        // Return a ByteArrayInputStream with the template response body
                        val body = substitutePlaceholders(template.responseBody)
                        val inputStream: InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                        param.result = inputStream

                        // Also set the response code
                        XposedHelpers.setIntField(connection, "responseCode", template.responseStatus)

                        // Clean up
                        connectionUrlMap.remove(connId)
                    } catch (e: Exception) {
                        log("hookHttpURLConnection.getInputStream: Error - ${e.message}")
                    }
                }
            })

            // Hook getResponseCode to return template status
            XposedBridge.hookAllMethods(httpConnClass, "getResponseCode", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val connection = param.thisObject as HttpURLConnection
                        val url = connection.url?.toString() ?: return
                        val method = connection.requestMethod ?: "GET"

                        val template = findMatchingTemplate(url, method) ?: return
                        param.result = template.responseStatus
                    } catch (_: Exception) {}
                }
            })

            log("hookHttpURLConnection: Hooks installed")
        } catch (e: Exception) {
            log("hookHttpURLConnection: Failed - ${e.message}")
        }
    }

    /** Map of connection identity hash → URL for tracking */
    private val connectionUrlMap = ConcurrentHashMap<Int, String>()

    // ========================================================================
    // Utilities
    // ========================================================================

    /**
     * Parse a JSON string of headers into a Map.
     * Expected format: {"key": "value", ...}
     */
    private fun parseHeadersJson(json: String?): Map<String, String> {
        if (json.isNullOrEmpty()) return emptyMap()
        return try {
            // Simple JSON parsing without external dependencies
            val result = mutableMapOf<String, String>()
            val content = json.trim().removePrefix("{").removeSuffix("}")
            if (content.isBlank()) return emptyMap()

            // Split by comma, then by colon for key:value
            val pairs = content.split(",")
            for (pair in pairs) {
                val colonIdx = pair.indexOf(":")
                if (colonIdx > 0) {
                    val key = pair.substring(0, colonIdx).trim().removeSurrounding("\"")
                    val value = pair.substring(colonIdx + 1).trim().removeSurrounding("\"")
                    result[key] = value
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Check if replay is active and has templates loaded.
     */
    fun isActive(): Boolean = replayEnabled && replayCache.isNotEmpty()

    /**
     * Get the number of loaded replay templates.
     */
    fun templateCount(): Int = replayCache.size

    /**
     * Disable replay mode (called when profile is deactivated).
     */
    fun disable() {
        replayEnabled = false
        replayCache.clear()
        placeholderValues.clear()
        connectionUrlMap.clear()
        pendingReplays.clear()
    }

    private fun log(msg: String) {
        XposedBridge.log("[$TAG] $msg")
    }
}
