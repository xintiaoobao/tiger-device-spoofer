package com.tiger.xposed.bridge

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XposedBridge
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridge between the Xposed module (running in target app process) and
 * the Tiger ConfigProvider (running in :boot process).
 *
 * Responsibilities:
 * - Query config from ContentProvider via ContentResolver
 * - Decrypt received payload using shared transport key
 * - Verify HMAC integrity of received data
 * - Cache config in-memory with ConcurrentHashMap
 * - Refresh cache on ContentObserver notification (profile change)
 *
 * Security model:
 * - The ContentProvider verifies our package signature before returning data
 * - Payload is encrypted with AES-256-GCM transport key
 * - HMAC-SHA256 ensures data integrity during IPC
 */
object ConfigBridge {

    private const val TAG = "Tiger.ConfigBridge"

    /** ContentProvider authority for Tiger config */
    private const val AUTHORITY = "com.tiger.mask.config"
    private const val CONFIG_URI = "content://$AUTHORITY/profile"

    /** ContentProvider call method names */
    private const val METHOD_GET_CONFIG = "getConfig"
    private const val METHOD_GET_CONFIG_IF_CHANGED = "getConfigIfChanged"
    private const val METHOD_GET_VERSION = "getVersion"
    private const val METHOD_GET_HOOK_TRACER_STATE = "getHookTracerState"

    /** Bundle keys matching ModuleConfigProvider */
    private const val KEY_ENCRYPTED_CONFIG = "encrypted_config"
    private const val KEY_NONCE = "nonce"
    private const val KEY_HMAC = "hmac"
    private const val KEY_SUCCESS = "success"
    private const val KEY_TRACER_ENABLED = "tracer_enabled"
    private const val KEY_CONFIG_VERSION = "config_version"
    private const val KEY_CLIENT_VERSION = "client_version"
    private const val KEY_CONFIG_UNCHANGED = "config_unchanged"

    /** In-memory config cache: packageName -> ConfigPayload */
    private val configCache = ConcurrentHashMap<String, ConfigPayload>()

    /** Global config (not per-app specific) — cached after first fetch */
    @Volatile
    private var globalConfig: ConfigPayload? = null

    /**
     * Current cached config version from the ConfigProvider.
     * Used to skip expensive decryption when config hasn't changed.
     * -1 means no version has been fetched yet.
     */
    @Volatile
    private var cachedConfigVersion: Long = -1L

    /** Timestamp of the last successful config fetch (for latency measurement) */
    @Volatile
    private var lastFetchTimestamp: Long = 0L

    /** Whether we've registered the ContentObserver for cache invalidation */
    @Volatile
    private var observerRegistered = false

    /** JSON parser with lenient settings for config deserialization */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Fetch the active profile configuration for the given target package.
     *
     * This method implements version-based caching:
     * 1. Checks the in-memory cache first (fast path)
     * 2. If cache miss, queries the ContentProvider with version check
     * 3. If version unchanged, returns cached config (skip decryption)
     * 4. If version changed, decrypts and verifies the new payload
     * 5. Caches the result for subsequent calls
     * 6. Registers a ContentObserver for cache invalidation (once)
     *
     * @param targetPkg the package name of the target app
     * @return [ConfigPayload] if config is available and valid, null otherwise
     */
    fun fetchConfig(targetPkg: String): ConfigPayload? {
        // Fast path: return cached config
        configCache[targetPkg]?.let { return it }
        globalConfig?.let {
            configCache[targetPkg] = it
            return it
        }

        // Slow path: query ContentProvider
        val context = getHookContext() ?: run {
            log("fetchConfig: No context available for $targetPkg")
            return null
        }

        // Register observer for cache invalidation (once per process)
        ensureObserverRegistered(context)

        // Query with version check for efficiency
        val config = fetchConfigWithVersionCheck(context, targetPkg)
        if (config != null) {
            globalConfig = config
            configCache[targetPkg] = config
        }

        return config
    }

