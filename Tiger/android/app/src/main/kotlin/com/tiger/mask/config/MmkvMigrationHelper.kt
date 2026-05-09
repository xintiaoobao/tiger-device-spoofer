package com.tiger.mask.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.tencent.mmkv.MMKV

/**
 * Handles one-time migration from SharedPreferences to MMKV storage.
 *
 * Migration strategy:
 * 1. Check if migration has already been completed (flag in mainStore)
 * 2. For each known SP file, read all entries and write them to the appropriate MMKV store
 * 3. Verify migration completeness by comparing entry counts
 * 4. Only mark migration complete after ALL SP files are successfully migrated and verified
 * 5. If any SP file fails verification, abort without marking complete — retry on next launch
 *
 * Supported value types: String, Int, Long, Float, Boolean, Set<String>
 *
 * Requirements: 6.2, 6.3, 6.6
 */
object MmkvMigrationHelper {

    private const val TAG = "Tiger.Migration"

    /** Key stored in mainStore to indicate migration has been completed successfully */
    private const val KEY_MIGRATION_COMPLETE = "migration_complete"

    /**
     * SharedPreferences file names that need to be migrated.
     * These are the legacy SP files used by Tiger 1.x.
     */
    private val SP_NAMES = listOf("tiger_config", "tiger_profiles", "tiger_per_app")

    /**
     * Result of a migration attempt.
     */
    sealed class MigrationResult {
        /** Migration completed successfully with [totalEntries] migrated */
        data class Success(val totalEntries: Int) : MigrationResult()

        /** Migration was already completed on a previous launch */
        data object AlreadyComplete : MigrationResult()

        /** Migration failed for [spName] — will retry on next launch */
        data class Incomplete(val spName: String, val expected: Int, val actual: Int) : MigrationResult()

        /** MMKV is not initialized — falling back to SharedPreferences */
        data object MmkvUnavailable : MigrationResult()
    }

    /**
     * Check whether migration has already been completed.
     *
     * @param mainStore The main MMKV store instance
     * @return true if migration was previously completed successfully
     */
    fun isMigrationComplete(mainStore: MMKV): Boolean {
        return mainStore.decodeBool(KEY_MIGRATION_COMPLETE, false)
    }

    /**
     * Perform the full SharedPreferences to MMKV migration.
     *
     * This method is idempotent — calling it multiple times is safe. If migration
     * was already completed, it returns immediately. If a previous attempt was
     * partial (interrupted or failed verification), it retries the full migration.
     *
     * @param context Application context for accessing SharedPreferences
     * @param mainStore The main MMKV store (receives tiger_config and tiger_per_app entries)
     * @param profileStore The profile MMKV store (receives tiger_profiles entries)
     * @return [MigrationResult] indicating the outcome
     */
    fun migrateFromSharedPreferences(
        context: Context,
        mainStore: MMKV,
        profileStore: MMKV
    ): MigrationResult {
        // Guard: check if MMKV stores are usable
        if (!MmkvConfigStore.isInitialized()) {
            Log.e(TAG, "MMKV not initialized, cannot migrate. Falling back to SharedPreferences.")
            return MigrationResult.MmkvUnavailable
        }

        // Guard: skip if already migrated
        if (isMigrationComplete(mainStore)) {
            Log.d(TAG, "Migration already complete, skipping")
            return MigrationResult.AlreadyComplete
        }

        Log.i(TAG, "Starting SharedPreferences to MMKV migration...")
        var totalMigrated = 0

        for (spName in SP_NAMES) {
            val sp = context.getSharedPreferences(spName, Context.MODE_PRIVATE)
            val allEntries = sp.all

            if (allEntries.isEmpty()) {
                Log.d(TAG, "SP '$spName' is empty, skipping")
                continue
            }

            val targetStore = resolveTargetStore(spName, mainStore, profileStore)

            // Migrate all entries from this SP file
            val migratedCount = migrateEntries(targetStore, allEntries, spName)
            Log.d(TAG, "Migrated $migratedCount entries from '$spName'")

            // Verify migration completeness (entry count comparison)
            if (!verifyMigration(targetStore, allEntries, spName)) {
                val actualCount = targetStore.allKeys()?.size ?: 0
                Log.e(
                    TAG,
                    "Migration verification FAILED for '$spName': " +
                            "expected>=${allEntries.size} actual=$actualCount. " +
                            "Will retry on next launch."
                )
                return MigrationResult.Incomplete(
                    spName = spName,
                    expected = allEntries.size,
                    actual = actualCount
                )
            }

            totalMigrated += migratedCount
        }

        // All SP files migrated and verified — mark complete
        mainStore.encode(KEY_MIGRATION_COMPLETE, true)
        Log.i(TAG, "Migration complete: $totalMigrated total entries migrated from ${SP_NAMES.size} SP files")

        return MigrationResult.Success(totalMigrated)
    }

