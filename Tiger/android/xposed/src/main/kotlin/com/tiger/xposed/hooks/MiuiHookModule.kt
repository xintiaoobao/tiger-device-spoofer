package com.tiger.xposed.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * MIUI/HyperOS Specific Hook Module — targets Xiaomi system packages.
 *
 * This Xposed hook module intercepts device identification and system property
 * queries within MIUI-specific system packages that perform additional device
 * fingerprinting beyond AOSP. It ensures the spoofed identity is consistent
 * across all Xiaomi system components.
 *
 * ## Conditional Activation
 *
 * The module only activates when:
 * 1. The device is running MIUI or HyperOS (detected via system properties)
 * 2. The loaded package is one of the known MIUI system packages
 *
 * On non-MIUI ROMs, all hooks are skipped silently without errors or
 * performance impact (single property check at install time).
 *
 * ## Hooked Packages
 *
 * - `com.miui.securitycenter` — Intercepts DeviceIdManager.getDeviceId()
 *   to return a spoofed device ID consistent with the active Profile.
 * - `com.miui.core` — Intercepts SystemProperties.get() for MIUI-specific
 *   properties (ro.miui.*, persist.sys.miui.*, ro.mi.os.*) to return values
 *   consistent with the spoofed device model.
 * - `com.xiaomi.xmsf` — Intercepts XMPushService.getRegId() to return a
 *   spoofed push registration ID or suppress it for non-Xiaomi profiles.
 *
 * ## Profile Brand Logic
 *
 * - **Xiaomi/Redmi/POCO profile**: Derives consistent MIUI-specific identifiers
 *   (MIUI device ID, MIUI version, HyperOS version, XMSF reg ID) from the
 *   Profile's unique fields (profileId, brand, model, serial) using SHA-256.
 * - **Non-Xiaomi profile**: Suppresses all MIUI identifiers (returns empty
 *   string or null) to avoid inconsistency between AOSP-level and MIUI-level
 *   device information.
 *
 * Requirements: 11.1, 11.2, 11.3, 11.6
 */
object MiuiHookModule {

    private const val TAG = "Tiger.MiuiHook"

    // ========================================================================
    // MIUI Package Scope
    // ========================================================================

    /**
     * Set of MIUI-specific system packages that this module hooks.
     * Used for fast membership check in [install].
     */
    val MIUI_PACKAGES: Set<String> = setOf(
        "com.miui.securitycenter",
        "com.miui.core",
        "com.xiaomi.xmsf",
    )

    /**
     * Brands considered as Xiaomi-family for MIUI identifier derivation.
     * When the active Profile specifies one of these brands, MIUI-specific
     * identifiers are derived from the Profile seed. Otherwise, they are suppressed.
     */
    private val XIAOMI_BRANDS: Set<String> = setOf(
        "xiaomi", "redmi", "poco",
    )

    // ========================================================================
    // MIUI Detection
    // ========================================================================

