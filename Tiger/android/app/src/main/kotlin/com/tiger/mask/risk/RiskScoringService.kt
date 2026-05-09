package com.tiger.mask.risk

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.root.TigerdClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Service that orchestrates risk scoring for target apps.
 *
 * Responsibilities:
 * 1. Trigger risk scoring when an app is added to Xposed scope
 * 2. Read/write risk scores from/to MMKV cache (7-day TTL)
 * 3. Detect fingerprinting endpoints via eBPF stats and apply runtime bonus
 * 4. Provide risk scores to Flutter UI via TigerMethodChannel
 *
 * ## Architecture
 *
 * ```
 * Flutter DiagnosticsPage
 *   → MethodChannel 'getRiskScores'
 *     → RiskScoringService.getAllRiskScores()
 *       → MmkvConfigStore.getCachedRiskScore() (fast path)
 *       → RustBridge.scoreApp() (cache miss path, not yet wired)
 *         → MmkvConfigStore.cacheRiskScore()
 *
 * Xposed scope addition
 *   → MethodChannel 'triggerRiskScoring'
 *     → RiskScoringService.triggerScoring(packageName)
 *       → compute score → cache in MMKV
 *
 * eBPF monitor
 *   → TigerdClient.getEbpfStats(uid)
 *     → RiskScoringService.applyRuntimeBonus(packageName, endpointCount)
 *       → update cached score with bonus
 * ```
 *
 * Requirements: 9.1, 9.5, 9.6, 9.8
 */