    /**
     * Refresh the cached configuration after a ContentObserver notification.
     * Uses the version-based approach to avoid unnecessary decryption.
     *
     * This is called internally when the ContentObserver fires, indicating
     * the Tiger app has activated a new profile or updated the current one.
     *
     * @return true if config was successfully refreshed, false otherwise
     */
    fun refreshConfig(): Boolean {
        val context = getHookContext() ?: run {
            log("refreshConfig: No context available")
            return false
        }

        // Use the version-based fetch to check if we actually need to re-decrypt
        val config = fetchConfigWithVersionCheck(context, "")
        if (config != null) {
            globalConfig = config
            // Update all cached entries
            configCache.keys.forEach { pkg ->
                configCache[pkg] = config
            }
            log("refreshConfig: Config refreshed successfully (version=$cachedConfigVersion)")
            return true
        }

        return false
    }

    /**
     * Invalidate all cached configurations.
     * Called when ContentObserver detects a profile change.
     * Triggers an immediate background refresh using version check.
     */
    fun invalidateCache() {
        configCache.clear()
        globalConfig = null
        log("Cache invalidated — triggering refresh (current version=$cachedConfigVersion)")

        // Attempt immediate refresh in background to minimize latency
        // The next hook call will get the fresh config
        try {
            val context = getHookContext()
            if (context != null) {
                val config = fetchConfigWithVersionCheck(context, "")
                if (config != null) {
                    globalConfig = config
                    log("Cache refreshed immediately after invalidation (version=$cachedConfigVersion)")
                }
            }
        } catch (e: Exception) {
            logError("Failed to refresh after invalidation, will retry on next fetch", e)
        }
    }

    /**
     * Get the currently cached config version.
     * Useful for diagnostics and latency measurement.
     */
    fun getCachedVersion(): Long = cachedConfigVersion

    /**
     * Get the timestamp of the last successful config fetch.
     */
    fun getLastFetchTimestamp(): Long = lastFetchTimestamp

    // ========================================================================
    // Version-Based Config Fetch
    // ========================================================================

    /**
     * Fetch config from the ContentProvider with version-based optimization.
     *
     * If we have a cached version, we use "getConfigIfChanged" which allows
     * the provider to return a lightweight "unchanged" response when the
     * config version hasn't changed, avoiding expensive encryption/decryption.
     *
     * @param context Android context from the hooked process
     * @param targetPkg the target package requesting config
     * @return parsed ConfigPayload, or null on failure
     */
    private fun fetchConfigWithVersionCheck(context: Context, targetPkg: String): ConfigPayload? {
        val fetchStart = System.currentTimeMillis()

        return try {
            val uri = Uri.parse(CONFIG_URI)

            if (cachedConfigVersion > 0) {
                // Optimized path: check version first
                val extras = Bundle().apply {
                    putLong(KEY_CLIENT_VERSION, cachedConfigVersion)
                }
                val result = context.contentResolver.call(
                    uri,
                    METHOD_GET_CONFIG_IF_CHANGED,
                    targetPkg.ifBlank { null },
                    extras
                )

                if (result == null) {
                    log("fetchConfigWithVersionCheck: Provider returned null")
                    return null
                }

                val success = result.getBoolean(KEY_SUCCESS, false)
                if (!success) {
                    val error = result.getString("error", "unknown error")
                    log("fetchConfigWithVersionCheck: Provider error: $error")
                    return null
                }

                // Check if config is unchanged
                val unchanged = result.getBoolean(KEY_CONFIG_UNCHANGED, false)
                if (unchanged) {
                    val serverVersion = result.getLong(KEY_CONFIG_VERSION, cachedConfigVersion)
                    log("fetchConfigWithVersionCheck: Config unchanged (version=$serverVersion), using cache")
                    lastFetchTimestamp = System.currentTimeMillis()
                    return globalConfig
                }

                // Config changed — decrypt the new payload
                val newVersion = result.getLong(KEY_CONFIG_VERSION, cachedConfigVersion + 1)
                val payload = decryptAndVerify(result) ?: return null
                val config = parseConfig(payload)

                cachedConfigVersion = newVersion
                lastFetchTimestamp = System.currentTimeMillis()

                val elapsed = System.currentTimeMillis() - fetchStart
                log("fetchConfigWithVersionCheck: Config updated (version=$newVersion, ${elapsed}ms)")

                config
            } else {
                // First fetch: no cached version, use full getConfig
                val result = queryConfigProvider(context, targetPkg) ?: return null
                val payload = decryptAndVerify(result) ?: return null
                val config = parseConfig(payload)

                // Extract version from response
                cachedConfigVersion = result.getLong(KEY_CONFIG_VERSION, 1L)
                lastFetchTimestamp = System.currentTimeMillis()

                val elapsed = System.currentTimeMillis() - fetchStart
                log("fetchConfigWithVersionCheck: Initial fetch (version=$cachedConfigVersion, ${elapsed}ms)")

                config
            }
        } catch (e: Exception) {
            logError("fetchConfigWithVersionCheck: Exception", e)
            null
        }
    }

