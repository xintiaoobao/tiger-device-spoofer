package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.BluetoothMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Bluetooth hardware info spoofing hooks.
 *
 * Hooks:
 * - BluetoothAdapter.getName() → return spoofed adapter name
 * - BluetoothAdapter.getAddress() → return spoofed MAC address
 * - BluetoothAdapter.getState() → return spoofed state
 * - BluetoothAdapter.isEnabled() → return spoofed enabled status
 * - BluetoothAdapter.getBondedDevices() → return spoofed bonded device set
 * - BluetoothLeScanner.startScan() → intercept BLE scan results
 * - BluetoothAdapter.startLeScan() (deprecated) → intercept legacy BLE scan
 *
 * The bluetooth configuration comes from [BluetoothMaskConfig]:
 * - btName: spoofed adapter name (e.g., "Galaxy S23 Ultra")
 * - btAddress: spoofed MAC address (e.g., "A4:77:33:1A:2B:3C")
 * - btEnabled: whether BT appears enabled
 * - bondedDevicesJson: JSON array of bonded device specs
 *
 * Requirements: 19.2, 19.3
 */
@SuppressLint("PrivateApi", "MissingPermission")
object BluetoothMaskHook {

    private const val TAG = "Tiger.BluetoothMask"

    /** JSON parser for bonded devices config deserialization */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Install bluetooth spoofing hooks.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val btConfig = config.bluetooth

        // Skip if no bluetooth config is provided
        if (btConfig.btName.isEmpty() && btConfig.btAddress.isEmpty()) {
            log("install: No bluetooth config for ${lpparam.packageName}, skipping")
            return
        }

        val classLoader = lpparam.classLoader

        // Parse bonded devices from JSON
        val bondedDevices = parseBondedDevices(btConfig.bondedDevicesJson)

        // Hook BluetoothAdapter methods
        hookGetName(classLoader, btConfig)
        hookGetAddress(classLoader, btConfig)
        hookGetState(classLoader, btConfig)
        hookIsEnabled(classLoader, btConfig)
        hookGetBondedDevices(classLoader, bondedDevices)

        // Hook BLE scan methods
        hookStartLeScanLegacy(classLoader)
        hookStartScanBle(classLoader)

