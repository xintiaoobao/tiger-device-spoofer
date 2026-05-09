package com.tiger.mask.config

import android.content.Context
import android.util.Log
import com.tencent.mmkv.MMKV

/**
 * High-performance MMKV-based configuration store for Tiger 2.0.
 *
 * Replaces SharedPreferences for all cross-process configuration data accessed by
 * the Xposed module, OAID service, and tigerd. All stores are initialized in
 * MULTI_PROCESS_MODE to support concurrent access from:
 * - Main app process (com.tiger.mask)
 * - Boot process (:boot) — OAID service, ConfigProvider
 * - Xposed hook processes (target app processes)
 *
 * Performance characteristics:
 * - Single key read: < 1ms (mmap-based, no file I/O on read)
 * - Cross-process consistency via MMKV's built-in file lock + CRC32 verification
 * - Automatic recovery from file corruption via CRC32 checksum mechanism
 *
 * Requirements: 6.1, 6.4, 6.5, 6.7
 */
object MmkvConfigStore {

    private const val TAG = "Tiger.MmkvStore"

    /** Store IDs */
    private const val STORE_ID_MAIN = "tiger_main"
    private const val STORE_ID_PROFILE = "tiger_profile"
    private const val STORE_ID_CACHE = "tiger_cache"

    /** Profile store keys */
    private const val KEY_ACTIVE_SEED = "active_seed"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val KEY_PROFILE_VERSION = "profile_version"

    /** Risk score cache key prefixes */
    private const val PREFIX_RISK_SCORE = "risk_"
    private const val PREFIX_RISK_VERSION = "risk_ver_"
    private const val PREFIX_RISK_TIMESTAMP = "risk_ts_"

    /** Risk score cache TTL: 7 days in milliseconds */
    private const val RISK_SCORE_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /** Main app config store */
    private lateinit var mainStore: MMKV

    /** Active profile data store (multi-process shared) */
    private lateinit var profileStore: MMKV

    /** Risk scores and temporary data cache */
    private lateinit var cacheStore: MMKV

    /** Track initialization state */
    @Volatile
    private var initialized = false

    /** Tracks whether MMKV initialization failed and we're using SP fallback */
    @Volatile
    private var usingFallback = false

    /**
     * Initialize MMKV and all store instances.
     * Must be called once during application startup (Application.onCreate or equivalent).
     *
     * All stores use MULTI_PROCESS_MODE to ensure safe concurrent access from
     * the main app process, :boot process, and Xposed hook processes.
     *
     * After successful initialization, triggers SharedPreferences migration if not
     * already completed. If MMKV initialization fails, falls back to SharedPreferences
     * and logs a critical error (Requirement 6.6).
     *
     * @param context Application context (used for MMKV root directory initialization)
     */
    fun initialize(context: Context) {
        if (initialized) {
            Log.d(TAG, "Already initialized, skipping")
            return
        }

        try {
            val rootDir = MMKV.initialize(context)
            Log.d(TAG, "MMKV initialized, root: $rootDir")

            mainStore = MMKV.mmkvWithID(STORE_ID_MAIN, MMKV.MULTI_PROCESS_MODE)
            profileStore = MMKV.mmkvWithID(STORE_ID_PROFILE, MMKV.MULTI_PROCESS_MODE)
            cacheStore = MMKV.mmkvWithID(STORE_ID_CACHE, MMKV.MULTI_PROCESS_MODE)

            initialized = true
            usingFallback = false
            Log.i(TAG, "All MMKV stores initialized in MULTI_PROCESS_MODE")

            // Trigger migration from SharedPreferences if not already done (Req 6.2)
            performMigrationIfNeeded(context)
        } catch (e: Exception) {
            Log.e(TAG, "CRITICAL: MMKV initialization failed, falling back to SharedPreferences", e)
            usingFallback = true
            // App can still function using MmkvMigrationHelper.getFallbackSharedPreferences()
            // Callers should check isUsingFallback() to route reads/writes appropriately
        }
    }

