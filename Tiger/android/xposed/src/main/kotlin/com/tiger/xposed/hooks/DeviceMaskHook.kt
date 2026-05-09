package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.net.Uri
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.DeviceMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Device hardware identifier spoofing hooks.
 *
 * This hook module covers ALL device identity surfaces that target apps
 * can use to fingerprint the device:
 *
 * 1. **Build.* static fields** — 30+ fields including VERSION sub-fields
 * 2. **SystemProperties.get()** — ro.build.*, ro.product.*, ro.hardware.*, etc.
 * 3. **Settings.Secure.getString()** — ANDROID_ID
 * 4. **TelephonyManager** — getImei(), getDeviceId(), getMeid() for all slots
 * 5. **Network interfaces** — NetworkInterface.getHardwareAddress(), WifiInfo.getMacAddress(),
 *    BluetoothAdapter.getAddress()
 * 6. **MediaDrm** — getPropertyByteArray("deviceUniqueId") for Widevine DRM ID
 * 7. **GSF Content Provider** — Google Services Framework ID
 * 8. **Build.getSerial()** — API 26+ serial access
 *
 * All spoofed values come from the active Profile via [ConfigBridge.ConfigPayload].
 *
 * Requirements: 2.1, 2.2, 2.3, 2.4, 2.5, 2.6, 2.7, 2.9
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object DeviceMaskHook {

    private const val TAG = "Tiger.DeviceMask"

    /**
     * Install all device identity hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing all spoof values
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val deviceConfig = config.device

        // Skip if device config is essentially empty (no spoofing configured)
        if (deviceConfig.brand.isEmpty() && deviceConfig.model.isEmpty()) {
            log("install: No device config for ${lpparam.packageName}, skipping")
            return
        }

        // 1. Set Build.* static fields directly (most efficient — no hook overhead)
        setBuildFields(lpparam.classLoader, deviceConfig)

        // 2. Hook SystemProperties.get() for dynamic property queries
        hookSystemProperties(lpparam.classLoader, deviceConfig)

        // 3. Hook Settings.Secure.getString() for ANDROID_ID
        hookSettingsSecure(lpparam.classLoader, deviceConfig)

        // 4. Hook TelephonyManager for IMEI/DeviceId/MEID
        hookTelephonyManager(lpparam.classLoader, deviceConfig)

        // 5. Hook network interface MAC addresses
        hookNetworkInterfaces(lpparam.classLoader, deviceConfig)

        // 6. Hook MediaDrm for Widevine DRM device ID
        hookMediaDrm(lpparam.classLoader, deviceConfig)

        // 7. Hook GSF content provider query for GSF ID
        hookGsfProvider(lpparam.classLoader, deviceConfig)

        // 8. Hook Build.getSerial() (API 26+)
        hookBuildGetSerial(lpparam.classLoader, deviceConfig)

        log("install: All device hooks installed for ${lpparam.packageName}")
    }


    // ========================================================================
    // 1. Build.* Static Field Injection
    // ========================================================================

    /**
     * Directly set Build.* and Build.VERSION.* static fields via reflection.
     *
     * This is the most efficient approach — no per-call hook overhead.
     * Fields are set once at process start and remain for the process lifetime.
     * We remove the `final` modifier to allow writing to final static fields.
     */
    private fun setBuildFields(classLoader: ClassLoader, config: DeviceMaskConfig) {
        try {
            val buildClass = XposedHelpers.findClass("android.os.Build", classLoader)
            val versionClass = XposedHelpers.findClass("android.os.Build\$VERSION", classLoader)

            // Build.* top-level fields
            setFieldIfNotEmpty(buildClass, "BRAND", config.brand)
            setFieldIfNotEmpty(buildClass, "MODEL", config.model)
            setFieldIfNotEmpty(buildClass, "MANUFACTURER", config.manufacturer)
            setFieldIfNotEmpty(buildClass, "PRODUCT", config.product)
            setFieldIfNotEmpty(buildClass, "DEVICE", config.device)
            setFieldIfNotEmpty(buildClass, "HARDWARE", config.hardware)
            setFieldIfNotEmpty(buildClass, "BOARD", config.board)
            setFieldIfNotEmpty(buildClass, "DISPLAY", config.display)
            setFieldIfNotEmpty(buildClass, "FINGERPRINT", config.fingerprint)
            setFieldIfNotEmpty(buildClass, "SERIAL", config.serial)
            setFieldIfNotEmpty(buildClass, "HOST", config.host)
            setFieldIfNotEmpty(buildClass, "ID", config.buildId)
            setFieldIfNotEmpty(buildClass, "TAGS", config.tags)
            setFieldIfNotEmpty(buildClass, "TYPE", config.type)
            if (config.time > 0L) {
                setStaticField(buildClass, "TIME", config.time)
            }
            setFieldIfNotEmpty(buildClass, "BOOTLOADER", config.bootloader)
            setFieldIfNotEmpty(buildClass, "RADIO", config.radio)
            setFieldIfNotEmpty(buildClass, "USER", config.user)

            // CPU_ABI fields (deprecated but still queried by many apps)
            setFieldIfNotEmpty(buildClass, "CPU_ABI", config.cpuAbi)
            setFieldIfNotEmpty(buildClass, "CPU_ABI2", config.cpuAbi2)

            // SUPPORTED_ABIS (String array)
            if (config.supportedAbis.isNotEmpty()) {
                setStaticField(buildClass, "SUPPORTED_ABIS", config.supportedAbis.toTypedArray())
            }
            if (config.supported32BitAbis.isNotEmpty()) {
                setStaticField(buildClass, "SUPPORTED_32_BIT_ABIS", config.supported32BitAbis.toTypedArray())
            }
            if (config.supported64BitAbis.isNotEmpty()) {
                setStaticField(buildClass, "SUPPORTED_64_BIT_ABIS", config.supported64BitAbis.toTypedArray())
            }

            // Build.VERSION.* fields
            if (config.sdkInt > 0) {
                setStaticField(versionClass, "SDK_INT", config.sdkInt)
                // Also set the deprecated SDK string for legacy apps
                setStaticField(versionClass, "SDK", config.sdkInt.toString())
            }
            setFieldIfNotEmpty(versionClass, "RELEASE", config.versionRelease)
            setFieldIfNotEmpty(versionClass, "SECURITY_PATCH", config.securityPatch)
            setFieldIfNotEmpty(versionClass, "INCREMENTAL", config.versionIncremental)
            setFieldIfNotEmpty(versionClass, "CODENAME", config.codename)
            setFieldIfNotEmpty(versionClass, "BASE_OS", config.baseOs)

            log("setBuildFields: All Build.* fields set successfully")
        } catch (e: Throwable) {
            logError("setBuildFields: Failed to set Build fields", e)
        }
    }

    /**
     * Set a static String field only if the config value is non-empty.
     * Removes the `final` modifier to allow writing.
     */
    private fun setFieldIfNotEmpty(clazz: Class<*>, fieldName: String, value: String) {
        if (value.isEmpty()) return
        setStaticField(clazz, fieldName, value)
    }

    /**
     * Set a static field value via reflection, removing the `final` modifier.
     */
    private fun setStaticField(clazz: Class<*>, fieldName: String, value: Any) {
        try {
            val field = clazz.getDeclaredField(fieldName)
            field.isAccessible = true

            // Remove final modifier
            val modifiersField = Field::class.java.getDeclaredField("accessFlags")
            modifiersField.isAccessible = true
            modifiersField.setInt(field, field.modifiers and Modifier.FINAL.inv())

            field.set(null, value)
        } catch (e: NoSuchFieldException) {
            // Field doesn't exist on this API level — silently skip
        } catch (e: Throwable) {
            logError("setStaticField: Failed to set $fieldName", e)
        }
    }


    // ========================================================================
    // 2. SystemProperties.get() Hook
    // ========================================================================

    /**
     * Hook android.os.SystemProperties.get() to intercept property queries.
     *
     * Many apps and libraries query system properties directly instead of
     * reading Build.* fields. We intercept these calls and return spoofed
     * values for all device-related property prefixes:
     * - ro.build.* / ro.product.* / ro.hardware.* / ro.bootloader.*
     * - ro.boot.* / persist.sys.* / gsm.* / ril.* / net.* / ro.serialno
     */
    private fun hookSystemProperties(classLoader: ClassLoader, config: DeviceMaskConfig) {
        try {
            val sysPropClass = XposedHelpers.findClass(
                "android.os.SystemProperties", classLoader
            )

            // Build the property map from config
            val propertyMap = buildPropertyMap(config)

            // Hook get(String) -> String
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.get(key)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveSpoofedProperty(key, propertyMap)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )

            // Hook get(String, String) -> String (with default value)
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.get(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveSpoofedProperty(key, propertyMap)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )

            // Hook getInt(String, int) -> int (for numeric properties like SDK_INT)
            XposedHelpers.findAndHookMethod(
                sysPropClass, "getInt", String::class.java, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.getInt(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveSpoofedProperty(key, propertyMap)
                        if (spoofed != null) {
                            val intVal = spoofed.toIntOrNull()
                            if (intVal != null) {
                                param.result = intVal
                            }
                        }
                    }
                })
            )

            // Hook getLong(String, long) -> long (for TIME-like properties)
            XposedHelpers.findAndHookMethod(
                sysPropClass, "getLong", String::class.java, Long::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.getLong(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveSpoofedProperty(key, propertyMap)
                        if (spoofed != null) {
                            val longVal = spoofed.toLongOrNull()
                            if (longVal != null) {
                                param.result = longVal
                            }
                        }
                    }
                })
            )

            log("hookSystemProperties: SystemProperties hooks installed")
        } catch (e: Throwable) {
            logError("hookSystemProperties: Failed", e)
        }
    }

    /**
     * Build a map of system property keys to spoofed values from the device config.
     *
     * This covers all property prefixes specified in Requirement 2.2:
     * ro.build.*, ro.product.*, ro.hardware.*, ro.bootloader.*, ro.boot.*,
     * persist.sys.*, gsm.*, ril.*, net.*, ro.serialno
     */
    private fun buildPropertyMap(config: DeviceMaskConfig): Map<String, String> {
        val map = mutableMapOf<String, String>()

        // ro.build.* properties
        map.putIfNotEmpty("ro.build.display.id", config.display)
        map.putIfNotEmpty("ro.build.version.incremental", config.versionIncremental)
        map.putIfNotEmpty("ro.build.version.sdk", config.sdkInt.toString())
        map.putIfNotEmpty("ro.build.version.release", config.versionRelease)
        map.putIfNotEmpty("ro.build.version.security_patch", config.securityPatch)
        map.putIfNotEmpty("ro.build.version.codename", config.codename)
        map.putIfNotEmpty("ro.build.version.base_os", config.baseOs)
        map.putIfNotEmpty("ro.build.type", config.type)
        map.putIfNotEmpty("ro.build.user", config.user)
        map.putIfNotEmpty("ro.build.host", config.host)
        map.putIfNotEmpty("ro.build.tags", config.tags)
        map.putIfNotEmpty("ro.build.fingerprint", config.fingerprint)
        map.putIfNotEmpty("ro.build.id", config.buildId)
        map.putIfNotEmpty("ro.build.product", config.product)
        map.putIfNotEmpty("ro.build.description", buildDescription(config))
        map.putIfNotEmpty("ro.build.flavor", "${config.product}-${config.type}")

        // ro.product.* properties
        map.putIfNotEmpty("ro.product.model", config.model)
        map.putIfNotEmpty("ro.product.brand", config.brand)
        map.putIfNotEmpty("ro.product.name", config.product)
        map.putIfNotEmpty("ro.product.device", config.device)
        map.putIfNotEmpty("ro.product.board", config.board)
        map.putIfNotEmpty("ro.product.manufacturer", config.manufacturer)
        // Vendor/system/odm/product partition variants (Android 10+)
        map.putIfNotEmpty("ro.product.vendor.model", config.model)
        map.putIfNotEmpty("ro.product.vendor.brand", config.brand)
        map.putIfNotEmpty("ro.product.vendor.name", config.product)
        map.putIfNotEmpty("ro.product.vendor.device", config.device)
        map.putIfNotEmpty("ro.product.vendor.manufacturer", config.manufacturer)
        map.putIfNotEmpty("ro.product.system.model", config.model)
        map.putIfNotEmpty("ro.product.system.brand", config.brand)
        map.putIfNotEmpty("ro.product.system.name", config.product)
        map.putIfNotEmpty("ro.product.system.device", config.device)
        map.putIfNotEmpty("ro.product.system.manufacturer", config.manufacturer)
        map.putIfNotEmpty("ro.product.odm.model", config.model)
        map.putIfNotEmpty("ro.product.odm.brand", config.brand)
        map.putIfNotEmpty("ro.product.odm.name", config.product)
        map.putIfNotEmpty("ro.product.odm.device", config.device)
        map.putIfNotEmpty("ro.product.odm.manufacturer", config.manufacturer)

        // ro.hardware.* properties
        map.putIfNotEmpty("ro.hardware", config.hardware)
        map.putIfNotEmpty("ro.hardware.chipname", config.hardware)

        // ro.bootloader.* / ro.boot.* properties
        map.putIfNotEmpty("ro.bootloader", config.bootloader)
        map.putIfNotEmpty("ro.boot.hardware", config.hardware)
        map.putIfNotEmpty("ro.boot.serialno", config.serial)

        // persist.sys.* properties (timezone, language, etc. handled by LocaleOverrideHook)
        // We only handle device-related persist.sys.* here
        map.putIfNotEmpty("persist.sys.dalvik.vm.lib.2", "libart.so")

        // gsm.* properties (operator info — handled more fully by SimMaskHook)
        // Basic device-level gsm properties
        map.putIfNotEmpty("gsm.version.baseband", config.radio)

        // ril.* properties (radio interface layer)
        map.putIfNotEmpty("ril.serialnumber", config.serial)

        // net.* properties (network interface)
        map.putIfNotEmpty("net.hostname", config.host)

        // ro.serialno — the classic serial number property
        map.putIfNotEmpty("ro.serialno", config.serial)
        map.putIfNotEmpty("ro.boot.serialno", config.serial)
        map.putIfNotEmpty("sys.serialnumber", config.serial)

        // Additional commonly queried properties
        map.putIfNotEmpty("ro.board.platform", config.hardware)
        map.putIfNotEmpty("ro.mediatek.platform", config.hardware)
        map.putIfNotEmpty("ro.chipname", config.hardware)

        return map
    }

    /**
     * Build the ro.build.description string from config fields.
     * Format: "{product}-{type} {release} {id} {incremental} {tags}"
     */
    private fun buildDescription(config: DeviceMaskConfig): String {
        if (config.product.isEmpty()) return ""
        return "${config.product}-${config.type} ${config.versionRelease} " +
            "${config.buildId} ${config.versionIncremental} ${config.tags}"
    }

    /**
     * Resolve a spoofed property value for the given key.
     * Returns null if the key is not in our spoof map (let original value through).
     */
    private fun resolveSpoofedProperty(key: String, propertyMap: Map<String, String>): String? {
        // Direct match first
        propertyMap[key]?.let { return it }

        // Prefix-based matching for dynamic keys we haven't explicitly mapped
        // This catches vendor-specific variants like ro.vendor.build.fingerprint
        if (key.contains("fingerprint", ignoreCase = true)) {
            val fp = propertyMap["ro.build.fingerprint"]
            if (!fp.isNullOrEmpty()) return fp
        }

        return null
    }

    /**
     * Extension function: put value into map only if it's not empty.
     */
    private fun MutableMap<String, String>.putIfNotEmpty(key: String, value: String) {
        if (value.isNotEmpty()) {
            this[key] = value
        }
    }


    // ========================================================================
    // 3. Settings.Secure.getString() Hook — ANDROID_ID
    // ========================================================================

    /**
     * Hook Settings.Secure.getString() to intercept ANDROID_ID queries.
     *
     * ANDROID_ID is a 16-character hex string unique per app signing key + user.
     * Many apps use it as a device identifier. We return the Profile's spoofed value.
     */
    private fun hookSettingsSecure(classLoader: ClassLoader, config: DeviceMaskConfig) {
        if (config.androidId.isEmpty()) return

        try {
            val settingsSecureClass = XposedHelpers.findClass(
                "android.provider.Settings\$Secure", classLoader
            )

            // Hook getString(ContentResolver, String) -> String
            XposedHelpers.findAndHookMethod(
                settingsSecureClass, "getString",
                "android.content.ContentResolver", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Settings.Secure.getString"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val name = param.args[1] as? String ?: return
                        if (name == "android_id") {
                            param.result = config.androidId
                        }
                    }
                })
            )

            // Also hook getStringForUser (used internally on some ROMs)
            try {
                XposedHelpers.findAndHookMethod(
                    settingsSecureClass, "getStringForUser",
                    "android.content.ContentResolver", String::class.java,
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Settings.Secure.getStringForUser"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val name = param.args[1] as? String ?: return
                            if (name == "android_id") {
                                param.result = config.androidId
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // getStringForUser may not exist on all API levels — safe to ignore
            }

            log("hookSettingsSecure: ANDROID_ID hook installed")
        } catch (e: Throwable) {
            logError("hookSettingsSecure: Failed", e)
        }
    }

    // ========================================================================
    // 4. TelephonyManager Hooks — IMEI / DeviceId / MEID
    // ========================================================================

    /**
     * Hook TelephonyManager methods that return device identifiers.
     *
     * Covers:
     * - getImei() / getImei(int slot)
     * - getDeviceId() / getDeviceId(int slot)
     * - getMeid() / getMeid(int slot)
     *
     * For dual-SIM devices, slot 0 returns imei, slot 1 returns imei2.
     */
    private fun hookTelephonyManager(classLoader: ClassLoader, config: DeviceMaskConfig) {
        if (config.imei.isEmpty() && config.meid.isEmpty()) return

        try {
            val tmClass = XposedHelpers.findClass(
                "android.telephony.TelephonyManager", classLoader
            )

            // --- getImei() ---
            if (config.imei.isNotEmpty()) {
                // getImei() — no slot parameter, returns slot 0
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getImei",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getImei()"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = config.imei
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }

                // getImei(int slotIndex)
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getImei", Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getImei(slot)"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val slot = param.args[0] as? Int ?: 0
                                param.result = if (slot == 0) config.imei
                                else config.imei2.ifEmpty { config.imei }
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }
            }

            // --- getDeviceId() ---
            if (config.imei.isNotEmpty()) {
                // getDeviceId() — deprecated but still widely used
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getDeviceId",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getDeviceId()"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = config.imei
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }

                // getDeviceId(int slotIndex)
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getDeviceId", Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getDeviceId(slot)"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val slot = param.args[0] as? Int ?: 0
                                param.result = if (slot == 0) config.imei
                                else config.imei2.ifEmpty { config.imei }
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }
            }

            // --- getMeid() ---
            if (config.meid.isNotEmpty()) {
                // getMeid() — no slot parameter
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getMeid",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getMeid()"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = config.meid
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }

                // getMeid(int slotIndex)
                try {
                    XposedHelpers.findAndHookMethod(
                        tmClass, "getMeid", Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "TelephonyManager.getMeid(slot)"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // MEID is typically only for slot 0 (CDMA)
                                param.result = config.meid
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }
            }

            log("hookTelephonyManager: IMEI/MEID hooks installed")
        } catch (e: Throwable) {
            logError("hookTelephonyManager: Failed", e)
        }
    }


    // ========================================================================
    // 5. Network Interface MAC Address Hooks
    // ========================================================================

    /**
     * Hook all MAC address retrieval methods:
     * - NetworkInterface.getHardwareAddress() — returns byte[6]
     * - WifiInfo.getMacAddress() — returns "XX:XX:XX:XX:XX:XX"
     * - BluetoothAdapter.getAddress() — returns "XX:XX:XX:XX:XX:XX"
     */
    private fun hookNetworkInterfaces(classLoader: ClassLoader, config: DeviceMaskConfig) {
        // --- NetworkInterface.getHardwareAddress() ---
        if (config.macWifi.isNotEmpty()) {
            try {
                val niClass = XposedHelpers.findClass(
                    "java.net.NetworkInterface", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    niClass, "getHardwareAddress",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "NetworkInterface.getHardwareAddress"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Determine which interface this is
                            val ni = param.thisObject
                            val name = try {
                                XposedHelpers.callMethod(ni, "getName") as? String
                            } catch (_: Throwable) { null }

                            val macStr = when {
                                name == null -> config.macWifi
                                name.startsWith("wlan") -> config.macWifi
                                name.startsWith("eth") -> config.macEth.ifEmpty { config.macWifi }
                                name.startsWith("bt") || name.startsWith("bnep") ->
                                    config.macBluetooth.ifEmpty { config.macWifi }
                                else -> return // Don't spoof unknown interfaces (e.g., lo)
                            }

                            if (macStr.isNotEmpty()) {
                                param.result = macStringToBytes(macStr)
                            }
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookNetworkInterfaces: NetworkInterface hook failed", e)
            }
        }

        // --- WifiInfo.getMacAddress() ---
        if (config.macWifi.isNotEmpty()) {
            try {
                val wifiInfoClass = XposedHelpers.findClass(
                    "android.net.wifi.WifiInfo", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    wifiInfoClass, "getMacAddress",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "WifiInfo.getMacAddress"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = config.macWifi
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookNetworkInterfaces: WifiInfo hook failed", e)
            }
        }

        // --- BluetoothAdapter.getAddress() ---
        val btMac = config.macBluetooth.ifEmpty { config.macWifi }
        if (btMac.isNotEmpty()) {
            try {
                val btAdapterClass = XposedHelpers.findClass(
                    "android.bluetooth.BluetoothAdapter", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    btAdapterClass, "getAddress",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BluetoothAdapter.getAddress"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = btMac
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookNetworkInterfaces: BluetoothAdapter hook failed", e)
            }
        }

        log("hookNetworkInterfaces: MAC address hooks installed")
    }

    /**
     * Convert a MAC address string "XX:XX:XX:XX:XX:XX" to a byte array.
     */
    private fun macStringToBytes(mac: String): ByteArray? {
        return try {
            mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }


    // ========================================================================
    // 6. MediaDrm Hook — Widevine DRM Device ID
    // ========================================================================

    /**
     * Hook MediaDrm.getPropertyByteArray("deviceUniqueId") to return
     * the Profile's spoofed Widevine DRM device ID.
     *
     * The Widevine device ID is a 32-byte unique identifier used by DRM
     * systems. Many fingerprinting SDKs query it as a persistent device ID.
     */
    private fun hookMediaDrm(classLoader: ClassLoader, config: DeviceMaskConfig) {
        if (config.widevineId.isEmpty()) return

        try {
            val mediaDrmClass = XposedHelpers.findClass(
                "android.media.MediaDrm", classLoader
            )

            XposedHelpers.findAndHookMethod(
                mediaDrmClass, "getPropertyByteArray", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MediaDrm.getPropertyByteArray"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val propertyName = param.args[0] as? String ?: return
                        if (propertyName == "deviceUniqueId") {
                            // widevineId is stored as Base64 in config
                            try {
                                val decoded = android.util.Base64.decode(
                                    config.widevineId, android.util.Base64.NO_WRAP
                                )
                                param.result = decoded
                            } catch (e: Throwable) {
                                logError("hookMediaDrm: Failed to decode widevineId", e)
                            }
                        }
                    }
                })
            )

            // Also hook getPropertyString for "deviceUniqueId" (some apps use this)
            try {
                XposedHelpers.findAndHookMethod(
                    mediaDrmClass, "getPropertyString", String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "MediaDrm.getPropertyString"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val propertyName = param.args[0] as? String ?: return
                            if (propertyName == "deviceUniqueId") {
                                param.result = config.widevineId
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // getPropertyString may not exist for byte array properties
            }

            log("hookMediaDrm: Widevine DRM ID hook installed")
        } catch (e: Throwable) {
            logError("hookMediaDrm: Failed", e)
        }
    }

    // ========================================================================
    // 7. GSF Content Provider Hook — Google Services Framework ID
    // ========================================================================

    /**
     * Hook ContentResolver.query() to intercept queries to the GSF content provider.
     *
     * The GSF ID is queried via:
     *   content://com.google.android.gsf.gservices
     *   with selection "android_id"
     *
     * Many fingerprinting SDKs use this as a persistent device identifier.
     * We intercept the query and return a cursor with the spoofed GSF ID.
     */
    private fun hookGsfProvider(classLoader: ClassLoader, config: DeviceMaskConfig) {
        if (config.gsfId.isEmpty()) return

        try {
            val contentResolverClass = XposedHelpers.findClass(
                "android.content.ContentResolver", classLoader
            )

            // Hook query(Uri, String[], String, String[], String) -> Cursor
            XposedHelpers.findAndHookMethod(
                contentResolverClass, "query",
                Uri::class.java,                    // uri
                Array<String>::class.java,          // projection
                String::class.java,                 // selection
                Array<String>::class.java,          // selectionArgs
                String::class.java,                 // sortOrder
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ContentResolver.query(GSF)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val uri = param.args[0] as? Uri ?: return

                        // Check if this is a GSF gservices query
                        val uriStr = uri.toString()
                        if (!uriStr.contains("com.google.android.gsf.gservices")) return

                        // Check if querying android_id
                        val selection = param.args[2] as? String
                        val selectionArgs = param.args[3] as? Array<*>

                        val isAndroidIdQuery = when {
                            selection?.contains("android_id") == true -> true
                            selectionArgs?.any { it?.toString() == "android_id" } == true -> true
                            else -> false
                        }

                        if (!isAndroidIdQuery) return

                        // Replace the cursor result with our spoofed GSF ID
                        try {
                            val matrixCursorClass = XposedHelpers.findClass(
                                "android.database.MatrixCursor", classLoader
                            )
                            val cursor = matrixCursorClass
                                .getConstructor(Array<String>::class.java)
                                .newInstance(arrayOf("_id", "value") as Any)

                            // Add a row with the spoofed GSF ID
                            XposedHelpers.callMethod(
                                cursor, "addRow",
                                arrayOf("android_id", config.gsfId) as Any
                            )

                            param.result = cursor
                        } catch (e: Throwable) {
                            logError("hookGsfProvider: Failed to create spoofed cursor", e)
                        }
                    }
                })
            )

            log("hookGsfProvider: GSF ID hook installed")
        } catch (e: Throwable) {
            logError("hookGsfProvider: Failed", e)
        }
    }


    // ========================================================================
    // 8. Build.getSerial() Hook
    // ========================================================================

    /**
     * Hook Build.getSerial() which is the API 26+ way to get the device serial.
     *
     * This method requires READ_PHONE_STATE permission and returns the hardware
     * serial number. We intercept it to return the Profile's spoofed serial.
     */
    private fun hookBuildGetSerial(classLoader: ClassLoader, config: DeviceMaskConfig) {
        if (config.serial.isEmpty()) return

        try {
            val buildClass = XposedHelpers.findClass("android.os.Build", classLoader)

            XposedHelpers.findAndHookMethod(
                buildClass, "getSerial",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Build.getSerial"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Short-circuit: return spoofed serial without calling original
                        // This also avoids the SecurityException if app lacks permission
                        param.result = config.serial
                    }
                })
            )

            log("hookBuildGetSerial: Build.getSerial() hook installed")
        } catch (e: Throwable) {
            logError("hookBuildGetSerial: Failed", e)
        }
    }

    // ========================================================================
    // Logging Utilities
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
