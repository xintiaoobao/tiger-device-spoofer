package com.tiger.xposed.util

import com.tiger.xposed.bridge.ConfigBridge
import de.robv.android.xposed.XposedBridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Utility class for resolving per-app rules and field-level overrides.
 *
 * This class implements the per-app rule resolution logic described in Requirement 11:
 *
 * 1. If target app is whitelisted → skip all hooks entirely (return early)
 * 2. If target app has per-app rule with field override → use override value
 * 3. If target app has per-app rule without override → use Profile global value
 * 4. If target app has no per-app rule → use Profile global value
 *
 * The resolver integrates with [ConfigBridge] to read per-app rules from the
 * cached config payload. It supports:
 * - Independent category toggles per app (device/sim/location/app_hide/webview/
 *   battery/cpu/memory/storage/camera/bluetooth)
 * - Field-level device overrides via `deviceOverrideJson`
 * - Field-level locale overrides via `localeOverrideJson`
 * - Whitelist checking (completely excluded apps)
 *
 * Thread safety: This class is stateless and all methods are thread-safe.
 * The underlying [ConfigBridge.ConfigPayload] is immutable once fetched.
 *
 * Requirements: 11.1, 11.2, 11.3, 11.4
 */
object PerAppRuleResolver {

    private const val TAG = "Tiger.PerAppRuleResolver"

    /** JSON parser for override JSON fields */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ========================================================================
    // Hook Category Enum
    // ========================================================================

    /**
     * Enumeration of all independently toggleable hook categories.
     * Each category maps to a boolean field in [ConfigBridge.PerAppConfig].
     */
    enum class HookCategory {
        DEVICE,
        SIM,
        LOCATION,
        APP_HIDE,
        WEBVIEW,
        BATTERY,
        CPU,
        MEMORY,
        STORAGE,
        CAMERA,
        BLUETOOTH,
        SENSOR;

        companion object {
            /**
             * Parse a category from its string representation.
             * Accepts lowercase names with or without underscores.
             */
            fun fromString(name: String): HookCategory? {
                return when (name.lowercase().replace("-", "_")) {
                    "device" -> DEVICE
                    "sim" -> SIM
                    "location" -> LOCATION
                    "app_hide", "apphide" -> APP_HIDE
                    "webview" -> WEBVIEW
                    "battery" -> BATTERY
                    "cpu" -> CPU
                    "memory" -> MEMORY
                    "storage" -> STORAGE
                    "camera" -> CAMERA
                    "bluetooth" -> BLUETOOTH
                    "sensor" -> SENSOR
                    else -> null
                }
            }
        }
    }

    // ========================================================================
    // Whitelist Check
    // ========================================================================

    /**
     * Check if a package is whitelisted (excluded from all hooks).
     *
     * A whitelisted app receives zero hooks — the Xposed module should
     * return immediately without installing any hook for this package.
     *
     * An app is considered whitelisted if:
     * - It appears in [ConfigBridge.ConfigPayload.whitelistedPackages], OR
     * - Its per-app rule has [ConfigBridge.PerAppConfig.isWhitelisted] = true
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return true if the app should be completely skipped
     */
    fun isWhitelisted(pkg: String, config: ConfigBridge.ConfigPayload): Boolean {
        return config.isWhitelisted(pkg)
    }

    // ========================================================================
    // Category Toggle Check
    // ========================================================================

    /**
     * Check if a specific hook category is enabled for the target package.
     *
     * Resolution logic:
     * 1. If no per-app rule exists for this package → category is enabled (global default)
     * 2. If per-app rule exists → check the category-specific toggle field
     *
     * @param pkg the target package name
     * @param category the hook category to check
     * @param config the active profile configuration
     * @return true if the category should be active for this package
     */
    fun isCategoryEnabled(
        pkg: String,
        category: HookCategory,
        config: ConfigBridge.ConfigPayload
    ): Boolean {
        val perApp = config.getPerAppRule(pkg)
            ?: return true // No per-app rule → all categories enabled by default

        return when (category) {
            HookCategory.DEVICE -> perApp.deviceEnabled
            HookCategory.SIM -> perApp.simEnabled
            HookCategory.LOCATION -> perApp.locationEnabled
            HookCategory.APP_HIDE -> perApp.appHideEnabled
            HookCategory.WEBVIEW -> perApp.webviewEnabled
            HookCategory.BATTERY -> perApp.batteryEnabled
            HookCategory.CPU -> perApp.cpuEnabled
            HookCategory.MEMORY -> perApp.memoryEnabled
            HookCategory.STORAGE -> perApp.storageEnabled
            HookCategory.CAMERA -> perApp.cameraEnabled
            HookCategory.BLUETOOTH -> perApp.bluetoothEnabled
            HookCategory.SENSOR -> perApp.sensorEnabled
        }
    }

