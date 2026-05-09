package com.tiger.mask.config

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.tencent.mmkv.MMKV
import com.tiger.mask.crash.CrashReporter
import com.tiger.mask.data.db.ProfileDao
import com.tiger.mask.data.db.ProfileDatabase
import com.tiger.mask.native.RustBridge
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest

/**
 * ContentProvider for cross-process configuration sharing between
 * Tiger App and Xposed Module instances running in target app processes.
 *
 * Authority: com.tiger.mask.config
 * Process: :boot
 *
 * Security model:
 * - Verifies caller's package signature matches Tiger APK (SHA-256 cert hash)
 * - Encrypts config payload before returning (nonce + HMAC)
 * - Notifies ContentObserver on profile change for cache invalidation
 *
 * Supported methods via [call]:
 * - "getConfig" (arg = targetPkg): Returns encrypted active profile config for the target package
 * - "invalidateCache": Notifies all observers that cached config is stale
 * - "getHookTracerState": Returns current HookTracer enabled/disabled state
 */
class ModuleConfigProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.tiger.mask.config"
        private const val TAG = "Tiger.ConfigProvider"

        /** URI paths */
        private const val PATH_PROFILE = "profile"
        private const val PATH_PER_APP = "per_app"
        private const val PATH_HOOKS = "hooks"
        private const val PATH_TRACER = "tracer"
        private const val PATH_VERSION = "version"
        private const val PATH_REPLAY_TEMPLATES = "replay_templates"
        private const val PATH_USER_CONFIG = "user_config"

        /** Method names for call() */
        const val METHOD_GET_CONFIG = "getConfig"
        const val METHOD_INVALIDATE_CACHE = "invalidateCache"
        const val METHOD_GET_HOOK_TRACER_STATE = "getHookTracerState"
        const val METHOD_GET_VERSION = "getVersion"
        const val METHOD_GET_CONFIG_IF_CHANGED = "getConfigIfChanged"
        const val METHOD_GET_USER_CONFIG = "getUserConfig"
        const val METHOD_GET_ALL_USER_IDS = "getAllUserIds"
        const val METHOD_REPORT_HOOK_EXCEPTION = "reportHookException"

        /** Bundle keys */
        const val KEY_ENCRYPTED_CONFIG = "encrypted_config"
        const val KEY_NONCE = "nonce"
        const val KEY_HMAC = "hmac"
        const val KEY_TRACER_ENABLED = "tracer_enabled"
        const val KEY_SUCCESS = "success"
        const val KEY_ERROR = "error"
        const val KEY_CONFIG_VERSION = "config_version"
        const val KEY_CLIENT_VERSION = "client_version"
        const val KEY_CONFIG_UNCHANGED = "config_unchanged"
        const val KEY_USER_ID = "user_id"
        const val KEY_USER_IDS = "user_ids"
        const val KEY_CALLING_USER_ID = "calling_user_id"

        /**
         * SHA-256 hash of the Tiger APK signing certificate.
         * Used to verify that only the Tiger app (or its Xposed module
         * running in target processes) can access configuration data.
         *
         * This must be updated when the signing key changes.
         */
        private const val TIGER_CERT_SHA256 =
            "placeholder_sha256_hash_of_tiger_signing_certificate"

        /** URI matcher codes */
        private const val MATCH_PROFILE = 1
        private const val MATCH_PER_APP = 2
        private const val MATCH_HOOKS = 3
        private const val MATCH_TRACER = 4
        private const val MATCH_VERSION = 5
        private const val MATCH_REPLAY_TEMPLATES = 6
        private const val MATCH_USER_CONFIG = 7
    }

    private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(AUTHORITY, PATH_PROFILE, MATCH_PROFILE)
        addURI(AUTHORITY, PATH_PER_APP, MATCH_PER_APP)
        addURI(AUTHORITY, PATH_HOOKS, MATCH_HOOKS)
        addURI(AUTHORITY, PATH_TRACER, MATCH_TRACER)
        addURI(AUTHORITY, PATH_VERSION, MATCH_VERSION)
        addURI(AUTHORITY, PATH_REPLAY_TEMPLATES, MATCH_REPLAY_TEMPLATES)
        addURI(AUTHORITY, PATH_USER_CONFIG, MATCH_USER_CONFIG)
        addURI(AUTHORITY, "$PATH_USER_CONFIG/#", MATCH_USER_CONFIG) // user_config/{userId}
    }

    private lateinit var profileDao: ProfileDao
    private lateinit var deliveryCoordinator: ConfigDeliveryCoordinator

    /** Whether HookTracer is currently enabled */
    @Volatile
    private var hookTracerEnabled: Boolean = false

    /**
     * Per-user active profile mapping: userId -> profileId
     * Allows each Android user (primary, work profile, guest) to have
     * an independently activated profile.
     *
     * Requirement 32.1: Independent per-user configuration storage
     */
    private val perUserActiveProfiles = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** UserManager reference for multi-user operations */
    private var userManager: UserManager? = null

    /**
     * MMKV store for per-user profile mappings and provider state.
     * Uses MULTI_PROCESS_MODE for cross-process consistency (Req 6.1, 6.4).
     *
     * Replaces SharedPreferences "tiger_per_user_profiles" to eliminate
     * ANR risks from SP file locking in the :boot process.
     */
    private lateinit var providerStore: MMKV

    override fun onCreate(): Boolean {
        val ctx = context ?: return false

        // Initialize MMKV store for this provider (runs in :boot process)
        MMKV.initialize(ctx)
        providerStore = MMKV.mmkvWithID("tiger_per_user_profiles", MMKV.MULTI_PROCESS_MODE)

        val database = ProfileDatabase.getInstance(ctx)
        profileDao = database.profileDao()
        deliveryCoordinator = ConfigDeliveryCoordinator.getInstance(ctx, profileDao)
        userManager = ctx.getSystemService(Context.USER_SERVICE) as? UserManager
        loadPerUserProfiles()
        return true
    }

    /**
     * Load per-user active profile mappings from MMKV.
     * Each user ID maps to a profile ID that is active for that user.
     *
     * Storage format in MMKV:
     * - Key: "user_profile_{userId}" → Value: profileId
     *
     * Requirement 32.1: Per-user independent configuration storage
     * Requirement 6.1: MMKV replaces SharedPreferences for cross-process config
     */
    private fun loadPerUserProfiles() {
        val allKeys = providerStore.allKeys() ?: return
        for (key in allKeys) {
            if (key.startsWith("user_profile_")) {
                val userId = key.removePrefix("user_profile_").toIntOrNull() ?: continue
                val profileId = providerStore.getString(key, null) ?: continue
                perUserActiveProfiles[userId] = profileId
            }
        }
        Log.d(TAG, "Loaded ${perUserActiveProfiles.size} per-user profile mappings from MMKV")
    }

    /**
     * Save a per-user active profile mapping to MMKV.
     *
     * @param userId the Android user ID
     * @param profileId the profile ID to activate for this user
     */
    private fun savePerUserProfile(userId: Int, profileId: String) {
        providerStore.putString("user_profile_$userId", profileId)
        perUserActiveProfiles[userId] = profileId
        Log.d(TAG, "Saved per-user profile: user=$userId, profile=$profileId")
    }

    /**
     * Get all known Android user IDs on this device.
     * Uses UserManager.getUsers() to enumerate all user profiles.
     *
     * @return list of user IDs (always includes 0 for primary user)
     */
    @Suppress("DEPRECATION")
    private fun getAllUserIds(): List<Int> {
        val userIds = mutableListOf(0) // Always include primary user

        try {
            val um = userManager ?: return userIds
            val users = um.users // UserManager.getUsers() — returns List<UserInfo>
            if (users != null) {
                for (userInfo in users) {
                    val userId = userInfo.id
                    if (userId !in userIds) {
                        userIds.add(userId)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate users: ${e.message}")
        }

        return userIds
    }

    /**
     * Resolve the calling user ID from the Binder calling UID.
     * Android assigns UIDs in the format: userId * PER_USER_RANGE + appId
     * where PER_USER_RANGE = 100000.
     *
     * This is equivalent to UserHandle.getUserId(uid) which is a @hide API.
     *
     * @return the user ID of the calling process
     */
    private fun getCallingUserId(): Int {
        val callingUid = Binder.getCallingUid()
        return callingUid / 100000
    }

    // ========================================================================
    // ContentProvider.call() — Main IPC entry point
    // ========================================================================

    /**
     * Handle method calls from Xposed module instances.
     *
     * @param method one of [METHOD_GET_CONFIG], [METHOD_INVALIDATE_CACHE], [METHOD_GET_HOOK_TRACER_STATE]
     * @param arg method-specific argument (e.g., target package name for getConfig)
     * @param extras additional parameters
     * @return Bundle with results, or null if caller verification fails
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // Security: verify caller signature matches Tiger APK
        if (!verifyCallerSignature()) {
            return Bundle().apply {
                putBoolean(KEY_SUCCESS, false)
                putString(KEY_ERROR, "Caller signature verification failed")
            }
        }

        return when (method) {
            METHOD_GET_CONFIG -> handleGetConfig(arg)
            METHOD_INVALIDATE_CACHE -> handleInvalidateCache()
            METHOD_GET_HOOK_TRACER_STATE -> handleGetHookTracerState()
            METHOD_GET_VERSION -> handleGetVersion()
            METHOD_GET_CONFIG_IF_CHANGED -> handleGetConfigIfChanged(arg, extras)
            METHOD_GET_USER_CONFIG -> handleGetUserConfig(arg, extras)
            METHOD_GET_ALL_USER_IDS -> handleGetAllUserIds()
            METHOD_REPORT_HOOK_EXCEPTION -> handleReportHookException(extras)
            else -> Bundle().apply {
                putBoolean(KEY_SUCCESS, false)
                putString(KEY_ERROR, "Unknown method: $method")
            }
        }
    }

    // ========================================================================
    // Method Handlers
    // ========================================================================

    /**
     * Get the active profile configuration for a target package.
     * Returns encrypted config payload with nonce, HMAC, and config version for transport security.
     *
     * Multi-user aware: If the calling process belongs to a non-primary user (work profile,
     * guest, etc.), this method checks for a per-user active profile first. If no per-user
     * profile is set, falls back to the global active profile.
     *
     * Requirement 32.1: Per-user independent configuration
     *
     * The config version allows Xposed modules to skip decryption when the config hasn't changed.
     *
     * @param targetPkg the package name requesting configuration
     * @return Bundle containing encrypted config, nonce, HMAC, and config version
     */
    private fun handleGetConfig(targetPkg: String?): Bundle {
        val startTime = SystemClock.elapsedRealtime()
        val result = Bundle()

        if (targetPkg.isNullOrBlank()) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Target package name is required")
            return result
        }

        // Determine the calling user ID for per-user config resolution
        val callingUserId = getCallingUserId()

        return runBlocking {
            try {
                // Try per-user profile first, then fall back to global active profile
                val activeProfile = resolveActiveProfileForUser(callingUserId)
                if (activeProfile == null) {
                    result.putBoolean(KEY_SUCCESS, false)
                    result.putString(KEY_ERROR, "No active profile for user $callingUserId")
                    return@runBlocking result
                }

                // The stored blob is already encrypted. We re-encrypt for IPC transport
                // using a transport-specific key to prevent replay attacks.
                val configPayload = activeProfile.encryptedBlob
                val transportEncrypted = RustBridge.encrypt(configPayload)

                // Split nonce from encrypted payload
                // RustBridge.encrypt returns: [12-byte nonce | ciphertext | 16-byte tag]
                val nonce = transportEncrypted.copyOfRange(0, 12)
                val ciphertext = transportEncrypted.copyOfRange(12, transportEncrypted.size)
                val hmac = RustBridge.hmac(transportEncrypted)

                result.putByteArray(KEY_ENCRYPTED_CONFIG, ciphertext)
                result.putByteArray(KEY_NONCE, nonce)
                result.putByteArray(KEY_HMAC, hmac)
                result.putLong(KEY_CONFIG_VERSION, deliveryCoordinator.getCurrentVersion())
                result.putInt(KEY_CALLING_USER_ID, callingUserId)
                result.putBoolean(KEY_SUCCESS, true)

                val elapsed = SystemClock.elapsedRealtime() - startTime
                Log.d(TAG, "getConfig for $targetPkg (user=$callingUserId) completed in ${elapsed}ms (version=${deliveryCoordinator.getCurrentVersion()})")

                result
            } catch (e: Exception) {
                result.putBoolean(KEY_SUCCESS, false)
                result.putString(KEY_ERROR, "Failed to load config: ${e.message}")
                result
            }
        }
    }

    /**
     * Resolve the active profile for a given user ID.
     *
     * Resolution order:
     * 1. Check per-user active profile mapping (perUserActiveProfiles)
     * 2. If no per-user mapping exists, fall back to the global active profile
     *
     * This allows work profiles and secondary users to have independent
     * configurations while sharing the global default if not explicitly configured.
     *
     * Requirement 32.1: Per-user independent configuration storage
     *
     * @param userId the Android user ID
     * @return the active ProfileEntity for this user, or null if none
     */
    private suspend fun resolveActiveProfileForUser(userId: Int): com.tiger.mask.data.db.ProfileEntity? {
        // Check per-user mapping first
        val perUserProfileId = perUserActiveProfiles[userId]
        if (perUserProfileId != null) {
            val perUserProfile = profileDao.getById(perUserProfileId)
            if (perUserProfile != null) {
                return perUserProfile
            }
            // Per-user profile was deleted — remove stale mapping
            perUserActiveProfiles.remove(userId)
            Log.w(TAG, "Per-user profile $perUserProfileId for user $userId not found, falling back to global")
        }

        // Fall back to global active profile
        return profileDao.getActive()
    }

    /**
     * Get config only if the version has changed since the client's last fetch.
     * This is the optimized path for Xposed modules that already have a cached config.
     *
     * If the client's version matches the current version, returns a lightweight
     * "unchanged" response, avoiding expensive encryption and IPC payload.
     *
     * @param targetPkg the package name requesting configuration
     * @param extras Bundle containing KEY_CLIENT_VERSION with the client's cached version
     * @return Bundle with either full config (if changed) or unchanged flag
     */
    private fun handleGetConfigIfChanged(targetPkg: String?, extras: Bundle?): Bundle {
        val startTime = SystemClock.elapsedRealtime()
        val result = Bundle()

        if (targetPkg.isNullOrBlank()) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Target package name is required")
            return result
        }

        val clientVersion = extras?.getLong(KEY_CLIENT_VERSION, -1L) ?: -1L
        val currentVersion = deliveryCoordinator.getCurrentVersion()

        // Fast path: version unchanged — skip encryption and return lightweight response
        if (clientVersion == currentVersion && clientVersion > 0) {
            result.putBoolean(KEY_SUCCESS, true)
            result.putBoolean(KEY_CONFIG_UNCHANGED, true)
            result.putLong(KEY_CONFIG_VERSION, currentVersion)

            val elapsed = SystemClock.elapsedRealtime() - startTime
            Log.d(TAG, "getConfigIfChanged for $targetPkg: UNCHANGED (version=$currentVersion, ${elapsed}ms)")
            return result
        }

        // Slow path: version changed — return full config
        result.putBoolean(KEY_CONFIG_UNCHANGED, false)
        val fullConfig = handleGetConfig(targetPkg)

        val elapsed = SystemClock.elapsedRealtime() - startTime
        Log.d(TAG, "getConfigIfChanged for $targetPkg: CHANGED (client=$clientVersion, server=$currentVersion, ${elapsed}ms)")

        return fullConfig
    }

    /**
     * Get the current config version without any config payload.
     * Lightweight call for Xposed modules to check if they need to refresh.
     */
    private fun handleGetVersion(): Bundle {
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putLong(KEY_CONFIG_VERSION, deliveryCoordinator.getCurrentVersion())
        }
    }

    /**
     * Invalidate cached configuration in all Xposed module instances.
     * Notifies ContentObserver so modules re-fetch config on next hook call.
     */
    private fun handleInvalidateCache(): Bundle {
        val ctx = context ?: return Bundle().apply {
            putBoolean(KEY_SUCCESS, false)
            putString(KEY_ERROR, "Context unavailable")
        }

        // Notify all registered ContentObservers that config has changed
        val profileUri = Uri.parse("content://$AUTHORITY/$PATH_PROFILE")
        ctx.contentResolver.notifyChange(profileUri, null)

        val perAppUri = Uri.parse("content://$AUTHORITY/$PATH_PER_APP")
        ctx.contentResolver.notifyChange(perAppUri, null)

        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
        }
    }

    /**
     * Get the current HookTracer enabled/disabled state.
     */
    private fun handleGetHookTracerState(): Bundle {
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, true)
            putBoolean(KEY_TRACER_ENABLED, hookTracerEnabled)
        }
    }

    // ========================================================================
    // Multi-User / Work Profile Handlers (Requirement 32.1)
    // ========================================================================

    /**
     * Get configuration for a specific user ID.
     *
     * This method allows the Xposed module to explicitly request config for a
     * particular Android user, rather than relying on automatic user detection
     * from the calling UID.
     *
     * Use case: When the Xposed module is loaded in a process that serves
     * multiple users (e.g., system_server), it needs to query config per-user.
     *
     * @param targetPkg the target package name
     * @param extras Bundle containing KEY_USER_ID with the requested user ID
     * @return Bundle with encrypted config for the specified user
     */
    private fun handleGetUserConfig(targetPkg: String?, extras: Bundle?): Bundle {
        val startTime = SystemClock.elapsedRealtime()
        val result = Bundle()

        if (targetPkg.isNullOrBlank()) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Target package name is required")
            return result
        }

        val requestedUserId = extras?.getInt(KEY_USER_ID, -1) ?: -1
        if (requestedUserId < 0) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Valid user_id is required in extras")
            return result
        }

        return runBlocking {
            try {
                val activeProfile = resolveActiveProfileForUser(requestedUserId)
                if (activeProfile == null) {
                    result.putBoolean(KEY_SUCCESS, false)
                    result.putString(KEY_ERROR, "No active profile for user $requestedUserId")
                    return@runBlocking result
                }

                val configPayload = activeProfile.encryptedBlob
                val transportEncrypted = RustBridge.encrypt(configPayload)

                val nonce = transportEncrypted.copyOfRange(0, 12)
                val ciphertext = transportEncrypted.copyOfRange(12, transportEncrypted.size)
                val hmac = RustBridge.hmac(transportEncrypted)

                result.putByteArray(KEY_ENCRYPTED_CONFIG, ciphertext)
                result.putByteArray(KEY_NONCE, nonce)
                result.putByteArray(KEY_HMAC, hmac)
                result.putLong(KEY_CONFIG_VERSION, deliveryCoordinator.getCurrentVersion())
                result.putInt(KEY_USER_ID, requestedUserId)
                result.putBoolean(KEY_SUCCESS, true)

                val elapsed = SystemClock.elapsedRealtime() - startTime
                Log.d(TAG, "getUserConfig for $targetPkg (user=$requestedUserId) completed in ${elapsed}ms")

                result
            } catch (e: Exception) {
                result.putBoolean(KEY_SUCCESS, false)
                result.putString(KEY_ERROR, "Failed to load user config: ${e.message}")
                result
            }
        }
    }

    /**
     * Get all known Android user IDs on this device.
     *
     * Returns the list of user IDs discovered via UserManager, along with
     * their per-user profile activation status.
     *
     * This is used by the Tiger UI to display multi-user configuration options
     * and by the Xposed module to know which users need independent config.
     *
     * @return Bundle containing user IDs array and per-user profile mappings
     */
    private fun handleGetAllUserIds(): Bundle {
        val result = Bundle()

        try {
            val userIds = getAllUserIds()
            result.putIntArray(KEY_USER_IDS, userIds.toIntArray())

            // Include per-user profile mappings
            for (userId in userIds) {
                val profileId = perUserActiveProfiles[userId]
                if (profileId != null) {
                    result.putString("user_profile_$userId", profileId)
                }
            }

            result.putBoolean(KEY_SUCCESS, true)
            Log.d(TAG, "getAllUserIds: ${userIds.size} users found: $userIds")
        } catch (e: Exception) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Failed to enumerate users: ${e.message}")
        }

        return result
    }

    /**
     * Activate a profile for a specific user ID.
     * Called internally when the UI sets a per-user profile.
     *
     * @param userId the Android user ID
     * @param profileId the profile ID to activate for this user
     */
    fun activateProfileForUser(userId: Int, profileId: String) {
        savePerUserProfile(userId, profileId)

        // Notify observers so Xposed modules in that user's processes refresh
        val ctx = context ?: return
        val profileUri = Uri.parse("content://$AUTHORITY/$PATH_PROFILE")
        ctx.contentResolver.notifyChange(profileUri, null)

        val userConfigUri = Uri.parse("content://$AUTHORITY/$PATH_USER_CONFIG/$userId")
        ctx.contentResolver.notifyChange(userConfigUri, null)

        Log.d(TAG, "Profile $profileId activated for user $userId, observers notified")
    }

    /**
     * Deactivate the per-user profile for a specific user ID.
     * The user will fall back to the global active profile.
     *
     * @param userId the Android user ID
     */
    fun deactivateProfileForUser(userId: Int) {
        perUserActiveProfiles.remove(userId)

        providerStore.removeValueForKey("user_profile_$userId")

        // Notify observers
        val ctx = context ?: return
        val profileUri = Uri.parse("content://$AUTHORITY/$PATH_PROFILE")
        ctx.contentResolver.notifyChange(profileUri, null)

        Log.d(TAG, "Per-user profile deactivated for user $userId, falling back to global")
    }

    /**
     * Get the active profile ID for a specific user.
     * Returns null if no per-user profile is set (uses global).
     *
     * @param userId the Android user ID
     * @return the profile ID active for this user, or null
     */
    fun getActiveProfileIdForUser(userId: Int): String? {
        return perUserActiveProfiles[userId]
    }

    /**
     * Update the HookTracer state. Called internally when user toggles tracer in UI.
     */
    fun setHookTracerEnabled(enabled: Boolean) {
        hookTracerEnabled = enabled
        // Notify observers so Xposed modules pick up the change
        val ctx = context ?: return
        val tracerUri = Uri.parse("content://$AUTHORITY/$PATH_TRACER")
        ctx.contentResolver.notifyChange(tracerUri, null)
    }

    // ========================================================================
    // Security: Caller Signature Verification
    // ========================================================================

    /**
     * Verify that the calling process's package is signed with the Tiger APK certificate.
     * This prevents unauthorized apps from reading profile configuration.
     *
     * @return true if the caller's signing certificate SHA-256 matches [TIGER_CERT_SHA256]
     */
    private fun verifyCallerSignature(): Boolean {
        val ctx = context ?: return false
        val callingUid = Binder.getCallingUid()

        // Allow calls from the same UID (same app / same process)
        if (callingUid == android.os.Process.myUid()) {
            return true
        }

        return try {
            val pm = ctx.packageManager
            val packages = pm.getPackagesForUid(callingUid) ?: return false

            for (packageName in packages) {
                val certHash = getPackageCertSha256(ctx, packageName)
                if (certHash != null && certHash.equals(TIGER_CERT_SHA256, ignoreCase = true)) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Get the SHA-256 hash of a package's signing certificate.
     *
     * @param context application context
     * @param packageName the package to check
     * @return hex-encoded SHA-256 hash of the first signing certificate, or null
     */
    @Suppress("DEPRECATION")
    private fun getPackageCertSha256(context: Context, packageName: String): String? {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNATURES
            )
            val signatures = packageInfo.signatures
            if (signatures.isNullOrEmpty()) return null

            val cert = signatures[0].toByteArray()
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(cert)
            hash.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    // ========================================================================
    // ContentProvider required overrides
    // ========================================================================

    /**
     * Query handler — serves replay templates to the Xposed NetworkReplayHook.
     *
     * URI: content://com.tiger.mask.config/replay_templates
     *
     * Returns a MatrixCursor with enabled replay templates for the Xposed module
     * to use when intercepting HTTP requests in target app processes.
     *
     * Requirements: 29.2, 29.5
     */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        // Security: verify caller signature
        if (!verifyCallerSignature()) return null

        return when (uriMatcher.match(uri)) {
            MATCH_REPLAY_TEMPLATES -> queryReplayTemplates()
            else -> null
        }
    }

    /**
     * Query enabled replay templates from the Room database and return as a Cursor.
     * The Xposed NetworkReplayHook uses this to populate its replay cache.
     */
    private fun queryReplayTemplates(): Cursor? {
        return runBlocking {
            try {
                val db = ProfileDatabase.getInstance(context!!)
                val templates = db.replayDao().getEnabled()

                val columns = arrayOf(
                    "id", "target_pkg", "url_pattern", "method",
                    "request_headers_template", "request_body_template",
                    "response_status", "response_headers_template",
                    "response_body_template", "recorded_at", "enabled",
                    "latency_ms", "content_type", "notes"
                )

                val cursor = android.database.MatrixCursor(columns)
                for (template in templates) {
                    cursor.addRow(arrayOf(
                        template.id,
                        template.targetPkg,
                        template.urlPattern,
                        template.method,
                        template.requestHeadersTemplate,
                        template.requestBodyTemplate,
                        template.responseStatus,
                        template.responseHeadersTemplate,
                        template.responseBodyTemplate,
                        template.recordedAt,
                        if (template.enabled) 1 else 0,
                        template.latencyMs,
                        template.contentType,
                        template.notes
                    ))
                }

                cursor
            } catch (e: Exception) {
                Log.e(TAG, "queryReplayTemplates failed: ${e.message}")
                null
            }
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    // ========================================================================
    // Crash Report Handler (Requirement 12.3)
    // ========================================================================

    /**
     * Handle a hook exception report from the Xposed module running in a target app process.
     *
     * Receives exception details via ContentProvider.call() and forwards them to
     * CrashReporter.reportHookException() for Bugly SDK upload.
     *
     * PII sanitization is applied by CrashReporter before transmission.
     *
     * @param extras Bundle containing hook_class, target_method, target_pkg_hash,
     *               exception_class, exception_message, stack_trace
     * @return Bundle with success status
     */
    private fun handleReportHookException(extras: Bundle?): Bundle {
        val result = Bundle()

        if (extras == null) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "No crash data provided")
            return result
        }

        try {
            val hookClass = extras.getString("hook_class") ?: "unknown"
            val targetMethod = extras.getString("target_method") ?: "unknown"
            val targetPkgHash = extras.getString("target_pkg_hash") ?: "unknown"
            val exceptionClass = extras.getString("exception_class") ?: "Exception"
            val exceptionMessage = extras.getString("exception_message") ?: ""
            val stackTrace = extras.getString("stack_trace") ?: ""

            // Reconstruct a synthetic exception for CrashReporter
            val syntheticException = HookCrashException(
                "$exceptionClass: $exceptionMessage\n$stackTrace"
            )

            // Forward to CrashReporter which applies PII sanitization (Requirement 12.5)
            CrashReporter.reportHookException(
                exception = syntheticException,
                hookClass = hookClass,
                targetMethod = targetMethod,
                targetPackage = targetPkgHash // Already hashed by CrashReportBridge
            )

            result.putBoolean(KEY_SUCCESS, true)
            Log.d(TAG, "Forwarded hook exception to CrashReporter: $hookClass → $exceptionClass")
        } catch (e: Exception) {
            result.putBoolean(KEY_SUCCESS, false)
            result.putString(KEY_ERROR, "Failed to process crash report: ${e.message}")
            Log.e(TAG, "handleReportHookException failed", e)
        }

        return result
    }

    /**
     * Synthetic exception class for hook crashes received from the Xposed module.
     * Uses a distinct class name so Bugly groups hook crashes separately.
     */
    private class HookCrashException(message: String) : Exception(message)
}