    // ========================================================================
    // ContentProvider Query
    // ========================================================================

    /**
     * Query the Tiger ConfigProvider for the active profile config.
     *
     * @param context Android context from the hooked process
     * @param targetPkg the target package requesting config
     * @return Bundle with encrypted config, nonce, and HMAC; or null on failure
     */
    private fun queryConfigProvider(context: Context, targetPkg: String): Bundle? {
        return try {
            val uri = Uri.parse(CONFIG_URI)
            val result = context.contentResolver.call(
                uri,
                METHOD_GET_CONFIG,
                targetPkg,
                null
            )

            if (result == null) {
                log("queryConfigProvider: ContentProvider returned null for $targetPkg")
                return null
            }

            val success = result.getBoolean(KEY_SUCCESS, false)
            if (!success) {
                val error = result.getString("error", "unknown error")
                log("queryConfigProvider: Provider returned error: $error")
                return null
            }

            result
        } catch (e: Exception) {
            logError("queryConfigProvider: Exception querying provider", e)
            null
        }
    }

    // ========================================================================
    // Decryption and Verification
    // ========================================================================

    /**
     * Decrypt the config payload and verify its HMAC integrity.
     *
     * The ContentProvider returns:
     * - encrypted_config: AES-256-GCM ciphertext + 16-byte auth tag
     * - nonce: 12-byte GCM nonce
     * - hmac: HMAC-SHA256 over (nonce || ciphertext || tag)
     *
     * @param bundle the Bundle received from ContentProvider
     * @return decrypted plaintext bytes, or null if verification fails
     */
    private fun decryptAndVerify(bundle: Bundle): ByteArray? {
        val encryptedConfig = bundle.getByteArray(KEY_ENCRYPTED_CONFIG)
        val nonce = bundle.getByteArray(KEY_NONCE)
        val hmac = bundle.getByteArray(KEY_HMAC)

        if (encryptedConfig == null || nonce == null || hmac == null) {
            log("decryptAndVerify: Missing required fields in bundle")
            return null
        }

        // Reconstruct the full encrypted payload: [nonce | ciphertext]
        val fullPayload = nonce + encryptedConfig

        // Verify HMAC before decryption (authenticate-then-decrypt)
        if (!CryptoHelper.verifyHmac(fullPayload, hmac)) {
            log("decryptAndVerify: HMAC verification failed — possible tampering")
            return null
        }

        // Decrypt using transport key
        return try {
            CryptoHelper.decrypt(encryptedConfig, nonce)
        } catch (e: Exception) {
            logError("decryptAndVerify: Decryption failed", e)
            null
        }
    }

    // ========================================================================
    // Config Parsing
    // ========================================================================

    /**
     * Parse decrypted JSON bytes into a [ConfigPayload].
     */
    private fun parseConfig(decryptedBytes: ByteArray): ConfigPayload {
        val jsonString = decryptedBytes.toString(Charsets.UTF_8)
        return json.decodeFromString<ConfigPayload>(jsonString)
    }