    /**
     * Detect whether the device is running MIUI or HyperOS.
     *
     * Checks two system properties:
     * - `ro.miui.ui.version.name` — present on MIUI ROMs (e.g., "V14", "V15")
     * - `ro.mi.os.version.name` — present on HyperOS ROMs (e.g., "OS1.0")
     *
     * If either property is non-empty, the device is considered a MIUI/HyperOS device.
     *
     * This method uses reflection to call SystemProperties.get() since the class
     * is hidden from the public SDK but available at runtime in all Android processes.
     *
     * @return true if the device is running MIUI or HyperOS, false otherwise
     */
    fun isMiuiDevice(): Boolean {
        return try {
            val sysPropClass = Class.forName("android.os.SystemProperties")
            val getMethod = sysPropClass.getMethod("get", String::class.java, String::class.java)

            val miuiVersion = getMethod.invoke(null, "ro.miui.ui.version.name", "") as? String
            val hyperOsVersion = getMethod.invoke(null, "ro.mi.os.version.name", "") as? String

            !miuiVersion.isNullOrEmpty() || !hyperOsVersion.isNullOrEmpty()
        } catch (e: Throwable) {
            // If we can't read system properties, assume non-MIUI
            logError("isMiuiDevice: Failed to read system properties", e)
            false
        }
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install MIUI-specific hooks for the target package.
     *
     * This method performs conditional activation:
     * 1. Checks if the device is running MIUI/HyperOS — skips silently if not
     * 2. Checks if the loaded package is a known MIUI package — skips if not
     * 3. Determines if the active Profile is a Xiaomi-family brand
     * 4. Installs package-specific hooks with appropriate derivation/suppression logic
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Gate 1: Only activate on MIUI/HyperOS devices
        if (!isMiuiDevice()) {
            // Silent skip — no log spam on non-MIUI devices
            return
        }

        // Gate 2: Only hook known MIUI packages
        if (lpparam.packageName !in MIUI_PACKAGES) {
            return
        }

        // Determine if the active profile is a Xiaomi-family brand
        val isXiaomiProfile = config.device.brand.lowercase() in XIAOMI_BRANDS

        // Route to package-specific hook installation
        when (lpparam.packageName) {
            "com.miui.securitycenter" -> hookSecurityCenter(lpparam, config, isXiaomiProfile)
            "com.miui.core" -> hookMiuiCore(lpparam, config, isXiaomiProfile)
            "com.xiaomi.xmsf" -> hookXmsf(lpparam, config, isXiaomiProfile)
        }

        log("install: MIUI hooks installed for ${lpparam.packageName} " +
            "(xiaomiProfile=$isXiaomiProfile)")
    }

    // ========================================================================
    // com.miui.securitycenter — DeviceIdManager Hook
    // ========================================================================