    /**
     * Determine which MMKV store should receive entries from a given SP file.
     *
     * Routing logic:
     * - "tiger_profiles" → profileStore (profile-specific data)
     * - Everything else → mainStore (general config, per-app settings)
     */
    private fun resolveTargetStore(spName: String, mainStore: MMKV, profileStore: MMKV): MMKV {
        return when (spName) {
            "tiger_profiles" -> profileStore
            else -> mainStore
        }
    }

    /**
     * Migrate all entries from a SharedPreferences map to the target MMKV store.
     *
     * Handles all SP value types:
     * - String → MMKV.encode(key, String)
     * - Int → MMKV.encode(key, Int)
     * - Long → MMKV.encode(key, Long)
     * - Float → MMKV.encode(key, Float)
     * - Boolean → MMKV.encode(key, Boolean)
     * - Set<String> → MMKV.encode(key, Set<String>)
     *
     * @return Number of entries successfully migrated
     */
    private fun migrateEntries(
        targetStore: MMKV,
        entries: Map<String, *>,
        spName: String
    ): Int {
        var count = 0

        for ((key, value) in entries) {
            try {
                when (value) {
                    is String -> targetStore.encode(key, value)
                    is Int -> targetStore.encode(key, value)
                    is Long -> targetStore.encode(key, value)
                    is Float -> targetStore.encode(key, value)
                    is Boolean -> targetStore.encode(key, value)
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val stringSet = value.filterIsInstance<String>().toSet()
                        targetStore.encode(key, stringSet)
                    }
                    else -> {
                        Log.w(TAG, "Unknown type for key '$key' in '$spName': ${value?.javaClass?.name}")
                        continue
                    }
                }
                count++
            } catch (e: Exception) {
                Log.e(TAG, "Failed to migrate key '$key' from '$spName': ${e.message}")
                // Continue migrating other entries — partial progress is preserved
            }
        }

        return count
    }

    /**
     * Verify that migration was complete by checking that the target store
     * contains at least as many keys as the source SharedPreferences.
     *
     * Note: The target store may contain MORE keys than the source SP if:
     * - Multiple SP files route to the same store (e.g., tiger_config + tiger_per_app → mainStore)
     * - The store already had entries from a previous partial migration
     *
     * We verify that ALL source keys exist in the target store.
     *
     * @return true if all source entries are present in the target store
     */
    private fun verifyMigration(
        targetStore: MMKV,
        sourceEntries: Map<String, *>,
        spName: String
    ): Boolean {
        val targetKeys = targetStore.allKeys()?.toSet() ?: emptySet()

        for (key in sourceEntries.keys) {
            if (key !in targetKeys) {
                Log.e(TAG, "Verification failed: key '$key' from '$spName' not found in target store")
                return false
            }
        }

        return true
    }

    /**
     * Check if MMKV initialization is available and functional.
     * Used to determine whether to fall back to SharedPreferences.
     *
     * @param context Application context
     * @return true if MMKV can be initialized successfully
     */
    fun isMmkvAvailable(context: Context): Boolean {
        return try {
            val rootDir = MMKV.initialize(context)
            rootDir != null && rootDir.isNotEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "MMKV initialization check failed: ${e.message}")
            false
        }
    }

    /**
     * Provides a SharedPreferences-compatible fallback when MMKV is unavailable.
     *
     * This returns the legacy SharedPreferences instance so that the app can
     * continue functioning (with degraded performance) when MMKV initialization fails.
     *
     * @param context Application context
     * @param name The SharedPreferences file name to use as fallback
     * @return SharedPreferences instance for the given name
     */
    fun getFallbackSharedPreferences(context: Context, name: String): SharedPreferences {
        Log.w(TAG, "Using SharedPreferences fallback for '$name' — MMKV unavailable")
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }
}