    // ========================================================================
    // ContentObserver for Cache Invalidation
    // ========================================================================

    /**
     * Register a ContentObserver to listen for profile changes.
     * When the Tiger app activates a new profile or edits the current one,
     * the ContentProvider notifies observers, and we refresh our cache.
     *
     * The observer triggers an immediate version-checked refresh to minimize
     * the latency between profile activation and hooks being updated.
     * Target: < 2 seconds end-to-end.
     */
    private fun ensureObserverRegistered(context: Context) {
        if (observerRegistered) return
        synchronized(this) {
            if (observerRegistered) return

            try {
                val uri = Uri.parse(CONFIG_URI)
                val handler = Handler(Looper.getMainLooper())
                context.contentResolver.registerContentObserver(
                    uri,
                    true, // notifyForDescendants
                    object : ContentObserver(handler) {
                        override fun onChange(selfChange: Boolean) {
                            onChange(selfChange, null)
                        }

                        override fun onChange(selfChange: Boolean, uri: Uri?) {
                            val changeStart = System.currentTimeMillis()
                            log("ContentObserver: Config changed (uri=$uri), refreshing cache")

                            // Invalidate and immediately refresh with version check
                            // This ensures hooks get the new config ASAP (< 2s target)
                            invalidateCache()

                            val elapsed = System.currentTimeMillis() - changeStart
                            log("ContentObserver: Refresh completed in ${elapsed}ms")
                        }
                    }
                )
                observerRegistered = true
                log("ContentObserver registered for config changes")
            } catch (e: Exception) {
                logError("Failed to register ContentObserver", e)
            }
        }
    }

    // ========================================================================
    // Context Acquisition
    // ========================================================================