    /**
     * Convenience overload accepting category as a string.
     *
     * @param pkg the target package name
     * @param categoryName the category name (e.g., "device", "sim", "app_hide")
     * @param config the active profile configuration
     * @return true if the category is enabled, or true if category name is unrecognized
     */
    fun isCategoryEnabled(
        pkg: String,
        categoryName: String,
        config: ConfigBridge.ConfigPayload
    ): Boolean {
        val category = HookCategory.fromString(categoryName)
            ?: return true // Unknown category → default enabled (safe fallback)
        return isCategoryEnabled(pkg, category, config)
    }

    // ========================================================================
    // Device Field-Level Override Resolution
    // ========================================================================

    /**
     * Resolve a device field value with per-app override support.
     *
     * Resolution priority (highest to lowest):
     * 1. Per-app `deviceOverrideJson` field value (if key exists and is non-empty)
     * 2. Global Profile device config value (the `globalValue` parameter)
     *
     * The `deviceOverrideJson` is a JSON object where keys are field names
     * (matching [ConfigBridge.DeviceMaskConfig] property names) and values
     * are the override strings. Example:
     * ```json
     * {
     *   "brand": "Xiaomi",
     *   "model": "Redmi Note 12",
     *   "imei": "861234567890123"
     * }
     * ```
     *
     * @param pkg the target package name
     * @param fieldName the device field name to resolve (e.g., "brand", "model", "imei")
     * @param globalValue the global Profile value for this field (fallback)
     * @param config the active profile configuration
     * @return the resolved value: per-app override if available, otherwise globalValue
     */
    fun resolveDeviceField(
        pkg: String,
        fieldName: String,
        globalValue: String,
        config: ConfigBridge.ConfigPayload
    ): String {
        val perApp = config.getPerAppRule(pkg) ?: return globalValue

        // If device category is disabled for this app, return empty (no spoofing)
        if (!perApp.deviceEnabled) return ""

        // Check deviceOverrideJson for field-level override
        val overrideValue = getDeviceOverride(perApp, fieldName)
        return if (!overrideValue.isNullOrEmpty()) overrideValue else globalValue
    }

    /**
     * Resolve a device field value (Long type) with per-app override support.
     *
     * @param pkg the target package name
     * @param fieldName the device field name to resolve
     * @param globalValue the global Profile value for this field (fallback)
     * @param config the active profile configuration
     * @return the resolved value
     */
    fun resolveDeviceFieldLong(
        pkg: String,
        fieldName: String,
        globalValue: Long,
        config: ConfigBridge.ConfigPayload
    ): Long {
        val perApp = config.getPerAppRule(pkg) ?: return globalValue

        if (!perApp.deviceEnabled) return 0L

        val overrideValue = getDeviceOverride(perApp, fieldName)
        return if (!overrideValue.isNullOrEmpty()) {
            overrideValue.toLongOrNull() ?: globalValue
        } else {
            globalValue
        }
    }

    /**
     * Resolve a device field value (Int type) with per-app override support.
     *
     * @param pkg the target package name
     * @param fieldName the device field name to resolve
     * @param globalValue the global Profile value for this field (fallback)
     * @param config the active profile configuration
     * @return the resolved value
     */
    fun resolveDeviceFieldInt(
        pkg: String,
        fieldName: String,
        globalValue: Int,
        config: ConfigBridge.ConfigPayload
    ): Int {
        val perApp = config.getPerAppRule(pkg) ?: return globalValue

        if (!perApp.deviceEnabled) return 0

        val overrideValue = getDeviceOverride(perApp, fieldName)
        return if (!overrideValue.isNullOrEmpty()) {
            overrideValue.toIntOrNull() ?: globalValue
        } else {
            globalValue
        }
    }

    // ========================================================================
    // Locale Field-Level Override Resolution
    // ========================================================================