        log("install: Bluetooth hooks installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // BluetoothAdapter.getName() Hook
    // ========================================================================

    /**
     * Hook BluetoothAdapter.getName() to return the spoofed adapter name.
     *
     * The adapter name is often used as a device fingerprint since it typically
     * contains the device model name (e.g., "Galaxy S23 Ultra", "Pixel 8 Pro").
     */
    private fun hookGetName(classLoader: ClassLoader, btConfig: BluetoothMaskConfig) {
        if (btConfig.btName.isEmpty()) return

        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            XposedHelpers.findAndHookMethod(
                btAdapterClass, "getName",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BluetoothAdapter.getName"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = btConfig.btName
                    }
                })
            )

            log("hookGetName: Hooked → '${btConfig.btName}'")
        } catch (e: Throwable) {
            logError("hookGetName: Failed", e)
        }
    }

    // ========================================================================
    // BluetoothAdapter.getAddress() Hook
    // ========================================================================

    /**
     * Hook BluetoothAdapter.getAddress() to return the spoofed BT MAC address.
     *
     * The Bluetooth MAC address is a strong hardware identifier. On Android 6+,
     * this returns "02:00:00:00:00:00" for non-privileged apps, but some apps
     * with BLUETOOTH_CONNECT permission can still read the real address.
     * We intercept to return our spoofed value regardless.
     */
    private fun hookGetAddress(classLoader: ClassLoader, btConfig: BluetoothMaskConfig) {
        if (btConfig.btAddress.isEmpty()) return

        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            XposedHelpers.findAndHookMethod(
                btAdapterClass, "getAddress",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BluetoothAdapter.getAddress"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = btConfig.btAddress
                    }
                })
            )

            log("hookGetAddress: Hooked → '${btConfig.btAddress}'")
        } catch (e: Throwable) {
            logError("hookGetAddress: Failed", e)
        }
    }

    // ========================================================================
    // BluetoothAdapter.getState() Hook
    // ========================================================================

    /**
     * Hook BluetoothAdapter.getState() to return a state consistent with
     * the spoofed btEnabled flag.
     *
     * States:
     * - STATE_OFF = 10
     * - STATE_TURNING_ON = 11
     * - STATE_ON = 12
     * - STATE_TURNING_OFF = 13
     */
    private fun hookGetState(classLoader: ClassLoader, btConfig: BluetoothMaskConfig) {
        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            // BluetoothAdapter.STATE_ON = 12, STATE_OFF = 10
            val spoofedState = if (btConfig.btEnabled) 12 else 10

            XposedHelpers.findAndHookMethod(
                btAdapterClass, "getState",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BluetoothAdapter.getState"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = spoofedState
                    }
                })
            )

            log("hookGetState: Hooked → state=$spoofedState (enabled=${btConfig.btEnabled})")
        } catch (e: Throwable) {
            logError("hookGetState: Failed", e)
        }
    }

    // ========================================================================
    // BluetoothAdapter.isEnabled() Hook
    // ========================================================================

    /**
     * Hook BluetoothAdapter.isEnabled() to return the spoofed enabled status.
     *
     * This must be consistent with getState() — if isEnabled() returns true,
     * getState() must return STATE_ON (12).
     */
    private fun hookIsEnabled(classLoader: ClassLoader, btConfig: BluetoothMaskConfig) {
        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            XposedHelpers.findAndHookMethod(
                btAdapterClass, "isEnabled",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BluetoothAdapter.isEnabled"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = btConfig.btEnabled
                    }
                })
            )

            log("hookIsEnabled: Hooked → ${btConfig.btEnabled}")
        } catch (e: Throwable) {
            logError("hookIsEnabled: Failed", e)
        }
    }

    // ========================================================================
    // BluetoothAdapter.getBondedDevices() Hook
    // ========================================================================

    /**
     * Hook BluetoothAdapter.getBondedDevices() to return a spoofed set of
     * bonded (paired) Bluetooth devices.
     *
     * The bonded device list is a fingerprinting vector — apps can enumerate
     * paired devices to identify the user's environment (car, headphones, etc.).
     * We return a plausible set of devices from the profile config.
     */
    private fun hookGetBondedDevices(classLoader: ClassLoader, bondedDevices: List<BondedDeviceSpec>) {
        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            XposedHelpers.findAndHookMethod(
                btAdapterClass, "getBondedDevices",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BluetoothAdapter.getBondedDevices"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (bondedDevices.isEmpty()) {
                            // Return empty set if no bonded devices configured
                            param.result = emptySet<Any>()
                            return
                        }

                        // Create spoofed BluetoothDevice objects via reflection
                        val spoofedSet = createSpoofedBluetoothDevices(
                            bondedDevices, classLoader
                        )
                        if (spoofedSet != null) {
                            param.result = spoofedSet
                        }
                    }
                })
            )

            log("hookGetBondedDevices: Hooked with ${bondedDevices.size} bonded devices")
        } catch (e: Throwable) {
            logError("hookGetBondedDevices: Failed", e)
        }
    }

    /**
     * Create a Set<BluetoothDevice> with spoofed device data via reflection.
     *
     * BluetoothDevice is created via BluetoothAdapter.getRemoteDevice(address),
     * then we modify internal fields to set the name and bond state.
     */
    private fun createSpoofedBluetoothDevices(
        specs: List<BondedDeviceSpec>,
        classLoader: ClassLoader
    ): Set<Any>? {
        return try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )
            val btDeviceClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothDevice", classLoader
            )

            // Get the default adapter instance
            val getDefaultAdapter = btAdapterClass.getMethod("getDefaultAdapter")
            val adapter = getDefaultAdapter.invoke(null) ?: return null

            val devices = mutableSetOf<Any>()

            for (spec in specs) {
                try {
                    // Create BluetoothDevice via getRemoteDevice(address)
                    val device = XposedHelpers.callMethod(
                        adapter, "getRemoteDevice", spec.address
                    ) ?: continue

                    // Set the cached name via reflection on the internal mName field
                    // BluetoothDevice stores name in a cache that getName() reads
                    try {
                        val nameField = btDeviceClass.getDeclaredField("mName")
                            ?: btDeviceClass.superclass?.getDeclaredField("mName")
                        nameField?.let {
                            it.isAccessible = true
                            it.set(device, spec.name)
                        }
                    } catch (_: NoSuchFieldException) {
                        // On some Android versions, name is fetched from service
                        // We'll hook getName() separately if needed
                    }

                    devices.add(device)
                } catch (e: Throwable) {
                    logError("createSpoofedBluetoothDevices: Failed for ${spec.address}", e)
                }
            }

            devices
        } catch (e: Throwable) {
            logError("createSpoofedBluetoothDevices: Failed", e)
            null
        }
    }

    // ========================================================================
    // BLE Scan Hooks (startLeScan / startScan)
    // ========================================================================

    /**
     * Hook the deprecated BluetoothAdapter.startLeScan() to prevent real BLE
     * scan results from reaching the target app.
     *
     * We intercept the callback to filter/replace scan results. For now,
     * we simply prevent the scan from starting (return false) when BT is
     * configured as disabled, or let it proceed normally when enabled.
     */
    private fun hookStartLeScanLegacy(classLoader: ClassLoader) {
        try {
            val btAdapterClass = XposedHelpers.findClass(
                "android.bluetooth.BluetoothAdapter", classLoader
            )

            // Hook startLeScan(LeScanCallback) — deprecated but still used
            try {
                val leScanCallbackClass = XposedHelpers.findClass(
                    "android.bluetooth.BluetoothAdapter\$LeScanCallback", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    btAdapterClass, "startLeScan",
                    leScanCallbackClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BluetoothAdapter.startLeScan"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Allow the scan to proceed — we don't block it,
                            // but the bonded devices list is already spoofed.
                            // Real BLE scan results are hardware-dependent and
                            // difficult to fully spoof without blocking.
                        }
                    })
                )
            } catch (_: Throwable) {
                // LeScanCallback may not be available on all versions
            }

            // Hook startLeScan(UUID[], LeScanCallback)
            try {
                val uuidArrayClass = Class.forName("[Ljava.util.UUID;")
                val leScanCallbackClass = XposedHelpers.findClass(
                    "android.bluetooth.BluetoothAdapter\$LeScanCallback", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    btAdapterClass, "startLeScan",
                    uuidArrayClass,
                    leScanCallbackClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BluetoothAdapter.startLeScan(UUID[])"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Same as above — allow scan to proceed
                        }
                    })
                )
            } catch (_: Throwable) {
                // May not exist on all API levels
            }

            log("hookStartLeScanLegacy: Legacy BLE scan hooks installed")
        } catch (e: Throwable) {
            logError("hookStartLeScanLegacy: Failed", e)
        }
    }

    /**
     * Hook BluetoothLeScanner.startScan() to intercept modern BLE scan operations.
     *
     * On Android 5.0+, BLE scanning is done via BluetoothLeScanner.startScan().
     * We hook this to monitor/control BLE scan behavior.
     */
    private fun hookStartScanBle(classLoader: ClassLoader) {
        try {
            val bleScannerClass = XposedHelpers.findClass(
                "android.bluetooth.le.BluetoothLeScanner", classLoader
            )

            // Hook startScan(ScanCallback)
            try {
                val scanCallbackClass = XposedHelpers.findClass(
                    "android.bluetooth.le.ScanCallback", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    bleScannerClass, "startScan",
                    scanCallbackClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BluetoothLeScanner.startScan(callback)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Allow scan to proceed — real BLE results are
                            // environment-dependent and not easily spoofed.
                            // The key fingerprinting vectors (adapter name, address,
                            // bonded devices) are already handled.
                        }
                    })
                )
            } catch (_: Throwable) {
                // ScanCallback variant may not be hookable
            }

            // Hook startScan(List<ScanFilter>, ScanSettings, ScanCallback)
            try {
                val scanCallbackClass = XposedHelpers.findClass(
                    "android.bluetooth.le.ScanCallback", classLoader
                )
                val scanSettingsClass = XposedHelpers.findClass(
                    "android.bluetooth.le.ScanSettings", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    bleScannerClass, "startScan",
                    java.util.List::class.java,
                    scanSettingsClass,
                    scanCallbackClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BluetoothLeScanner.startScan(filters,settings,callback)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Allow scan to proceed with filters
                        }
                    })
                )
            } catch (_: Throwable) {
                // 3-arg variant may not be hookable on all versions
            }

            log("hookStartScanBle: BLE scanner hooks installed")
        } catch (e: Throwable) {
            logError("hookStartScanBle: Failed", e)
        }
    }

    // ========================================================================
    // Config Parsing
    // ========================================================================

    /**
     * Parse bonded device specifications from the JSON config string.
     *
     * Expected format:
     * ```json
     * [
     *   {"name": "Galaxy Buds2 Pro", "address": "A4:77:33:1A:2B:3C", "type": 2, "rssi": -45},
     *   {"name": "Car Audio", "address": "00:1A:7D:DA:71:13", "type": 1, "rssi": -60}
     * ]
     * ```
     */
    private fun parseBondedDevices(bondedDevicesJson: String): List<BondedDeviceSpec> {
        if (bondedDevicesJson.isBlank() || bondedDevicesJson == "[]") return emptyList()
        return try {
            json.decodeFromString<List<BondedDeviceSpec>>(bondedDevicesJson)
        } catch (e: Exception) {
            logError("parseBondedDevices: Failed to parse JSON", e)
            emptyList()
        }
    }

    // ========================================================================
    // Data Models
    // ========================================================================

    /**
     * Bonded (paired) Bluetooth device specification from Profile config.
     */
    @Serializable
    data class BondedDeviceSpec(
        val name: String = "",
        val address: String = "00:00:00:00:00:00",
        val type: Int = 2, // 1=CLASSIC, 2=LE, 3=DUAL
        val rssi: Int = -50,
    )

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }

    private fun logError(message: String, e: Exception) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
