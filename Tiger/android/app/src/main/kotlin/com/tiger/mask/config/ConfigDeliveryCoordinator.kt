package com.tiger.mask.config

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.tencent.mmkv.MMKV
import com.tiger.mask.data.db.ProfileDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Orchestrates the full config delivery flow from profile activation
 * to Xposed module cache refresh.
 *
 * Flow:
 * 1. Profile activation (ProfileRepository.activate)
 * 2. ConfigDeliveryCoordinator.onProfileActivated() called
 * 3. Increment config version counter
 * 4. Notify ContentObserver via ContentResolver.notifyChange()
 * 5. Xposed modules receive ContentObserver.onChange()
 * 6. Xposed modules call ConfigBridge.fetchConfig() with version check
 * 7. ConfigProvider returns encrypted config with version header
 * 8. Xposed module compares version — if same, skip decryption; if different, decrypt + update cache
 *
 * Performance target: < 2 seconds end-to-end latency from activation to all hooks updated.
 *
 * The version counter is monotonically increasing (AtomicLong) and persisted
 * in MMKV (MULTI_PROCESS_MODE) for survival across process restarts. The Xposed module
 * caches the last-seen version and skips expensive decryption when version matches.
 */
class ConfigDeliveryCoordinator private constructor(
    private val context: Context,
    private val profileDao: ProfileDao
) {

    companion object {
        private const val TAG = "Tiger.ConfigDelivery"

        /** MMKV store ID for config delivery state (replaces SharedPreferences per Req 6.1) */
        private const val MMKV_STORE_ID = "tiger_config_delivery"

        /** Key for the monotonically increasing config version */
        private const val KEY_CONFIG_VERSION = "config_version"

        /** Key for the active profile ID (for quick lookup without DB query) */
        private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"

        /** Key for the last activation timestamp (for latency measurement) */
        private const val KEY_LAST_ACTIVATION_TIME = "last_activation_time"

        /** ContentProvider authority */
        private const val AUTHORITY = "com.tiger.mask.config"
        private val PROFILE_URI = Uri.parse("content://$AUTHORITY/profile")
        private val PER_APP_URI = Uri.parse("content://$AUTHORITY/per_app")
        private val VERSION_URI = Uri.parse("content://$AUTHORITY/version")

        @Volatile
        private var instance: ConfigDeliveryCoordinator? = null

        /**
         * Get or create the singleton instance.
         * Must be called with application context.
         */
        fun getInstance(context: Context, profileDao: ProfileDao): ConfigDeliveryCoordinator {
            return instance ?: synchronized(this) {
                instance ?: ConfigDeliveryCoordinator(
                    context.applicationContext,
                    profileDao
                ).also { instance = it }
            }
        }
    }

    /** Monotonically increasing config version counter */
    private val configVersion = AtomicLong(loadPersistedVersion())

    /**
     * MMKV store for config delivery state (version counter, active profile ID).
     *
     * Uses MULTI_PROCESS_MODE because this coordinator runs in the :boot process
     * and the version counter must be readable from both the main app process
     * and Xposed hook processes for cache invalidation checks.
     *
     * Replaces SharedPreferences per Requirement 6.1: "MMKV_Store SHALL replace
     * SharedPreferences as the primary configuration storage mechanism for all
     * cross-process configuration data."
     */
    private val mmkvStore: MMKV by lazy {
        MMKV.mmkvWithID(MMKV_STORE_ID, MMKV.MULTI_PROCESS_MODE)
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Called after a profile is successfully activated in the database.
     * Triggers the full config delivery pipeline.
     *
     * This method:
     * 1. Increments the config version
     * 2. Persists the new version and active profile ID
     * 3. Notifies all ContentObservers (Xposed modules in target processes)
     * 4. Logs timing for latency verification
     *
     * @param profileId the ID of the newly activated profile
     * @return the new config version number
     */
    suspend fun onProfileActivated(profileId: String): Long = withContext(Dispatchers.IO) {
        val startTime = SystemClock.elapsedRealtime()

        // 1. Increment version (atomic, thread-safe)
        val newVersion = configVersion.incrementAndGet()

        // 2. Persist state via MMKV for cross-process access and restart survival (Req 6.1)
        mmkvStore.putLong(KEY_CONFIG_VERSION, newVersion)
        mmkvStore.putString(KEY_ACTIVE_PROFILE_ID, profileId)
        mmkvStore.putLong(KEY_LAST_ACTIVATION_TIME, startTime)

        // 3. Notify all registered ContentObservers
        //    This triggers onChange() in ConfigBridge instances running in target app processes
        notifyObservers()

        val elapsed = SystemClock.elapsedRealtime() - startTime
        Log.d(TAG, "Profile activated: id=$profileId, version=$newVersion, notify_time=${elapsed}ms")

        // Latency check: notification dispatch should be < 100ms
        // The remaining time budget (up to 2s) is for Xposed modules to re-fetch
        if (elapsed > 100) {
            Log.w(TAG, "Notification dispatch took ${elapsed}ms (target: <100ms)")
        }

        newVersion
    }

    /**
     * Called when a profile's configuration is updated (edited) while it's active.
     * Same flow as activation but without changing which profile is active.
     *
     * @param profileId the ID of the updated profile
     * @return the new config version number, or -1 if the profile is not active
     */
    suspend fun onActiveProfileUpdated(profileId: String): Long = withContext(Dispatchers.IO) {
        // Only trigger delivery if the updated profile is the active one
        val activeId = mmkvStore.getString(KEY_ACTIVE_PROFILE_ID, null)
        if (activeId != profileId) {
            Log.d(TAG, "Updated profile $profileId is not active ($activeId), skipping delivery")
            return@withContext -1L
        }

        onProfileActivated(profileId)
    }

    /**
     * Called when a profile is deleted. If it was the active profile,
     * notify observers to clear their caches.
     *
     * @param profileId the ID of the deleted profile
     */
    suspend fun onProfileDeleted(profileId: String) = withContext(Dispatchers.IO) {
        val activeId = mmkvStore.getString(KEY_ACTIVE_PROFILE_ID, null)
        if (activeId == profileId) {
            // Active profile was deleted — increment version to signal "no config"
            val newVersion = configVersion.incrementAndGet()
            mmkvStore.putLong(KEY_CONFIG_VERSION, newVersion)
            mmkvStore.removeValueForKey(KEY_ACTIVE_PROFILE_ID)

            notifyObservers()
            Log.d(TAG, "Active profile deleted, observers notified (version=$newVersion)")
        }
    }

    /**
     * Get the current config version.
     * Used by ModuleConfigProvider to include in response bundles.
     */
    fun getCurrentVersion(): Long = configVersion.get()

    /**
     * Get the currently active profile ID from cached state.
     * Faster than querying the database.
     */
    fun getActiveProfileId(): String? = mmkvStore.getString(KEY_ACTIVE_PROFILE_ID, null)

    /**
     * Force a full cache invalidation across all Xposed module instances.
     * Use sparingly — this causes all modules to re-fetch and re-decrypt.
     */
    suspend fun forceInvalidateAll() = withContext(Dispatchers.IO) {
        val newVersion = configVersion.incrementAndGet()
        mmkvStore.putLong(KEY_CONFIG_VERSION, newVersion)

        notifyObservers()
        Log.d(TAG, "Forced full invalidation (version=$newVersion)")
    }

    // ========================================================================
    // Internal
    // ========================================================================

    /**
     * Notify all ContentObservers registered for our config URIs.
     * This is the mechanism that triggers Xposed modules to refresh their caches.
     *
     * We notify multiple URIs to cover different observer registrations:
     * - profile: main config change signal
     * - per_app: per-app rule changes
     * - version: lightweight version-only check
     */
    private fun notifyObservers() {
        val resolver: ContentResolver = context.contentResolver

        // Primary notification — triggers ConfigBridge.invalidateCache()
        resolver.notifyChange(PROFILE_URI, null)

        // Per-app rules notification
        resolver.notifyChange(PER_APP_URI, null)

        // Version URI — lightweight signal for version-only checks
        resolver.notifyChange(VERSION_URI, null)
    }

    /**
     * Load the persisted config version from MMKV.
     * Returns 0 if no version has been persisted yet (fresh install).
     *
     * Uses MMKV MULTI_PROCESS_MODE for cross-process consistency (Req 6.1, 6.4).
     */
    private fun loadPersistedVersion(): Long {
        return try {
            val store = MMKV.mmkvWithID(MMKV_STORE_ID, MMKV.MULTI_PROCESS_MODE)
            store.getLong(KEY_CONFIG_VERSION, 0L)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load persisted version from MMKV, defaulting to 0", e)
            0L
        }
    }
}