    /**
     * Resolve a locale field value with per-app override support.
     *
     * The `localeOverrideJson` is a JSON object with locale-related fields:
     * ```json
     * {
     *   "timezoneId": "America/New_York",
     *   "language": "en",
     *   "country": "US",
     *   "timeFormat": "12"
     * }
     * ```
     *
     * @param pkg the target package name
     * @param fieldName the locale field name (e.g., "timezoneId", "language", "country")
     * @param globalValue the global Profile locale value (fallback)
     * @param config the active profile configuration
     * @return the resolved value: per-app override if available, otherwise globalValue
     */
    fun resolveLocaleField(
        pkg: String,
        fieldName: String,
        globalValue: String,
        config: ConfigBridge.ConfigPayload
    ): String {
        val perApp = config.getPerAppRule(pkg) ?: return globalValue

        val overrideValue = getLocaleOverride(perApp, fieldName)
        return if (!overrideValue.isNullOrEmpty()) overrideValue else globalValue
    }

    // ========================================================================
    // Bulk Resolution — Get All Device Overrides
    // ========================================================================

    /**
     * Get all device field overrides for a package as a map.
     *
     * Useful when a hook needs to check multiple fields at once
     * (e.g., DeviceMaskHook setting all Build.* fields).
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return map of fieldName → overrideValue, empty if no overrides exist
     */
    fun getAllDeviceOverrides(
        pkg: String,
        config: ConfigBridge.ConfigPayload
    ): Map<String, String> {
        val perApp = config.getPerAppRule(pkg) ?: return emptyMap()

        if (!perApp.deviceEnabled) return emptyMap()

        return parseOverrideJson(perApp.deviceOverrideJson)
    }

    /**
     * Get all locale overrides for a package as a map.
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return map of fieldName → overrideValue, empty if no overrides exist
     */
    fun getAllLocaleOverrides(
        pkg: String,
        config: ConfigBridge.ConfigPayload
    ): Map<String, String> {
        val perApp = config.getPerAppRule(pkg) ?: return emptyMap()
        return parseOverrideJson(perApp.localeOverrideJson)
    }

    // ========================================================================
    // Biometric Bypass Resolution
    // ========================================================================

    /**
     * Get the biometric bypass mode for a specific package.
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return "off" (default), "pass" (always succeed), or "fail" (always fail)
     */
    fun getBiometricBypassMode(
        pkg: String,
        config: ConfigBridge.ConfigPayload
    ): String {
        val perApp = config.getPerAppRule(pkg) ?: return "off"
        return perApp.biometricBypass
    }

    // ========================================================================
    // Resolved Config Builder — Full Resolution for a Package
    // ========================================================================

    /**
     * Build a fully resolved [ConfigBridge.DeviceMaskConfig] for a specific package,
     * applying all per-app device field overrides on top of the global config.
     *
     * This is the primary integration point for hook classes that need a complete
     * device config with per-app overrides already applied.
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return a new [ConfigBridge.DeviceMaskConfig] with overrides applied
     */
    fun resolveDeviceConfig(
        pkg: String,
        config: ConfigBridge.ConfigPayload
    ): ConfigBridge.DeviceMaskConfig {
        val globalDevice = config.device
        val overrides = getAllDeviceOverrides(pkg, config)

        if (overrides.isEmpty()) return globalDevice

        // Apply overrides to create a new DeviceMaskConfig
        return globalDevice.copy(
            brand = overrides["brand"] ?: globalDevice.brand,
            model = overrides["model"] ?: globalDevice.model,
            manufacturer = overrides["manufacturer"] ?: globalDevice.manufacturer,
            product = overrides["product"] ?: globalDevice.product,
            device = overrides["device"] ?: globalDevice.device,
            hardware = overrides["hardware"] ?: globalDevice.hardware,
            board = overrides["board"] ?: globalDevice.board,
            display = overrides["display"] ?: globalDevice.display,
            fingerprint = overrides["fingerprint"] ?: globalDevice.fingerprint,
            serial = overrides["serial"] ?: globalDevice.serial,
            host = overrides["host"] ?: globalDevice.host,
            buildId = overrides["buildId"] ?: globalDevice.buildId,
            tags = overrides["tags"] ?: globalDevice.tags,
            type = overrides["type"] ?: globalDevice.type,
            time = overrides["time"]?.toLongOrNull() ?: globalDevice.time,
            bootloader = overrides["bootloader"] ?: globalDevice.bootloader,
            radio = overrides["radio"] ?: globalDevice.radio,
            user = overrides["user"] ?: globalDevice.user,
            cpuAbi = overrides["cpuAbi"] ?: globalDevice.cpuAbi,
            cpuAbi2 = overrides["cpuAbi2"] ?: globalDevice.cpuAbi2,
            sdkInt = overrides["sdkInt"]?.toIntOrNull() ?: globalDevice.sdkInt,
            versionRelease = overrides["versionRelease"] ?: globalDevice.versionRelease,
            securityPatch = overrides["securityPatch"] ?: globalDevice.securityPatch,
            versionIncremental = overrides["versionIncremental"] ?: globalDevice.versionIncremental,
            codename = overrides["codename"] ?: globalDevice.codename,
            baseOs = overrides["baseOs"] ?: globalDevice.baseOs,
            androidId = overrides["androidId"] ?: globalDevice.androidId,
            imei = overrides["imei"] ?: globalDevice.imei,
            imei2 = overrides["imei2"] ?: globalDevice.imei2,
            meid = overrides["meid"] ?: globalDevice.meid,
            macWifi = overrides["macWifi"] ?: globalDevice.macWifi,
            macBluetooth = overrides["macBluetooth"] ?: globalDevice.macBluetooth,
            macEth = overrides["macEth"] ?: globalDevice.macEth,
            widevineId = overrides["widevineId"] ?: globalDevice.widevineId,
            gsfId = overrides["gsfId"] ?: globalDevice.gsfId,
        )
    }