    /**
     * Hook device identification queries in MIUI SecurityCenter.
     *
     * SecurityCenter uses DeviceIdManager.getDeviceId() to obtain a MIUI-specific
     * device identifier used for security features, app permissions, and analytics.
     *
     * - Xiaomi profile: returns a derived MIUI device ID (32-char hex from HMAC-SHA256)
     * - Non-Xiaomi profile: returns empty string to suppress MIUI identifiers
     *
     * Requirement: 11.1
     */
    private fun hookSecurityCenter(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        isXiaomiProfile: Boolean
    ) {
        // Hook DeviceIdManager.getDeviceId()
        try {
            val targetClass = XposedHelpers.findClass(
                "com.miui.securitycenter.device.DeviceIdManager",
                lpparam.classLoader
            )

            XposedHelpers.findAndHookMethod(
                targetClass,
                "getDeviceId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MiuiHook.SecurityCenter.getDeviceId"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (isXiaomiProfile) {
                            param.result = deriveMiuiDeviceId(config)
                        } else {
                            // Non-Xiaomi profile: suppress MIUI identifiers
                            param.result = ""
                        }
                    }
                })
            )

            log("hookSecurityCenter: DeviceIdManager.getDeviceId() hooked")
        } catch (e: XposedHelpers.ClassNotFoundError) {
            // Class doesn't exist in this version of SecurityCenter — skip silently
            log("hookSecurityCenter: DeviceIdManager class not found, skipping")
        } catch (e: NoSuchMethodError) {
            // Method signature changed — skip silently
            log("hookSecurityCenter: getDeviceId() method not found, skipping")
        } catch (e: Throwable) {
            logError("hookSecurityCenter: Failed to hook DeviceIdManager", e)
        }
    }

    // ========================================================================
    // com.miui.core — SystemProperties Hook for MIUI Props
    // ========================================================================

    /**
     * Hook SystemProperties.get() within com.miui.core to intercept MIUI-specific
     * property reads.
     *
     * MIUI Core reads various MIUI/HyperOS system properties for version detection,
     * feature gating, and device identification. We intercept these to return values
     * consistent with the spoofed device model.
     *
     * Intercepted properties:
     * - `ro.miui.ui.version.name` — MIUI version name (e.g., "V14", "V15")
     * - `ro.miui.ui.version.code` — MIUI version code (e.g., "14")
     * - `ro.mi.os.version.name` — HyperOS version (e.g., "OS1.0", "OS2.0")
     * - `persist.sys.miui.optimization` — MIUI optimization flag
     * - `ro.miui.internal.storage` — Internal storage path
     *
     * - Xiaomi profile: returns derived MIUI version strings
     * - Non-Xiaomi profile: returns empty string to suppress MIUI identity
     *
     * Requirement: 11.2
     */
    private fun hookMiuiCore(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        isXiaomiProfile: Boolean
    ) {
        try {
            val sysPropClass = XposedHelpers.findClass(
                "android.os.SystemProperties",
                lpparam.classLoader
            )

            // Build the MIUI property map based on profile brand
            val miuiPropertyMap = buildMiuiPropertyMap(config, isXiaomiProfile)

            // Hook get(String) -> String
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MiuiHook.Core.SystemProperties.get(key)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        miuiPropertyMap[key]?.let { value ->
                            param.result = value
                        }
                    }
                })
            )

            // Hook get(String, String) -> String (with default value)
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MiuiHook.Core.SystemProperties.get(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        miuiPropertyMap[key]?.let { value ->
                            param.result = value
                        }
                    }
                })
            )

            log("hookMiuiCore: SystemProperties hooks installed for ${miuiPropertyMap.size} MIUI props")
        } catch (e: Throwable) {
            logError("hookMiuiCore: Failed to hook SystemProperties", e)
        }
    }

    /**
     * Build the MIUI-specific property map based on profile brand.
     *
     * For Xiaomi profiles: returns derived MIUI version strings consistent
     * with the spoofed device model.
     * For non-Xiaomi profiles: returns empty strings to suppress all MIUI
     * identifiers and avoid inconsistency.
     */
    private fun buildMiuiPropertyMap(
        config: ConfigBridge.ConfigPayload,
        isXiaomiProfile: Boolean
    ): Map<String, String> {
        if (!isXiaomiProfile) {
            // Suppress all MIUI properties for non-Xiaomi profiles
            return mapOf(
                "ro.miui.ui.version.name" to "",
                "ro.miui.ui.version.code" to "",
                "ro.mi.os.version.name" to "",
                "persist.sys.miui.optimization" to "",
                "ro.miui.internal.storage" to "",
            )
        }

        // Xiaomi profile: derive consistent MIUI version strings
        // Use the device config's SDK level to determine appropriate MIUI/HyperOS version
        val sdkInt = config.device.sdkInt
        val miuiVersion = deriveMiuiVersionFromSdk(sdkInt)
        val hyperOsVersion = deriveHyperOsVersionFromSdk(sdkInt)

        return mapOf(
            "ro.miui.ui.version.name" to miuiVersion,
            "ro.miui.ui.version.code" to miuiVersion.removePrefix("V"),
            "ro.mi.os.version.name" to hyperOsVersion,
            "persist.sys.miui.optimization" to "true",
            "ro.miui.internal.storage" to "/data/user/0",
        )
    }

    // ========================================================================
    // com.xiaomi.xmsf — XMPushService Hook
    // ========================================================================

    /**
     * Hook Xiaomi Service Framework (XMSF) push notification device registration.
     *
     * XMSF uses XMPushService.getRegId() to obtain a device-specific push
     * registration ID used for Xiaomi's push notification service (MiPush).
     * This ID can be used for cross-app tracking.
     *
     * - Xiaomi profile: returns a derived registration ID (consistent with Profile seed)
     * - Non-Xiaomi profile: returns null to suppress push registration
     *
     * Requirement: 11.3
     */
    private fun hookXmsf(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        isXiaomiProfile: Boolean
    ) {
        try {
            val targetClass = XposedHelpers.findClass(
                "com.xiaomi.xmsf.push.service.XMPushService",
                lpparam.classLoader
            )

            XposedHelpers.findAndHookMethod(
                targetClass,
                "getRegId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MiuiHook.Xmsf.getRegId"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (isXiaomiProfile) {
                            param.result = deriveXmsfRegId(config)
                        } else {
                            // Non-Xiaomi profile: suppress push registration
                            param.result = null
                        }
                    }
                })
            )

            log("hookXmsf: XMPushService.getRegId() hooked")
        } catch (e: XposedHelpers.ClassNotFoundError) {
            // XMSF class not found — may be a different version or not installed
            log("hookXmsf: XMPushService class not found, skipping")
        } catch (e: NoSuchMethodError) {
            // Method signature changed
            log("hookXmsf: getRegId() method not found, skipping")
        } catch (e: Throwable) {
            logError("hookXmsf: Failed to hook XMPushService", e)
        }
    }

    // ========================================================================
    // Identifier Derivation
    // ========================================================================

    /**
     * Derive a MIUI device ID from the active Profile's device config.
     *
     * Uses a deterministic derivation: SHA-256 hash of (profileId + brand + model + serial +
     * "miui_device_id") truncated to 32 hex characters. This ensures the same Profile always
     * produces the same MIUI device ID, and different profiles produce different IDs even if
     * they share the same device model.
     *
     * The profileId is included to guarantee uniqueness across profiles that might share
     * identical device fields (e.g., two profiles spoofing the same Xiaomi model).
     *
     * @param config the active profile configuration
     * @return 32-character hex string representing the MIUI device ID
     */
    private fun deriveMiuiDeviceId(config: ConfigBridge.ConfigPayload): String {
        val seed = "${config.profileId}:${config.device.brand}:${config.device.model}:" +
            "${config.device.serial}:miui_device_id"
        return sha256Hex(seed).take(32)
    }

    /**
     * Derive an XMSF push registration ID from the active Profile.
     *
     * The registration ID format mimics Xiaomi's MiPush reg ID format:
     * a base64-like alphanumeric string of ~22 characters. Derived deterministically
     * from the profile's unique fields to ensure consistency across hook reloads.
     *
     * @param config the active profile configuration
     * @return derived push registration ID string
     */
    private fun deriveXmsfRegId(config: ConfigBridge.ConfigPayload): String {
        val seed = "${config.profileId}:${config.device.brand}:${config.device.model}:" +
            "${config.device.serial}:xmsf_reg_id"
        // Take first 22 chars of hex hash to approximate MiPush reg ID length
        return sha256Hex(seed).take(22)
    }

    /**
     * Determine appropriate MIUI version string based on SDK level.
     *
     * MIUI version mapping (approximate):
     * - SDK 30 (Android 11) → V12.5
     * - SDK 31 (Android 12) → V13
     * - SDK 33 (Android 13) → V14
     * - SDK 34 (Android 14) → V15
     * - SDK 35+ (Android 15+) → V16
     */
    private fun deriveMiuiVersionFromSdk(sdkInt: Int): String {
        return when {
            sdkInt >= 35 -> "V16"
            sdkInt >= 34 -> "V15"
            sdkInt >= 33 -> "V14"
            sdkInt >= 31 -> "V13"
            sdkInt >= 30 -> "V12.5"
            else -> "V12"
        }
    }

    /**
     * Determine appropriate HyperOS version string based on SDK level.
     *
     * HyperOS was introduced with Android 14 (SDK 34). For older SDK levels,
     * return empty string (device would be running MIUI, not HyperOS).
     *
     * - SDK 34 (Android 14) → OS1.0
     * - SDK 35+ (Android 15+) → OS2.0
     */
    private fun deriveHyperOsVersionFromSdk(sdkInt: Int): String {
        return when {
            sdkInt >= 35 -> "OS2.0"
            sdkInt >= 34 -> "OS1.0"
            else -> "" // Pre-HyperOS: MIUI only
        }
    }

    // ========================================================================
    // Crypto Utility
    // ========================================================================

    /**
     * Compute SHA-256 hash of a string and return as lowercase hex.
     * Used for deterministic identifier derivation from Profile data.
     */
    private fun sha256Hex(input: String): String {
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val hashBytes = digest.digest(input.toByteArray(Charsets.UTF_8))
            hashBytes.joinToString("") { "%02x".format(it) }
        } catch (e: Throwable) {
            // Fallback: use hashCode if MessageDigest is unavailable (shouldn't happen)
            logError("sha256Hex: MessageDigest unavailable", e)
            input.hashCode().toUInt().toString(16).padStart(32, '0')
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, throwable: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message")
        XposedBridge.log(throwable)
    }
}