    /**
     * Perform SharedPreferences to MMKV migration if not already completed.
     * Called automatically during initialize(). Safe to call multiple times.
     *
     * Migration is verified by entry count comparison (Req 6.3).
     * If verification fails, migration is NOT marked complete and will retry on next launch.
     */
    private fun performMigrationIfNeeded(context: Context) {
        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            context = context,
            mainStore = mainStore,
            profileStore = profileStore
        )

        when (result) {
            is MmkvMigrationHelper.MigrationResult.Success -> {
                Log.i(TAG, "SP→MMKV migration succeeded: ${result.totalEntries} entries")
            }
            is MmkvMigrationHelper.MigrationResult.AlreadyComplete -> {
                Log.d(TAG, "SP→MMKV migration already completed previously")
            }
            is MmkvMigrationHelper.MigrationResult.Incomplete -> {
                Log.w(
                    TAG,
                    "SP→MMKV migration incomplete for '${result.spName}' " +
                            "(expected=${result.expected}, actual=${result.actual}). " +
                            "Will retry on next launch."
                )
            }
            is MmkvMigrationHelper.MigrationResult.MmkvUnavailable -> {
                Log.e(TAG, "SP→MMKV migration skipped: MMKV unavailable")
            }
        }
    }

    /**
     * Check whether MMKV initialization failed and the system is using
     * SharedPreferences as a fallback.
     *
     * When true, callers should use [MmkvMigrationHelper.getFallbackSharedPreferences]
     * instead of MMKV store operations.
     */
    fun isUsingFallback(): Boolean = usingFallback

    /**
     * Check whether the store has been initialized.
     * Useful for fallback logic when MMKV initialization may have failed.
     */
    fun isInitialized(): Boolean = initialized

    // ========================================================================
    // Profile Operations (< 1ms read latency)
    // ========================================================================

    /**
     * Get the active profile's cryptographic seed bytes.
     * Used by OAID service and OneKey engine for deterministic identifier derivation.
     *
     * @return The active profile seed, or empty ByteArray if no profile is active
     */
    fun getActiveProfileSeed(): ByteArray {
        return profileStore.getBytes(KEY_ACTIVE_SEED, byteArrayOf()) ?: byteArrayOf()
    }

    /**
     * Get the active profile's full JSON representation.
     * Contains all device identity fields for the current spoofing configuration.
     *
     * @return The active profile JSON string, or null if no profile is active
     */
    fun getActiveProfileJson(): String? {
        return profileStore.getString(KEY_ACTIVE_PROFILE, null)
    }

    /**
     * Set the active profile with its JSON representation and cryptographic seed.
     * Atomically updates both values and increments the profile version to signal
     * all Xposed hook instances to refresh their cached configuration.
     *
     * @param profileJson The full profile JSON string
     * @param seed The cryptographic seed bytes for deterministic ID derivation
     */
    fun setActiveProfile(profileJson: String, seed: ByteArray) {
        profileStore.putString(KEY_ACTIVE_PROFILE, profileJson)
        profileStore.putBytes(KEY_ACTIVE_SEED, seed)
        incrementProfileVersion()
    }

    /**
     * Increment the profile version counter.
     * Called whenever the active profile changes, signaling Xposed hook instances
     * to invalidate their cached configuration and re-read from MMKV.
     *
     * The version is a monotonically increasing Long that survives process restarts
     * (persisted in MMKV's mmap file).
     */
    fun incrementProfileVersion() {
        val version = profileStore.getLong(KEY_PROFILE_VERSION, 0) + 1
        profileStore.putLong(KEY_PROFILE_VERSION, version)
    }

    /**
     * Get the current profile version counter.
     * Xposed hook instances compare this against their cached version to determine
     * if a config refresh is needed.
     *
     * @return The current profile version (0 if never incremented)
     */
    fun getProfileVersion(): Long {
        return profileStore.getLong(KEY_PROFILE_VERSION, 0)
    }

    // ========================================================================
    // Risk Score Cache Operations
    // ========================================================================

    /**
     * Cache a computed risk score for a target app.
     * Stores the score along with the app's version code and current timestamp
     * for TTL-based and version-based invalidation.
     *
     * @param packageName The target app's package name
     * @param score The computed risk score (0-100)
     * @param versionCode The target app's current version code (for invalidation on update)
     */
    fun cacheRiskScore(packageName: String, score: Int, versionCode: Long) {
        cacheStore.putInt("$PREFIX_RISK_SCORE$packageName", score)
        cacheStore.putLong("$PREFIX_RISK_VERSION$packageName", versionCode)
        cacheStore.putLong("$PREFIX_RISK_TIMESTAMP$packageName", System.currentTimeMillis())
    }

    /**
     * Retrieve a cached risk score for a target app.
     * Returns null (cache miss) if:
     * - No cached score exists for this package
     * - The app's version code has changed since caching (app was updated)
     * - The cached score is older than 7 days (TTL expired)
     * - The cached score value is invalid (negative)
     *
     * @param packageName The target app's package name
     * @param currentVersionCode The target app's current version code
     * @return The cached risk score (0-100), or null if cache miss/expired
     */
    fun getCachedRiskScore(packageName: String, currentVersionCode: Long): Int? {
        val cachedVersion = cacheStore.getLong("$PREFIX_RISK_VERSION$packageName", -1)
        val cachedTs = cacheStore.getLong("$PREFIX_RISK_TIMESTAMP$packageName", 0)

        // Version-code invalidation: score is stale if app was updated
        if (cachedVersion != currentVersionCode) {
            return null
        }

        // TTL invalidation: score is stale if older than 7 days
        if (System.currentTimeMillis() - cachedTs > RISK_SCORE_TTL_MS) {
            return null
        }

        // Return score only if valid (non-negative)
        val score = cacheStore.getInt("$PREFIX_RISK_SCORE$packageName", -1)
        return score.takeIf { it >= 0 }
    }

    /**
     * Get the timestamp when a risk score was last cached for a package.
     *
     * @param packageName The target app's package name
     * @return The timestamp in milliseconds since epoch, or null if no cached entry
     */
    fun getRiskScoreTimestamp(packageName: String): Long? {
        val ts = cacheStore.getLong("$PREFIX_RISK_TIMESTAMP$packageName", 0)
        return ts.takeIf { it > 0 }
    }

    /**
     * Get the per-app rules JSON string from the profile store.
     * Used by RiskScoringService to determine which apps are in scope.
     *
     * @return JSON string of per-app rules map, or null if not set
     */
    fun getPerAppRulesJson(): String? {
        return profileStore.getString("per_app_rules", null)
            ?: mainStore.getString("per_app_rules", null)
    }

    /**
     * Get all package names that have cached risk scores.
     * Scans the cache store for keys matching the risk score prefix.
     *
     * @return List of package names with cached risk scores
     */
    fun getAllScoredPackages(): List<String> {
        val allKeys = cacheStore.allKeys() ?: return emptyList()
        return allKeys
            .filter { it.startsWith(PREFIX_RISK_SCORE) }
            .map { it.removePrefix(PREFIX_RISK_SCORE) }
    }

    // ========================================================================
    // Main Store Access (for migration state and general config)
    // ========================================================================

    /**
     * Get the underlying main MMKV store instance.
     * Used by the migration logic and other components that need direct store access.
     */
    fun getMainStore(): MMKV {
        check(initialized) { "MmkvConfigStore not initialized. Call initialize() first." }
        return mainStore
    }

    /**
     * Get the underlying profile MMKV store instance.
     * Used by components that need direct store access for custom keys.
     */
    fun getProfileStore(): MMKV {
        check(initialized) { "MmkvConfigStore not initialized. Call initialize() first." }
        return profileStore
    }

    /**
     * Get the underlying cache MMKV store instance.
     * Used by components that need direct store access for custom keys.
     */
    fun getCacheStore(): MMKV {
        check(initialized) { "MmkvConfigStore not initialized. Call initialize() first." }
        return cacheStore
    }
}