    /**
     * Build a fully resolved [ConfigBridge.LocaleMaskConfig] for a specific package,
     * applying all per-app locale overrides on top of the global config.
     *
     * @param pkg the target package name
     * @param config the active profile configuration
     * @return a new [ConfigBridge.LocaleMaskConfig] with overrides applied
     */
    fun resolveLocaleConfig(
        pkg: String,
        config: ConfigBridge.ConfigPayload
    ): ConfigBridge.LocaleMaskConfig {
        val globalLocale = config.locale
        val overrides = getAllLocaleOverrides(pkg, config)

        if (overrides.isEmpty()) return globalLocale

        return globalLocale.copy(
            timezoneId = overrides["timezoneId"] ?: globalLocale.timezoneId,
            language = overrides["language"] ?: globalLocale.language,
            country = overrides["country"] ?: globalLocale.country,
            timeFormat = overrides["timeFormat"] ?: globalLocale.timeFormat,
        )
    }

    // ========================================================================
    // Internal — JSON Override Parsing
    // ========================================================================

    /**
     * Parse the deviceOverrideJson and extract a specific field value.
     *
     * @param perApp the per-app config containing the override JSON
     * @param fieldName the field name to look up
     * @return the override value, or null if not present or JSON is invalid
     */
    private fun getDeviceOverride(perApp: ConfigBridge.PerAppConfig, fieldName: String): String? {
        if (perApp.deviceOverrideJson.isEmpty()) return null
        val overrides = parseOverrideJson(perApp.deviceOverrideJson)
        return overrides[fieldName]
    }

    /**
     * Parse the localeOverrideJson and extract a specific field value.
     *
     * @param perApp the per-app config containing the override JSON
     * @param fieldName the field name to look up
     * @return the override value, or null if not present or JSON is invalid
     */
    private fun getLocaleOverride(perApp: ConfigBridge.PerAppConfig, fieldName: String): String? {
        if (perApp.localeOverrideJson.isEmpty()) return null
        val overrides = parseOverrideJson(perApp.localeOverrideJson)
        return overrides[fieldName]
    }

    /**
     * Parse a JSON string into a flat key-value map.
     *
     * Expected format: `{"key1": "value1", "key2": "value2", ...}`
     * Only top-level string values are extracted. Nested objects/arrays are ignored.
     *
     * @param jsonString the JSON string to parse
     * @return map of key → value pairs, empty map on parse failure
     */
    private fun parseOverrideJson(jsonString: String): Map<String, String> {
        if (jsonString.isEmpty() || jsonString == "{}") return emptyMap()

        return try {
            val jsonElement = json.parseToJsonElement(jsonString)
            val jsonObject = jsonElement.jsonObject
            val result = mutableMapOf<String, String>()

            for ((key, value) in jsonObject) {
                // Only extract primitive string values (skip nested objects/arrays)
                try {
                    val strValue = value.jsonPrimitive.content
                    if (strValue.isNotEmpty()) {
                        result[key] = strValue
                    }
                } catch (_: Exception) {
                    // Skip non-primitive values (arrays, objects, null)
                }
            }

            result
        } catch (e: Exception) {
            log("parseOverrideJson: Failed to parse JSON: ${e.message}")
            emptyMap()
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }
}