    /**
     * Get an Android Context from the hooked application process.
     * Uses ActivityThread.currentApplication() which is available in all app processes.
     */
    private fun getHookContext(): Context? {
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApp = activityThread.getMethod("currentApplication")
            currentApp.invoke(null) as? Context
        } catch (e: Exception) {
            logError("getHookContext: Failed to get context", e)
            null
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Exception) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message")
        XposedBridge.log(e)
    }

    // ========================================================================
    // Data Models
    // ========================================================================

    /**
     * Complete configuration payload received from the ConfigProvider.
     * Contains all spoofing settings for the active profile.
     */
    @Serializable
    data class ConfigPayload(
        val profileId: String = "",
        val profileName: String = "",
        val device: DeviceMaskConfig = DeviceMaskConfig(),
        val display: DisplayMaskConfig = DisplayMaskConfig(),
        val sim: List<SimMaskConfig> = emptyList(),
        val fiveG: FiveGMaskConfig? = null,
        val location: LocationMaskConfig = LocationMaskConfig(),
        val hiddenApps: List<String> = emptyList(),
        val webview: WebViewMaskConfig = WebViewMaskConfig(),
        val battery: BatteryMaskConfig = BatteryMaskConfig(),
        val cpu: CpuMaskConfig = CpuMaskConfig(),
        val memory: MemoryMaskConfig = MemoryMaskConfig(),
        val storage: StorageMaskConfig = StorageMaskConfig(),
        val camera: CameraMaskConfig = CameraMaskConfig(),
        val bluetooth: BluetoothMaskConfig = BluetoothMaskConfig(),
        val nfc: NfcMaskConfig = NfcMaskConfig(),
        val audio: AudioMaskConfig = AudioMaskConfig(),
        val locale: LocaleMaskConfig = LocaleMaskConfig(),
        val sensor: SensorMaskConfig = SensorMaskConfig(),
        val honeyPot: HoneyPotMaskConfig = HoneyPotMaskConfig(),
        val integrity: IntegrityMaskConfig = IntegrityMaskConfig(),
        val replay: ReplayConfig? = null,
        val perAppRules: Map<String, PerAppConfig> = emptyMap(),
        val whitelistedPackages: List<String> = emptyList(),
        val hookTracerEnabled: Boolean = false,

        // ====================================================================
        // Tiger–Panda Parity — Profile-global extensions (design.md §4.1)
        //
        // Every field below defaults to its OFF / most-conservative value so
        // that historical profiles that predate this extension deserialize
        // with these extensions disabled (cross-cutting constraint 7:
        // "all newly-added configuration fields default to OFF"). Combined
        // with the Json { ignoreUnknownKeys = true; coerceInputValues = true }
        // parser configured above, both directions of backward compatibility
        // are preserved:
        //
        //   - old client, new payload: unknown fields are ignored.
        //   - new client, old payload: missing fields fall back to defaults.
        //
        // Enum-like fields (installTimeMode / hideAccessibilityMode /
        // canvasNoiseBackend) are kept as plain `String` rather than
        // Kotlin enums, per the explicit decision recorded in design.md §4.1
        // ("kotlinx.serialization is most forgiving toward string enums —
        // unknown values are accepted by the parser and validated by the
        // consuming module at use time, rather than aborting deserialization
        // of the whole payload"). Valid values are documented per field.
        // ====================================================================

        // --- Requirement 5: TLS JA3 fingerprint spoofing -------------------
        /** Whether TLS JA3 fingerprint spoofing is globally enabled. */
        val tlsJa3Enabled: Boolean = false,
        /** Identifier of the preset JA3 profile to apply. Empty string
         *  means "no profile selected" and is interpreted as disabled even
         *  when [tlsJa3Enabled] is true. */
        val tlsJa3Profile: String = "",

        // --- Requirement 6: Per-profile deterministic Canvas noise --------
        /** Whether Canvas fingerprint noise injection is globally enabled. */
        val canvasNoiseEnabled: Boolean = false,
        /** Noise backend. Valid values: "js_xorshift" (WebView JS shim),
         *  "rust_xoshiro" (native xoshiro256++ via libtiger_core). */
        val canvasNoiseBackend: String = "js_xorshift",

        // --- Requirement 7: Install time offset spoofing ------------------
        /** Whether install-time (firstInstallTime / lastUpdateTime)
         *  spoofing is globally enabled. */
        val installTimeEnabled: Boolean = false,
        /** Spoofing mode. Valid values: "offset" (add [installTimeOffset]
         *  seconds to real timestamps), "absolute" (replace
         *  firstInstallTime with [installTimeAbsolute] millis). */
        val installTimeMode: String = "offset",
        /** Signed offset in SECONDS applied when [installTimeMode] == "offset".
         *  Negative values make the install appear older. */
        val installTimeOffset: Long = 0L,
        /** Absolute Unix timestamp in MILLISECONDS used when
         *  [installTimeMode] == "absolute". */
        val installTimeAbsolute: Long = 0L,

        // --- Requirement 8: Accessibility service list hiding -------------
        /** Whether Accessibility service list hiding is globally enabled. */
        val hideAccessibilityEnabled: Boolean = false,
        /** Hiding scope. Valid values:
         *  "enabled_only" — only enabled services list is cleared,
         *  "all" — both enabled and installed services lists are cleared. */
        val hideAccessibilityMode: String = "enabled_only",

        // --- Requirement 9: Skip lockscreen -------------------------------
        /** Whether the "skip lockscreen" KeyguardManager override is
         *  globally enabled. Per-app override is
         *  [PerAppConfig.skipLockscreenEnabledOverride]. */
        val skipLockscreenEnabled: Boolean = false,
    ) {
        /**
         * Check if a package is whitelisted (excluded from all hooks).
         */
        fun isWhitelisted(pkg: String): Boolean {
            return pkg in whitelistedPackages ||
                perAppRules[pkg]?.isWhitelisted == true
        }

        /**
         * Get per-app rule for a specific package, or null if using global defaults.
         */
        fun getPerAppRule(pkg: String): PerAppConfig? {
            return perAppRules[pkg]
        }
    }

    /**
     * Per-app configuration overrides.
     * Controls which hook categories are active for a specific target app.
     */
    @Serializable
    data class PerAppConfig(
        val packageName: String = "",
        val deviceEnabled: Boolean = true,
        val simEnabled: Boolean = true,
        val locationEnabled: Boolean = true,
        val appHideEnabled: Boolean = true,
        val webviewEnabled: Boolean = true,
        val batteryEnabled: Boolean = true,
        val cpuEnabled: Boolean = true,
        val memoryEnabled: Boolean = true,
        val storageEnabled: Boolean = true,
        val cameraEnabled: Boolean = true,
        val bluetoothEnabled: Boolean = true,
        val sensorEnabled: Boolean = true,
        val biometricBypass: String = "off", // "off" | "pass" | "fail"
        val localeOverrideJson: String = "",
        val deviceOverrideJson: String = "",
        val isWhitelisted: Boolean = false,

        // ====================================================================
        // Tiger–Panda Parity — Per-app extensions (design.md §4.2)
        //
        // Naming convention (design.md §4.2):
        //   - `Override` suffix (Boolean?)  → per-app override of a global
        //     switch. `null` = inherit global; non-null = force enable/disable.
        //   - `Enabled`  suffix (Boolean)   → per-app independent toggle,
        //     default `true` so the Profile-global switch decides overall
        //     semantics (cross-cutting 7: behavior is OFF by default is
        //     enforced at the global level; per-app `Enabled` merely gates
        //     whether this app participates when the global switch is on).
        //   - `Value`    suffix (Boolean)   → per-app spoofed return value
        //     (Req 9: KeyguardManager.isKeyguardSecure / isDeviceSecure).
        //
        // All merging must remain `perApp?.<field> ?: config.<field>` or
        // `override ?: global` (cross-cutting constraint 3) — do NOT
        // introduce a new merging mechanism.
        // ====================================================================

        // --- Requirement 1: AppHide HMA ------------------------------------
        /** Per-app override of the Profile-global `hiddenApps` list.
         *  `null` = inherit global; non-null replaces global entirely. */
        val hiddenPackagesOverride: List<String>? = null,

        // --- Requirement 2: LockscreenSpoof --------------------------------
        /** Per-app master switch for [com.tiger.xposed.hooks.LockscreenSpoofHook].
         *  Defaults to `true` so that [lockscreenSpoofMode] alone decides
         *  whether any Hook is actually applied (mode == "off" → no-op). */
        val lockscreenEnabled: Boolean = true,
        /** Spoofing mode. Valid values: "off" (no spoofing),
         *  "secure" (device appears locked with a secure credential),
         *  "insecure" (device appears unlocked / no credential). */
        val lockscreenSpoofMode: String = "off",

        // --- Requirement 5: TLS JA3 ----------------------------------------
        /** Per-app override of global `tlsJa3Enabled`.
         *  `null` = inherit global; `true`/`false` = force enable/disable. */
        val tlsJa3EnabledOverride: Boolean? = null,

        // --- Requirement 7: Install time ----------------------------------
        /** Per-app master switch for install-time spoofing.
         *  Defaults to `true`; the Profile-global `installTimeEnabled`
         *  decides overall semantics (cross-cutting 7). */
        val installTimeEnabled: Boolean = true,
        /** Packages for which install-time spoofing should be applied when
         *  queried FROM this app. Empty list = applies to all packages
         *  queried by this app (Req 7 AC 6). */
        val installTimeTargetPackages: List<String> = emptyList(),

        // --- Requirement 8: Accessibility hide -----------------------------
        /** Per-app master switch for [com.tiger.xposed.hooks.A11yHideHook]. */
        val a11yEnabled: Boolean = true,
        /** Per-app override of global `hideAccessibilityEnabled`. */
        val hideAccessibilityEnabledOverride: Boolean? = null,

        // --- Requirement 9: Skip lockscreen --------------------------------
        /** Per-app override of global `skipLockscreenEnabled`. */
        val skipLockscreenEnabledOverride: Boolean? = null,
        /** Spoofed return value for `KeyguardManager.isKeyguardSecure()`
         *  when [lockscreenSpoofMode] == "off" and the skip-lockscreen
         *  logic decides to override. Default `true` models the
         *  "has credential but lockscreen is skipped" scenario. */
        val isKeyguardSecureValue: Boolean = true,
        /** Spoofed return value for `KeyguardManager.isDeviceSecure()`
         *  under the same conditions as [isKeyguardSecureValue]. */
        val isDeviceSecureValue: Boolean = true,
    )

    // ========================================================================
    // Mask Config Data Classes
    // ========================================================================

    @Serializable
    data class DeviceMaskConfig(
        val brand: String = "",
        val model: String = "",
        val manufacturer: String = "",
        val product: String = "",
        val device: String = "",
        val hardware: String = "",
        val board: String = "",
        val display: String = "",
        val fingerprint: String = "",
        val serial: String = "",
        val host: String = "",
        val buildId: String = "",
        val tags: String = "release-keys",
        val type: String = "user",
        val time: Long = 0L,
        val bootloader: String = "",
        val radio: String = "",
        val user: String = "",
        val cpuAbi: String = "arm64-v8a",
        val cpuAbi2: String = "",
        val supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
        val supported32BitAbis: List<String> = listOf("armeabi-v7a", "armeabi"),
        val supported64BitAbis: List<String> = listOf("arm64-v8a"),
        val sdkInt: Int = 34,
        val versionRelease: String = "14",
        val securityPatch: String = "",
        val versionIncremental: String = "",
        val codename: String = "REL",
        val baseOs: String = "",
        val androidId: String = "",
        val imei: String = "",
        val imei2: String = "",
        val meid: String = "",
        val macWifi: String = "",
        val macBluetooth: String = "",
        val macEth: String = "",
        val widevineId: String = "",
        val gsfId: String = "",
    )

    @Serializable
    data class DisplayMaskConfig(
        val widthPixels: Int = 1080,
        val heightPixels: Int = 2400,
        val density: Float = 2.75f,
        val densityDpi: Int = 440,
        val scaledDensity: Float = 2.75f,
        val xdpi: Float = 440f,
        val ydpi: Float = 440f,
        val refreshRate: Int = 60,
        val supportedRefreshRates: List<Int> = listOf(60, 120),
    )

    @Serializable
    data class SimMaskConfig(
        val slot: Int = 0,
        val operatorCode: String = "",
        val operatorName: String = "",
        val countryIso: String = "",
        val simSerial: String = "",
        val subscriberId: String = "",
        val line1Number: String = "",
        val networkType: Int = 13,
        val dataNetworkType: Int = 13,
        val voiceNetworkType: Int = 13,
        val phoneType: Int = 1,
        val simState: Int = 5,
        val groupIdLevel1: String = "",
        val eid: String = "",
        val esimProfileJson: String = "",
    )

    @Serializable
    data class FiveGMaskConfig(
        val nrBand: Int = 0,
        val ssbIndex: Int = 0,
        val gnbId: Long = 0L,
        val rsrpSs: Int = -80,
        val rsrqSs: Int = -10,
        val sinrSs: Int = 20,
    )

    @Serializable
    data class LocationMaskConfig(
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val altitude: Double = 0.0,
        val speed: Float = 0f,
        val bearing: Float = 0f,
        val accuracy: Float = 10f,
        val verticalAccuracy: Float = 5f,
        val satelliteCount: Int = 12,
        val cellInfoJson: String = "",
        val wifiScanJson: String = "",
    )

    @Serializable
    data class WebViewMaskConfig(
        val userAgent: String = "",
        val secChUa: String = "",
        val platform: String = "",
        val hardwareConcurrency: Int = 8,
        val deviceMemory: Float = 8f,
        val languages: List<String> = listOf("zh-CN", "en-US"),
        val gpuVendor: String = "",
        val gpuRenderer: String = "",
        val glVersion: String = "",
        val glExtensions: List<String> = emptyList(),
        val fontList: List<String> = emptyList(),
        val canvasNoiseSeed: String = "",
        val audioNoiseSeed: String = "",
        val webglNoiseSeed: String = "",
    )

    @Serializable
    data class BatteryMaskConfig(
        val capacityPercent: Int = 75,
        val status: Int = 3,
        val temperatureTenths: Int = 280,
        val voltageMv: Int = 4100,
        val technology: String = "Li-ion",
        val health: Int = 2,
        val designCapacityMah: Int = 5000,
        val chargeCycles: Int = 150,
    )

    @Serializable
    data class CpuMaskConfig(
        val cpuModel: String = "",
        val coreCount: Int = 8,
        val frequenciesMhz: List<Int> = emptyList(),
        val architecture: String = "arm64-v8a",
    )

    @Serializable
    data class MemoryMaskConfig(
        val totalRamBytes: Long = 8L * 1024 * 1024 * 1024,
        val availableRamBytes: Long = 4L * 1024 * 1024 * 1024,
    )

    @Serializable
    data class StorageMaskConfig(
        val totalInternalBytes: Long = 128L * 1024 * 1024 * 1024,
        val freeInternalBytes: Long = 64L * 1024 * 1024 * 1024,
        val totalExternalBytes: Long = 0L,
        val freeExternalBytes: Long = 0L,
    )

    @Serializable
    data class CameraMaskConfig(
        val camerasJson: String = "[]",
    )

    @Serializable
    data class BluetoothMaskConfig(
        val btName: String = "",
        val btAddress: String = "",
        val btEnabled: Boolean = true,
        val bondedDevicesJson: String = "[]",
    )

    @Serializable
    data class LocaleMaskConfig(
        val timezoneId: String = "",
        val language: String = "",
        val country: String = "",
        val timeFormat: String = "24",
    )

    @Serializable
    data class NfcMaskConfig(
        val nfcEnabled: Boolean = true,
        val secureNfcEnabled: Boolean = false,
        val nfcAvailable: Boolean = true,
    )

    @Serializable
    data class AudioMaskConfig(
        val outputSampleRate: String = "48000",
        val outputFramesPerBuffer: String = "192",
        val audioOutputChannelCount: Int = 2,
        val audioInputChannelCount: Int = 1,
        val audioLowLatencySupported: Boolean = true,
        val audioProSupported: Boolean = false,
    )

    @Serializable
    data class SensorMaskConfig(
        val sensorsJson: String = "[]",
        val noiseSeed: String = "",
    )

    @Serializable
    data class HoneyPotMaskConfig(
        val aaid: String = "",
        val oaid: String = "",
        val vaid: String = "",
        val tifa: String = "",
        val fbReferrer: String = "",
        val installReferrerJson: String = "",
        val adjustId: String = "",
        val appsflyerId: String = "",
        val branchId: String = "",
        val kochavaId: String = "",
    )

    @Serializable
    data class IntegrityMaskConfig(
        val pifJson: String = "",
        val widevineLevel: Int = 1,
        val verifiedBootState: String = "green",
        val verityMode: String = "enforcing",
        val flashLocked: Boolean = true,
    )

    // ========================================================================
    // Network Traffic Replay Config (Requirements 29.1 - 29.5)
    // ========================================================================

    /**
     * Configuration for the network traffic replay system.
     * Controls which URLs are intercepted and what template responses are returned.
     */
    @Serializable
    data class ReplayConfig(
        /** Whether replay mode is enabled for this profile */
        val enabled: Boolean = false,
        /** List of replay templates to apply */
        val templates: List<ReplayTemplateConfig> = emptyList(),
        /** Custom placeholder values for substitution (key → value) */
        val placeholders: Map<String, String> = emptyMap(),
    )

    /**
     * A single replay template configuration entry.
     * Defines a URL pattern to match and the template response to return.
     */
    @Serializable
    data class ReplayTemplateConfig(
        val id: String = "",
        val urlPattern: String = "",
        val method: String = "GET",
        val responseStatus: Int = 200,
        val responseHeaders: Map<String, String> = emptyMap(),
        val responseBody: String = "",
        val latencyMs: Int = 0,
        val contentType: String? = null,
    )
}