class RiskScoringService(
    private val context: Context,
    private val tigerdClient: TigerdClient
) {

    companion object {
        private const val TAG = "Tiger.RiskScoring"

        /**
         * Known fingerprinting endpoint patterns.
         * When eBPF detects traffic to these domains, a runtime bonus is applied.
         * Requirement 9.8: device-api.*, fingerprint.*, risk.*, antifraud.*
         */
        val FINGERPRINTING_ENDPOINT_PATTERNS = listOf(
            "device-api.",
            "fingerprint.",
            "risk.",
            "antifraud.",
            "deviceid.",
            "fraud-detection.",
            "device-fingerprint.",
            "fp-collect.",
            "tongdun.",    // 同盾
            "shumei.",     // 数美
            "ishumei.",
            "verify.snssdk."
        )

        /** Maximum runtime bonus from eBPF endpoint detection */
        private const val MAX_RUNTIME_BONUS = 30

        /** Points per detected fingerprinting endpoint */
        private const val POINTS_PER_ENDPOINT = 10
    }

    /**
     * Get all cached risk scores for scoped apps.
     *
     * Reads from MMKV cache. Returns a list of maps suitable for
     * Flutter MethodChannel serialization.
     *
     * Each entry contains:
     * - packageName: String
     * - appName: String (resolved from PackageManager)
     * - score: Int (0-100)
     * - lastScanned: String? (ISO 8601 timestamp)
     *
     * Requirements: 9.5, 9.6
     */
    suspend fun getAllRiskScores(): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val scopedApps = getScopedApps()
        val results = mutableListOf<Map<String, Any?>>()

        for (packageName in scopedApps) {
            val versionCode = getAppVersionCode(pm, packageName) ?: continue
            val cachedScore = MmkvConfigStore.getCachedRiskScore(packageName, versionCode)

            if (cachedScore != null) {
                val appName = getAppLabel(pm, packageName)
                val timestamp = MmkvConfigStore.getRiskScoreTimestamp(packageName)

                results.add(mapOf(
                    "packageName" to packageName,
                    "appName" to appName,
                    "score" to cachedScore,
                    "lastScanned" to timestamp?.let {
                        java.time.Instant.ofEpochMilli(it).toString()
                    }
                ))
            }
        }

        results.sortedByDescending { it["score"] as? Int ?: 0 }
    }

    /**
     * Trigger risk scoring for a specific app.
     *
     * Called when an app is added to Xposed scope. Computes the risk score
     * (currently using a heuristic based on permissions and known SDKs)
     * and caches it in MMKV.
     *
     * In the full implementation, this would invoke the Rust RiskScoringEngine
     * via JNI. For now, it uses a Kotlin-side heuristic that mirrors the
     * Rust BuiltinHeuristicScorer logic.
     *
     * Requirements: 9.1, 9.6
     */
    suspend fun triggerScoring(packageName: String): Int = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val versionCode = getAppVersionCode(pm, packageName) ?: return@withContext 0

        // Check cache first
        val cached = MmkvConfigStore.getCachedRiskScore(packageName, versionCode)
        if (cached != null) return@withContext cached

        // Compute score using heuristic
        val score = computeHeuristicScore(pm, packageName)

        // Cache the result
        MmkvConfigStore.cacheRiskScore(packageName, score, versionCode)

        score
    }

    /**
     * Apply runtime bonus based on eBPF-detected fingerprinting endpoints.
     *
     * When the eBPF monitor detects a target app making network requests to
     * known fingerprinting endpoints, this increases the app's risk score.
     *
     * Formula: bonus = min(endpoint_count * 10, 30), total capped at 100
     *
     * Requirements: 9.8
     */
    suspend fun applyRuntimeBonus(packageName: String, detectedEndpoints: List<String>): Int =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val versionCode = getAppVersionCode(pm, packageName) ?: return@withContext 0

            // Get current cached score
            val currentScore = MmkvConfigStore.getCachedRiskScore(packageName, versionCode) ?: 0

            // Count fingerprinting endpoints
            val endpointCount = detectedEndpoints.count { endpoint ->
                FINGERPRINTING_ENDPOINT_PATTERNS.any { pattern ->
                    endpoint.contains(pattern, ignoreCase = true)
                }
            }

            if (endpointCount == 0) return@withContext currentScore

            // Apply bonus: min(N*10, 30), total capped at 100
            val bonus = (endpointCount * POINTS_PER_ENDPOINT).coerceAtMost(MAX_RUNTIME_BONUS)
            val newScore = (currentScore + bonus).coerceAtMost(100)

            // Update cache with new score
            if (newScore != currentScore) {
                MmkvConfigStore.cacheRiskScore(packageName, newScore, versionCode)
            }

            newScore
        }

    /**
     * Check eBPF stats for a target app and apply runtime bonus if
     * fingerprinting endpoints are detected.
     *
     * This is the integration point between eBPF monitoring and risk scoring.
     * Called periodically or on-demand from the Flutter UI.
     *
     * Requirements: 9.8
     */
    suspend fun checkAndApplyEbpfBonus(packageName: String): Int = withContext(Dispatchers.IO) {
        val uid = getAppUid(packageName) ?: return@withContext 0

        try {
            val stats = tigerdClient.getEbpfStats(uid)
            if (stats != null && stats.destinationsList.isNotEmpty()) {
                val endpoints = stats.destinationsList.map { it.address }
                applyRuntimeBonus(packageName, endpoints)
            } else {
                val pm = context.packageManager
                val versionCode = getAppVersionCode(pm, packageName) ?: 0L
                MmkvConfigStore.getCachedRiskScore(packageName, versionCode) ?: 0
            }
        } catch (_: Exception) {
            // eBPF stats unavailable — return current cached score
            val pm = context.packageManager
            val versionCode = getAppVersionCode(pm, packageName) ?: 0L
            MmkvConfigStore.getCachedRiskScore(packageName, versionCode) ?: 0
        }
    }

    // ========================================================================
    // Private Helpers
    // ========================================================================

    /**
     * Get the list of apps currently in Tiger's Xposed scope.
     * Reads from MMKV per-app configuration.
     */
    private fun getScopedApps(): List<String> {
        val perAppJson = MmkvConfigStore.getPerAppRulesJson()
        if (perAppJson.isNullOrEmpty()) return emptyList()

        return try {
            // Parse the per-app rules JSON to extract package names
            val json = org.json.JSONObject(perAppJson)
            json.keys().asSequence().toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Compute a heuristic risk score based on app metadata.
     *
     * This mirrors the Rust BuiltinHeuristicScorer logic:
     * - API Score (max 40): based on dangerous permissions that correlate with fingerprinting
     * - SDK Score (max 30): based on known fingerprinting SDK presence
     * - Permission Score (max 15): based on total permission count
     * - Native Score (max 15): based on native library indicators
     *
     * Total clamped to [0, 100].
     */
    private fun computeHeuristicScore(pm: PackageManager, packageName: String): Int {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(
                        PackageManager.GET_PERMISSIONS.toLong() or
                                PackageManager.GET_META_DATA.toLong()
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    packageName,
                    PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA
                )
            }

            val permissions = pkgInfo.requestedPermissions ?: emptyArray()

            // API Score (max 40): fingerprinting-related permissions
            val fingerprintingPermissions = setOf(
                "android.permission.READ_PHONE_STATE",
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION",
                "android.permission.ACCESS_WIFI_STATE",
                "android.permission.BLUETOOTH",
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.READ_CONTACTS",
                "android.permission.GET_ACCOUNTS",
                "android.permission.BODY_SENSORS",
                "android.permission.CAMERA"
            )
            val fpPermCount = permissions.count { it in fingerprintingPermissions }
            val apiScore = (fpPermCount * 4).coerceAtMost(40)

            // SDK Score (max 30): known fingerprinting SDKs detected via meta-data
            val appInfo = pkgInfo.applicationInfo
            val metaData = appInfo?.metaData
            val knownSdks = listOf(
                "com.appsflyer", "com.adjust", "com.google.firebase.analytics",
                "com.tongdun", "com.ishumei", "com.igexin", "cn.jpush",
                "com.umeng", "com.talkingdata", "com.sensorsdata"
            )
            val detectedSdkCount = if (metaData != null) {
                knownSdks.count { sdk ->
                    metaData.keySet()?.any { key ->
                        key.contains(sdk, ignoreCase = true)
                    } == true
                }
            } else {
                0
            }
            val sdkScore = (detectedSdkCount * 10).coerceAtMost(30)

            // Permission Score (max 15): total permission count
            val permissionScore = when {
                permissions.size >= 30 -> 15
                permissions.size >= 20 -> 12
                permissions.size >= 15 -> 9
                permissions.size >= 10 -> 6
                permissions.size >= 5 -> 3
                else -> 0
            }

            // Native Score (max 15): native library indicators
            val nativeLibDir = appInfo?.nativeLibraryDir
            val hasNativeLibs = nativeLibDir != null &&
                    java.io.File(nativeLibDir).listFiles()?.isNotEmpty() == true
            val nativeScore = if (hasNativeLibs) 8 else 0

            // Total clamped to [0, 100]
            (apiScore + sdkScore + permissionScore + nativeScore).coerceIn(0, 100)
        } catch (_: Exception) {
            0
        }
    }

    @Suppress("DEPRECATION")
    private fun getAppVersionCode(pm: PackageManager, packageName: String): Long? {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                pkgInfo.versionCode.toLong()
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun getAppLabel(pm: PackageManager, packageName: String): String {
        return try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName
        }
    }

    private fun getAppUid(packageName: String): Int? {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            appInfo.uid
        } catch (_: Exception) {
            null
        }
    }
}
