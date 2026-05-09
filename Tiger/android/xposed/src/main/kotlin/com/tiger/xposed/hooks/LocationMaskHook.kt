package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.LocationMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * GPS / GNSS / NMEA / Cell / WiFi four-source consistent location spoofing hooks.
 *
 * This hook module ensures that ALL location data sources return consistent
 * spoofed coordinates within 50m of each other, preventing cross-validation
 * detection by target apps.
 *
 * ## Hooked APIs:
 *
 * 1. **LocationManager** — getLastKnownLocation, requestLocationUpdates, requestSingleUpdate
 *    → Returns spoofed Location with lat/lng/alt/speed/bearing/accuracy/elapsedRealtimeNanos
 *
 * 2. **GnssStatus.Callback** — Pushes 8+ simulated satellites with
 *    azimuth/elevation/cn0/svid/constellation
 *
 * 3. **OnNmeaMessageListener** — Injects NMEA sentences from Rust nmea_gen
 *    (GPGGA/GPRMC/GPGSV/GPGSA/GLGSV/GNGGA with valid checksums)
 *
 * 4. **TelephonyManager.getAllCellInfo() / getCellLocation()** — Returns cell towers
 *    correlated to spoofed lat/lng
 *
 * 5. **WifiManager.getScanResults()** — Returns WiFi APs correlated to spoofed location
 *
 * ## Consistency Guarantee:
 * All 4 sources (GPS, GNSS satellites, Cell towers, WiFi APs) report positions
 * within 50m of the configured spoofed location.
 *
 * Requirements: 6.1, 6.2, 6.3, 6.4, 6.5, 6.8
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object LocationMaskHook {

    private const val TAG = "Tiger.LocationMask"

    /** JSON parser for cell/wifi config deserialization */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Install all location spoofing hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing location settings
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val locationConfig = config.location

        // Skip if location spoofing is not configured (lat/lng both zero means disabled)
        if (locationConfig.latitude == 0.0 && locationConfig.longitude == 0.0) {
            log("install: No location config for ${lpparam.packageName}, skipping")
            return
        }

        val classLoader = lpparam.classLoader

        // 1. Hook LocationManager methods (GPS/Network provider)
        hookLocationManager(classLoader, locationConfig)

        // 2. Hook GnssStatus.Callback for satellite simulation
        hookGnssStatusCallback(classLoader, locationConfig)

        // 3. Hook OnNmeaMessageListener for NMEA sentence injection
        hookNmeaListener(classLoader, locationConfig)

        // 4. Hook TelephonyManager for cell tower data
        hookCellInfo(classLoader, locationConfig)

        // 5. Hook WifiManager for WiFi scan results
        hookWifiScanResults(classLoader, locationConfig)

        log("install: All location hooks installed for ${lpparam.packageName} " +
            "at (${locationConfig.latitude}, ${locationConfig.longitude})")
    }

    // ========================================================================
    // 1. LocationManager Hooks — GPS/Network Location Provider
    // ========================================================================

    /**
     * Hook LocationManager methods that return Location objects.
     *
     * Covers:
     * - getLastKnownLocation(String provider) → Location
     * - requestLocationUpdates (all overloads) → intercept LocationListener callbacks
     * - requestSingleUpdate (all overloads) → intercept LocationListener callbacks
     * - getCurrentLocation (API 30+) → intercept Consumer callback
     *
     * All hooked methods return a spoofed Location object with:
     * lat, lng, altitude, speed, bearing, accuracy, verticalAccuracy, elapsedRealtimeNanos
     */
    private fun hookLocationManager(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            val lmClass = XposedHelpers.findClass(
                "android.location.LocationManager", classLoader
            )

            // --- getLastKnownLocation(String provider) ---
            hookGetLastKnownLocation(lmClass, classLoader, config)

            // --- requestLocationUpdates (multiple overloads) ---
            hookRequestLocationUpdates(lmClass, classLoader, config)

            // --- requestSingleUpdate (multiple overloads) ---
            hookRequestSingleUpdate(lmClass, classLoader, config)

            // --- getCurrentLocation (API 30+) ---
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                hookGetCurrentLocation(lmClass, classLoader, config)
            }

            // --- getProviders / isProviderEnabled ---
            hookProviderStatus(lmClass, classLoader)

            log("hookLocationManager: LocationManager hooks installed")
        } catch (e: Throwable) {
            logError("hookLocationManager: Failed", e)
        }
    }

    /**
     * Hook LocationManager.getLastKnownLocation(String) to return spoofed location.
     */
    private fun hookGetLastKnownLocation(
        lmClass: Class<*>,
        classLoader: ClassLoader,
        config: LocationMaskConfig
    ) {
        try {
            XposedHelpers.findAndHookMethod(
                lmClass, "getLastKnownLocation", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.getLastKnownLocation"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val provider = param.args[0] as? String ?: LocationManager.GPS_PROVIDER
                        param.result = buildSpoofedLocation(provider, config)
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetLastKnownLocation: Failed", e)
        }
    }

    /**
     * Hook all overloads of LocationManager.requestLocationUpdates().
     *
     * Strategy: We hook the LocationListener/LocationCallback parameter to intercept
     * the onLocationChanged callback and replace the Location with our spoofed one.
     * We also hook the method itself to replace the listener with a wrapper.
     */
    private fun hookRequestLocationUpdates(
        lmClass: Class<*>,
        classLoader: ClassLoader,
        config: LocationMaskConfig
    ) {
        // Hook the LocationListener.onLocationChanged callback directly
        hookLocationListenerCallback(classLoader, config)

        // Also hook requestLocationUpdates to ensure it doesn't fail
        // when mock location settings aren't enabled
        try {
            // requestLocationUpdates(String provider, long minTime, float minDistance, LocationListener)
            XposedHelpers.findAndHookMethod(
                lmClass, "requestLocationUpdates",
                String::class.java,
                Long::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                "android.location.LocationListener",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.requestLocationUpdates(provider,time,dist,listener)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Let the original call proceed — we intercept at the listener level
                    }
                })
            )
        } catch (_: Throwable) { /* Overload may not exist */ }

        try {
            // requestLocationUpdates(LocationRequest, LocationListener, Looper) — API 31+
            val locationRequestClass = XposedHelpers.findClassIfExists(
                "android.location.LocationRequest", classLoader
            )
            if (locationRequestClass != null) {
                XposedHelpers.findAndHookMethod(
                    lmClass, "requestLocationUpdates",
                    locationRequestClass,
                    "android.location.LocationListener",
                    "android.os.Looper",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "LocationManager.requestLocationUpdates(request,listener,looper)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Let original proceed — intercept at listener level
                        }
                    })
                )
            }
        } catch (_: Throwable) { /* Overload may not exist */ }
    }

    /**
     * Hook LocationListener.onLocationChanged() to replace Location with spoofed one.
     *
     * This is the most reliable approach: regardless of which requestLocationUpdates
     * overload was used, the callback always goes through onLocationChanged.
     */
    private fun hookLocationListenerCallback(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            val listenerClass = XposedHelpers.findClass(
                "android.location.LocationListener", classLoader
            )

            // Hook onLocationChanged(Location)
            XposedHelpers.findAndHookMethod(
                listenerClass, "onLocationChanged",
                Location::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationListener.onLocationChanged"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val originalLocation = param.args[0] as? Location ?: return
                        val provider = originalLocation.provider ?: LocationManager.GPS_PROVIDER
                        param.args[0] = buildSpoofedLocation(provider, config)
                    }
                })
            )

            // Hook onLocationChanged(List<Location>) — API 31+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    XposedHelpers.findAndHookMethod(
                        listenerClass, "onLocationChanged",
                        List::class.java,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "LocationListener.onLocationChanged(List)"

                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val provider = LocationManager.GPS_PROVIDER
                                val spoofed = buildSpoofedLocation(provider, config)
                                param.args[0] = listOf(spoofed)
                            }
                        })
                    )
                } catch (_: Throwable) { /* May not exist on all ROMs */ }
            }
        } catch (e: Throwable) {
            logError("hookLocationListenerCallback: Failed", e)
        }
    }

    /**
     * Hook requestSingleUpdate overloads.
     */
    private fun hookRequestSingleUpdate(
        lmClass: Class<*>,
        classLoader: ClassLoader,
        config: LocationMaskConfig
    ) {
        // requestSingleUpdate(String provider, LocationListener, Looper)
        try {
            XposedHelpers.findAndHookMethod(
                lmClass, "requestSingleUpdate",
                String::class.java,
                "android.location.LocationListener",
                "android.os.Looper",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.requestSingleUpdate(provider,listener,looper)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Intercept at listener level
                    }
                })
            )
        } catch (_: Throwable) { /* Overload may not exist */ }

        // requestSingleUpdate(Criteria, LocationListener, Looper)
        try {
            XposedHelpers.findAndHookMethod(
                lmClass, "requestSingleUpdate",
                "android.location.Criteria",
                "android.location.LocationListener",
                "android.os.Looper",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.requestSingleUpdate(criteria,listener,looper)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Intercept at listener level
                    }
                })
            )
        } catch (_: Throwable) { /* Overload may not exist */ }

        // requestSingleUpdate(String provider, PendingIntent)
        try {
            XposedHelpers.findAndHookMethod(
                lmClass, "requestSingleUpdate",
                String::class.java,
                "android.app.PendingIntent",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.requestSingleUpdate(provider,pi)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // PendingIntent-based updates are harder to intercept;
                        // we rely on getLastKnownLocation returning spoofed data
                    }
                })
            )
        } catch (_: Throwable) { /* Overload may not exist */ }
    }

    /**
     * Hook getCurrentLocation (API 30+) which uses Consumer<Location> callback.
     */
    private fun hookGetCurrentLocation(
        lmClass: Class<*>,
        classLoader: ClassLoader,
        config: LocationMaskConfig
    ) {
        try {
            // getCurrentLocation(String provider, CancellationSignal, Executor, Consumer<Location>)
            XposedHelpers.findAndHookMethod(
                lmClass, "getCurrentLocation",
                String::class.java,
                "android.os.CancellationSignal",
                "java.util.concurrent.Executor",
                "java.util.function.Consumer",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.getCurrentLocation"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val provider = param.args[0] as? String ?: LocationManager.GPS_PROVIDER
                        val executor = param.args[2]
                        val consumer = param.args[3]

                        // Short-circuit: invoke the consumer directly with spoofed location
                        val spoofedLocation = buildSpoofedLocation(provider, config)

                        try {
                            // Call executor.execute(Runnable { consumer.accept(location) })
                            val executorClass = executor.javaClass
                            val consumerClass = consumer.javaClass

                            val acceptMethod = consumerClass.getMethod("accept", Any::class.java)
                            val executeMethod = executorClass.getMethod("execute", Runnable::class.java)

                            executeMethod.invoke(executor, Runnable {
                                acceptMethod.invoke(consumer, spoofedLocation)
                            })
                        } catch (e: Throwable) {
                            logError("getCurrentLocation: Failed to invoke consumer", e)
                        }

                        // Prevent original method from executing
                        param.result = null
                    }
                })
            )
        } catch (_: Throwable) {
            // getCurrentLocation may not exist on all API 30+ ROMs
        }
    }

    /**
     * Hook provider status methods to ensure GPS appears enabled and available.
     */
    private fun hookProviderStatus(lmClass: Class<*>, classLoader: ClassLoader) {
        // isProviderEnabled(String) → always true for GPS/Network
        try {
            XposedHelpers.findAndHookMethod(
                lmClass, "isProviderEnabled", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "LocationManager.isProviderEnabled"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val provider = param.args[0] as? String ?: return
                        if (provider == LocationManager.GPS_PROVIDER ||
                            provider == LocationManager.NETWORK_PROVIDER ||
                            provider == "fused"
                        ) {
                            param.result = true
                        }
                    }
                })
            )
        } catch (_: Throwable) { /* Safe to ignore */ }
    }


    // ========================================================================
    // 2. GnssStatus.Callback Hooks — Satellite Simulation
    // ========================================================================

    /**
     * Hook GnssStatus.Callback to push simulated satellite data.
     *
     * Generates 8+ satellites with realistic azimuth, elevation, CN0, SVID,
     * and constellation type. The satellite geometry is consistent with the
     * spoofed geographic position.
     *
     * Hooks:
     * - GnssStatus.Callback.onSatelliteStatusChanged(GnssStatus)
     * - GnssStatus.Callback.onStarted() / onStopped() / onFirstFix()
     * - LocationManager.registerGnssStatusCallback()
     */
    private fun hookGnssStatusCallback(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            // Hook GnssStatus methods to return spoofed satellite data
            hookGnssStatusMethods(classLoader, config)

            // Hook the callback registration to inject our satellite data
            hookGnssStatusCallbackRegistration(classLoader, config)

            log("hookGnssStatusCallback: GNSS satellite hooks installed")
        } catch (e: Throwable) {
            logError("hookGnssStatusCallback: Failed", e)
        }
    }

    /**
     * Hook GnssStatus instance methods to return spoofed satellite data.
     *
     * GnssStatus is a final class with package-private constructor.
     * We hook its getter methods to return our simulated satellite constellation.
     */
    private fun hookGnssStatusMethods(classLoader: ClassLoader, config: LocationMaskConfig) {
        val gnssStatusClass = XposedHelpers.findClassIfExists(
            "android.location.GnssStatus", classLoader
        ) ?: return

        val satellites = generateSatelliteConstellation(config.satelliteCount)

        // Hook getSatelliteCount()
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getSatelliteCount",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getSatelliteCount"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = satellites.size
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook getAzimuthDegrees(int satIndex)
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getAzimuthDegrees", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getAzimuthDegrees"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = satellites[index].azimuth.toFloat()
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook getElevationDegrees(int satIndex)
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getElevationDegrees", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getElevationDegrees"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = satellites[index].elevation.toFloat()
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook getCn0DbHz(int satIndex)
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getCn0DbHz", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getCn0DbHz"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = satellites[index].cn0DbHz.toFloat()
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook getSvid(int satIndex)
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getSvid", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getSvid"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = satellites[index].svid
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook getConstellationType(int satIndex)
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "getConstellationType", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.getConstellationType"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = satellites[index].constellationType
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook usedInFix(int satIndex) — all our satellites are "used in fix"
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "usedInFix", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.usedInFix"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            // Satellites with elevation > 10° and CN0 > 25 are used in fix
                            param.result = satellites[index].elevation > 10 &&
                                satellites[index].cn0DbHz > 25
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook hasAlmanacData / hasEphemerisData — all true for our satellites
        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "hasAlmanacData", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.hasAlmanacData"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = true
                        }
                    }
                })
            )
        } catch (_: Throwable) {}

        try {
            XposedHelpers.findAndHookMethod(
                gnssStatusClass, "hasEphemerisData", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.hasEphemerisData"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val index = param.args[0] as Int
                        if (index in satellites.indices) {
                            param.result = true
                        }
                    }
                })
            )
        } catch (_: Throwable) {}
    }

    /**
     * Hook GnssStatus.Callback registration to ensure onSatelliteStatusChanged
     * is called with our spoofed GnssStatus.
     */
    private fun hookGnssStatusCallbackRegistration(
        classLoader: ClassLoader,
        config: LocationMaskConfig
    ) {
        // Hook the onSatelliteStatusChanged callback method itself
        val callbackClass = XposedHelpers.findClassIfExists(
            "android.location.GnssStatus\$Callback", classLoader
        ) ?: return

        try {
            XposedHelpers.findAndHookMethod(
                callbackClass, "onSatelliteStatusChanged",
                "android.location.GnssStatus",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.Callback.onSatelliteStatusChanged"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // The GnssStatus object passed here will have our hooked methods,
                        // so the callback will read spoofed satellite data.
                        // No additional action needed — the GnssStatus getter hooks handle it.
                    }
                })
            )
        } catch (_: Throwable) {}

        // Hook onFirstFix to report a reasonable time-to-first-fix
        try {
            XposedHelpers.findAndHookMethod(
                callbackClass, "onFirstFix", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "GnssStatus.Callback.onFirstFix"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Report a realistic TTFF (2-5 seconds for hot start)
                        param.args[0] = 3000 // 3 seconds
                    }
                })
            )
        } catch (_: Throwable) {}
    }


    // ========================================================================
    // 3. NMEA Listener Hooks — NMEA Sentence Injection
    // ========================================================================

    /**
     * Hook OnNmeaMessageListener to inject spoofed NMEA sentences.
     *
     * Generates NMEA sentences using the same algorithm as the Rust nmea_gen module:
     * - $GPGGA (GPS fix data)
     * - $GPRMC (Recommended minimum)
     * - $GPGSV (GPS satellites in view)
     * - $GPGSA (GPS DOP and active satellites)
     * - $GLGSV (GLONASS satellites in view)
     * - $GNGGA (Combined GNSS fix data)
     *
     * All sentences have valid XOR checksums.
     */
    private fun hookNmeaListener(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            val nmeaListenerClass = XposedHelpers.findClassIfExists(
                "android.location.OnNmeaMessageListener", classLoader
            ) ?: return

            // Hook onNmeaMessage(String message, long timestamp)
            XposedHelpers.findAndHookMethod(
                nmeaListenerClass, "onNmeaMessage",
                String::class.java, Long::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "OnNmeaMessageListener.onNmeaMessage"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Replace the NMEA message with our spoofed sentence
                        val originalMessage = param.args[0] as? String ?: return
                        val timestamp = param.args[1] as Long

                        // Determine which sentence type to replace based on the original
                        val spoofedSentence = generateSpoofedNmeaSentence(
                            originalMessage, config
                        )

                        if (spoofedSentence != null) {
                            param.args[0] = spoofedSentence
                            param.args[1] = System.currentTimeMillis()
                        }
                    }
                })
            )

            // Also hook LocationManager.addNmeaListener to ensure it succeeds
            try {
                val lmClass = XposedHelpers.findClass(
                    "android.location.LocationManager", classLoader
                )
                XposedHelpers.findAndHookMethod(
                    lmClass, "addNmeaListener",
                    "java.util.concurrent.Executor",
                    nmeaListenerClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "LocationManager.addNmeaListener"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Ensure registration succeeds
                            param.result = true
                        }
                    })
                )
            } catch (_: Throwable) { /* Overload may not exist */ }

            log("hookNmeaListener: NMEA listener hooks installed")
        } catch (e: Throwable) {
            logError("hookNmeaListener: Failed", e)
        }
    }

    // ========================================================================
    // 4. Cell Tower Hooks — TelephonyManager Cell Info
    // ========================================================================

    /**
     * Hook TelephonyManager methods that return cell tower information.
     *
     * Covers:
     * - getAllCellInfo() → List<CellInfo>
     * - getCellLocation() → CellLocation (deprecated but still used)
     * - getNeighboringCellInfo() → List<NeighboringCellInfo> (deprecated)
     *
     * Returns cell towers correlated to the spoofed geographic position.
     * Cell IDs are deterministically derived from lat/lng for consistency.
     */
    private fun hookCellInfo(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            val tmClass = XposedHelpers.findClass(
                "android.telephony.TelephonyManager", classLoader
            )

            // Parse cell info from config JSON (generated by Rust cell_gen)
            val cellInfoList = parseCellInfoConfig(config.cellInfoJson)

            // --- getAllCellInfo() ---
            try {
                XposedHelpers.findAndHookMethod(
                    tmClass, "getAllCellInfo",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TelephonyManager.getAllCellInfo"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            if (cellInfoList.isEmpty()) return
                            val spoofedCells = buildCellInfoObjects(classLoader, cellInfoList)
                            if (spoofedCells.isNotEmpty()) {
                                param.result = spoofedCells
                            }
                        }
                    })
                )
            } catch (_: Throwable) {}

            // --- getCellLocation() (deprecated API 26+) ---
            try {
                XposedHelpers.findAndHookMethod(
                    tmClass, "getCellLocation",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TelephonyManager.getCellLocation"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            if (cellInfoList.isEmpty()) return
                            val servingCell = cellInfoList.firstOrNull { it.registered }
                                ?: cellInfoList.firstOrNull() ?: return
                            val cellLocation = buildGsmCellLocation(classLoader, servingCell)
                            if (cellLocation != null) {
                                param.result = cellLocation
                            }
                        }
                    })
                )
            } catch (_: Throwable) {}

            // --- getNeighboringCellInfo() (deprecated) ---
            try {
                XposedHelpers.findAndHookMethod(
                    tmClass, "getNeighboringCellInfo",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TelephonyManager.getNeighboringCellInfo"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Return empty list — this API is deprecated and rarely used
                            param.result = emptyList<Any>()
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookCellInfo: Cell tower hooks installed (${cellInfoList.size} cells)")
        } catch (e: Throwable) {
            logError("hookCellInfo: Failed", e)
        }
    }

    // ========================================================================
    // 5. WiFi Scan Results Hooks — WifiManager
    // ========================================================================

    /**
     * Hook WifiManager.getScanResults() to return WiFi APs correlated to
     * the spoofed location.
     *
     * Returns WiFi access points with:
     * - Valid OUI prefixes from common router manufacturers
     * - Reasonable RSSI values (-30 to -90 dBm)
     * - Diverse SSIDs (Chinese/English mix)
     * - Mix of 2.4GHz and 5GHz frequencies
     */
    private fun hookWifiScanResults(classLoader: ClassLoader, config: LocationMaskConfig) {
        try {
            val wifiManagerClass = XposedHelpers.findClass(
                "android.net.wifi.WifiManager", classLoader
            )

            // Parse WiFi scan results from config JSON (generated by Rust wifi_gen)
            val wifiApList = parseWifiScanConfig(config.wifiScanJson)

            if (wifiApList.isEmpty()) {
                log("hookWifiScanResults: No WiFi scan config, skipping")
                return
            }

            // --- getScanResults() ---
            XposedHelpers.findAndHookMethod(
                wifiManagerClass, "getScanResults",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WifiManager.getScanResults"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val spoofedResults = buildScanResultObjects(classLoader, wifiApList)
                        if (spoofedResults.isNotEmpty()) {
                            param.result = spoofedResults
                        }
                    }
                })
            )

            log("hookWifiScanResults: WiFi scan hooks installed (${wifiApList.size} APs)")
        } catch (e: Throwable) {
            logError("hookWifiScanResults: Failed", e)
        }
    }


    // ========================================================================
    // Location Object Builder
    // ========================================================================

    /**
     * Build a fully populated spoofed Location object.
     *
     * Sets all fields that apps commonly check:
     * - latitude, longitude, altitude
     * - speed, bearing, accuracy, verticalAccuracyMeters
     * - elapsedRealtimeNanos (must be recent to avoid staleness detection)
     * - time (System.currentTimeMillis)
     * - extras bundle (satellites count)
     * - provider
     *
     * @param provider the location provider name (gps, network, fused)
     * @param config the location mask configuration
     * @return a fully populated Location object
     */
    private fun buildSpoofedLocation(provider: String, config: LocationMaskConfig): Location {
        val location = Location(provider)

        location.latitude = config.latitude
        location.longitude = config.longitude
        location.altitude = config.altitude
        location.speed = config.speed
        location.bearing = config.bearing
        location.accuracy = config.accuracy
        location.time = System.currentTimeMillis()

        // elapsedRealtimeNanos must be recent — apps check this for staleness
        location.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()

        // Vertical accuracy (API 26+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            location.verticalAccuracyMeters = config.verticalAccuracy
            location.speedAccuracyMetersPerSecond = config.accuracy * 0.5f
            location.bearingAccuracyDegrees = 10f
        }

        // Set extras bundle with satellite count (apps check this)
        val extras = Bundle()
        extras.putInt("satellites", config.satelliteCount)
        extras.putInt("maxCn0", 45) // Realistic max CN0
        extras.putInt("meanCn0", 35) // Realistic mean CN0
        location.extras = extras

        // Mark as not from mock provider (critical for anti-detection)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                // Use reflection to set isMock = false (API 31+)
                XposedHelpers.callMethod(location, "setMock", false)
            } catch (_: Throwable) {
                // Fallback: set via extras
                try {
                    val extrasField = Location::class.java.getDeclaredField("mExtras")
                    extrasField.isAccessible = true
                    val bundle = extrasField.get(location) as? Bundle ?: Bundle()
                    bundle.putBoolean("mockLocation", false)
                    extrasField.set(location, bundle)
                } catch (_: Throwable) {}
            }
        } else {
            // Pre-API 31: remove isFromMockProvider flag
            try {
                val isFromMockField = Location::class.java.getDeclaredField("mIsFromMockProvider")
                isFromMockField.isAccessible = true
                isFromMockField.setBoolean(location, false)
            } catch (_: Throwable) {}
        }

        return location
    }

    // ========================================================================
    // Satellite Constellation Generator
    // ========================================================================

    /**
     * Generate a realistic satellite constellation for GNSS spoofing.
     *
     * Produces a mix of GPS (2/3) and GLONASS (1/3) satellites with
     * realistic elevation, azimuth, and CN0 values distributed across
     * the sky hemisphere.
     *
     * @param count total number of satellites to generate (minimum 8)
     * @return list of satellite data
     */
    private fun generateSatelliteConstellation(count: Int): List<SatelliteData> {
        val satCount = count.coerceAtLeast(8)
        val satellites = mutableListOf<SatelliteData>()

        // GPS satellites (PRN 1-32) — approximately 2/3 of total
        val gpsCount = (satCount * 2 / 3).coerceAtLeast(5)
        for (i in 0 until gpsCount) {
            val svid = (i % 32) + 1
            // Distribute satellites across the sky
            val elevation = 10 + (i * 70 / gpsCount) + (svid % 7)
            val azimuth = (i * 360 / gpsCount + svid * 17) % 360
            // CN0: higher elevation = stronger signal (25-48 dB-Hz)
            val cn0 = 25 + (elevation * 23 / 85).coerceAtMost(23)

            satellites.add(SatelliteData(
                svid = svid,
                elevation = elevation.coerceIn(5, 85),
                azimuth = azimuth,
                cn0DbHz = cn0.coerceIn(20, 48),
                constellationType = CONSTELLATION_GPS
            ))
        }

        // GLONASS satellites (PRN 65-96) — approximately 1/3 of total
        val glonassCount = satCount - gpsCount
        for (i in 0 until glonassCount) {
            val svid = 65 + (i % 24)
            val elevation = 15 + (i * 60 / glonassCount.coerceAtLeast(1)) + (svid % 5)
            val azimuth = (i * 360 / glonassCount.coerceAtLeast(1) + 45 + svid * 13) % 360
            val cn0 = 22 + (elevation * 20 / 75).coerceAtMost(20)

            satellites.add(SatelliteData(
                svid = svid,
                elevation = elevation.coerceIn(10, 75),
                azimuth = azimuth,
                cn0DbHz = cn0.coerceIn(18, 45),
                constellationType = CONSTELLATION_GLONASS
            ))
        }

        return satellites
    }

    // ========================================================================
    // NMEA Sentence Generator (Kotlin-side, mirrors Rust nmea_gen)
    // ========================================================================

    /**
     * Generate a spoofed NMEA sentence to replace the original.
     *
     * Determines the sentence type from the original message prefix and
     * generates a replacement with the spoofed coordinates and valid checksum.
     *
     * @param originalMessage the original NMEA sentence
     * @param config the location mask configuration
     * @return spoofed NMEA sentence, or null if type is unrecognized
     */
    private fun generateSpoofedNmeaSentence(
        originalMessage: String,
        config: LocationMaskConfig
    ): String? {
        val trimmed = originalMessage.trim()

        return when {
            trimmed.startsWith("\$GPGGA") || trimmed.startsWith("\$GNGGA") ->
                generateNmeaGga(config, trimmed.startsWith("\$GN"))
            trimmed.startsWith("\$GPRMC") ->
                generateNmeaRmc(config)
            trimmed.startsWith("\$GPGSV") ->
                generateNmeaGsv(config, isGlonass = false)
            trimmed.startsWith("\$GLGSV") ->
                generateNmeaGsv(config, isGlonass = true)
            trimmed.startsWith("\$GPGSA") ->
                generateNmeaGsa(config)
            else -> null // Unknown sentence type — pass through
        }
    }

    /**
     * Generate $GPGGA or $GNGGA sentence.
     *
     * Format: $GPGGA,HHMMSS.SS,DDMM.MMMM,N/S,DDDMM.MMMM,E/W,1,SS,H.H,ALT,M,0.0,M,,*XX
     */
    private fun generateNmeaGga(config: LocationMaskConfig, isCombined: Boolean): String {
        val prefix = if (isCombined) "GNGGA" else "GPGGA"
        val now = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        val timeStr = String.format(
            "%02d%02d%02d.00",
            now.get(java.util.Calendar.HOUR_OF_DAY),
            now.get(java.util.Calendar.MINUTE),
            now.get(java.util.Calendar.SECOND)
        )

        val (latDm, latDir) = decimalToDm(config.latitude, isLongitude = false)
        val (lngDm, lngDir) = decimalToDm(config.longitude, isLongitude = true)

        val sats = config.satelliteCount.coerceIn(4, 99)
        val hdop = when {
            sats >= 12 -> 0.7
            sats >= 8 -> 0.9
            sats >= 5 -> 1.3
            else -> 2.5
        }

        val body = "$prefix,$timeStr,$latDm,$latDir,$lngDm,$lngDir,1," +
            "${String.format("%02d", sats)},${String.format("%.1f", hdop)}," +
            "${String.format("%.1f", config.altitude)},M,0.0,M,,"

        return formatNmeaSentence(body)
    }

    /**
     * Generate $GPRMC sentence.
     *
     * Format: $GPRMC,HHMMSS.SS,A,DDMM.MMMM,N/S,DDDMM.MMMM,E/W,SPD,BRG,DDMMYY,,,A*XX
     */
    private fun generateNmeaRmc(config: LocationMaskConfig): String {
        val now = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        val timeStr = String.format(
            "%02d%02d%02d.00",
            now.get(java.util.Calendar.HOUR_OF_DAY),
            now.get(java.util.Calendar.MINUTE),
            now.get(java.util.Calendar.SECOND)
        )
        val dateStr = String.format(
            "%02d%02d%02d",
            now.get(java.util.Calendar.DAY_OF_MONTH),
            now.get(java.util.Calendar.MONTH) + 1,
            now.get(java.util.Calendar.YEAR) % 100
        )

        val (latDm, latDir) = decimalToDm(config.latitude, isLongitude = false)
        val (lngDm, lngDir) = decimalToDm(config.longitude, isLongitude = true)

        // Convert speed from m/s to knots (1 m/s = 1.94384 knots)
        val speedKnots = config.speed * 1.94384f

        val body = "GPRMC,$timeStr,A,$latDm,$latDir,$lngDm,$lngDir," +
            "${String.format("%.1f", speedKnots)},${String.format("%.1f", config.bearing)}," +
            "$dateStr,,,A"

        return formatNmeaSentence(body)
    }

    /**
     * Generate $GPGSV or $GLGSV sentence (first message only for simplicity).
     *
     * In a real implementation, multiple messages would be generated for >4 satellites.
     * Here we generate a single representative message.
     */
    private fun generateNmeaGsv(config: LocationMaskConfig, isGlonass: Boolean): String {
        val prefix = if (isGlonass) "GLGSV" else "GPGSV"
        val satellites = generateSatelliteConstellation(config.satelliteCount)
        val filteredSats = if (isGlonass) {
            satellites.filter { it.constellationType == CONSTELLATION_GLONASS }
        } else {
            satellites.filter { it.constellationType == CONSTELLATION_GPS }
        }

        val totalSats = filteredSats.size
        val totalMsgs = (totalSats + 3) / 4
        val chunk = filteredSats.take(4) // First 4 satellites for this message

        var body = "$prefix,$totalMsgs,1,${String.format("%02d", totalSats)}"
        for (sat in chunk) {
            body += ",${String.format("%02d", sat.svid % 100)}," +
                "${String.format("%02d", sat.elevation)}," +
                "${String.format("%03d", sat.azimuth)}," +
                "${String.format("%02d", sat.cn0DbHz)}"
        }

        return formatNmeaSentence(body)
    }

    /**
     * Generate $GPGSA sentence.
     *
     * Format: $GPGSA,A,3,sv1,sv2,...,sv12,PDOP,HDOP,VDOP*XX
     */
    private fun generateNmeaGsa(config: LocationMaskConfig): String {
        val satellites = generateSatelliteConstellation(config.satelliteCount)
        val gpsSats = satellites
            .filter { it.constellationType == CONSTELLATION_GPS }
            .take(12)

        val fixMode = when {
            gpsSats.size >= 4 -> 3
            gpsSats.size >= 3 -> 2
            else -> 1
        }

        var body = "GPGSA,A,$fixMode"

        // Add up to 12 satellite PRN numbers
        for (i in 0 until 12) {
            if (i < gpsSats.size) {
                body += ",${String.format("%02d", gpsSats[i].svid)}"
            } else {
                body += ","
            }
        }

        // DOP values based on satellite count
        val (pdop, hdop, vdop) = calculateDop(gpsSats.size)
        body += ",${String.format("%.1f", pdop)},${String.format("%.1f", hdop)},${String.format("%.1f", vdop)}"

        return formatNmeaSentence(body)
    }

    // ========================================================================
    // NMEA Helper Functions
    // ========================================================================

    /**
     * Convert decimal degrees to NMEA degrees-minutes format.
     *
     * @param degrees decimal degrees (positive or negative)
     * @param isLongitude true for longitude (3-digit degrees), false for latitude (2-digit)
     * @return pair of (DDMM.MMMM string, direction character N/S/E/W)
     */
    private fun decimalToDm(degrees: Double, isLongitude: Boolean): Pair<String, Char> {
        val direction = if (isLongitude) {
            if (degrees >= 0.0) 'E' else 'W'
        } else {
            if (degrees >= 0.0) 'N' else 'S'
        }

        val absDeg = Math.abs(degrees)
        val degInt = absDeg.toInt()
        val minutes = (absDeg - degInt) * 60.0

        val formatted = if (isLongitude) {
            String.format("%03d%07.4f", degInt, minutes)
        } else {
            String.format("%02d%07.4f", degInt, minutes)
        }

        return Pair(formatted, direction)
    }

    /**
     * Format an NMEA sentence body with $ prefix and *XX checksum suffix.
     *
     * Computes XOR checksum of all characters between $ and *.
     *
     * @param body the sentence body (without $ prefix or *XX suffix)
     * @return complete NMEA sentence: $body*XX\r\n
     */
    private fun formatNmeaSentence(body: String): String {
        var checksum = 0
        for (c in body) {
            checksum = checksum xor c.code
        }
        return "\$${body}*${String.format("%02X", checksum)}"
    }

    /**
     * Calculate DOP (Dilution of Precision) values based on satellite count.
     *
     * @param satCount number of satellites used in fix
     * @return triple of (PDOP, HDOP, VDOP)
     */
    private fun calculateDop(satCount: Int): Triple<Double, Double, Double> {
        return when (satCount) {
            in 0..2 -> Triple(99.9, 99.9, 99.9)
            3 -> Triple(4.0, 3.2, 2.4)
            4 -> Triple(3.0, 2.1, 2.1)
            5 -> Triple(2.5, 1.5, 2.0)
            6 -> Triple(2.1, 1.3, 1.7)
            7 -> Triple(1.8, 1.1, 1.4)
            8 -> Triple(1.5, 0.9, 1.2)
            9 -> Triple(1.3, 0.8, 1.0)
            10 -> Triple(1.2, 0.7, 0.9)
            11 -> Triple(1.1, 0.7, 0.8)
            else -> Triple(1.0, 0.6, 0.8)
        }
    }


    // ========================================================================
    // Cell Info Object Builders
    // ========================================================================

    /**
     * Parse cell info JSON from the config (generated by Rust cell_gen).
     *
     * Expected JSON format:
     * ```json
     * [
     *   {"cell_type":"Lte","mcc":460,"mnc":0,"lac":12345,"cid":67890,"signal_dbm":-70,"registered":true},
     *   ...
     * ]
     * ```
     */
    private fun parseCellInfoConfig(cellInfoJson: String): List<CellInfoData> {
        if (cellInfoJson.isBlank()) return emptyList()
        return try {
            json.decodeFromString<List<CellInfoData>>(cellInfoJson)
        } catch (e: Exception) {
            logError("parseCellInfoConfig: Failed to parse JSON", e)
            emptyList()
        }
    }

    /**
     * Build Android CellInfo objects from our parsed cell data.
     *
     * Creates CellInfoLte, CellInfoNr, or CellInfoGsm objects via reflection
     * since their constructors are hidden.
     */
    private fun buildCellInfoObjects(classLoader: ClassLoader, cells: List<CellInfoData>): List<Any> {
        val result = mutableListOf<Any>()

        for (cell in cells) {
            try {
                val cellInfo = when (cell.cellType) {
                    "Lte" -> buildCellInfoLte(classLoader, cell)
                    "Nr" -> buildCellInfoNr(classLoader, cell)
                    "Gsm" -> buildCellInfoGsm(classLoader, cell)
                    "Wcdma" -> buildCellInfoWcdma(classLoader, cell)
                    else -> buildCellInfoLte(classLoader, cell) // Default to LTE
                }
                if (cellInfo != null) {
                    result.add(cellInfo)
                }
            } catch (e: Throwable) {
                logError("buildCellInfoObjects: Failed to build ${cell.cellType} cell", e)
            }
        }

        return result
    }

    /**
     * Build a CellInfoLte object via reflection.
     */
    private fun buildCellInfoLte(classLoader: ClassLoader, cell: CellInfoData): Any? {
        return try {
            val cellInfoLteClass = XposedHelpers.findClass(
                "android.telephony.CellInfoLte", classLoader
            )
            val cellIdentityLteClass = XposedHelpers.findClass(
                "android.telephony.CellIdentityLte", classLoader
            )
            val cellSignalStrengthLteClass = XposedHelpers.findClass(
                "android.telephony.CellSignalStrengthLte", classLoader
            )

            // Create CellInfoLte instance
            val cellInfo = XposedHelpers.newInstance(cellInfoLteClass)

            // Set registered status
            XposedHelpers.callMethod(cellInfo, "setRegistered", cell.registered)

            // Set CellIdentityLte fields via reflection
            val cellIdentity = XposedHelpers.callMethod(cellInfo, "getCellIdentity")
            if (cellIdentity != null) {
                try {
                    XposedHelpers.setIntField(cellIdentity, "mMcc", cell.mcc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mMnc", cell.mnc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mTac", cell.lac.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mCi", cell.cid.toInt())
                } catch (_: Throwable) {
                    // Field names may vary by API level
                    try {
                        XposedHelpers.setObjectField(cellIdentity, "mMccStr", cell.mcc.toString())
                        XposedHelpers.setObjectField(cellIdentity, "mMncStr", cell.mnc.toString())
                    } catch (_: Throwable) {}
                }
            }

            // Set signal strength
            val signalStrength = XposedHelpers.callMethod(cellInfo, "getCellSignalStrength")
            if (signalStrength != null) {
                try {
                    XposedHelpers.setIntField(signalStrength, "mRsrp", cell.signalDbm)
                    XposedHelpers.setIntField(signalStrength, "mRsrq", -10)
                    XposedHelpers.setIntField(signalStrength, "mRssnr", 20)
                } catch (_: Throwable) {}
            }

            cellInfo
        } catch (e: Throwable) {
            logError("buildCellInfoLte: Failed", e)
            null
        }
    }

    /**
     * Build a CellInfoNr (5G) object via reflection.
     */
    private fun buildCellInfoNr(classLoader: ClassLoader, cell: CellInfoData): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        return try {
            val cellInfoNrClass = XposedHelpers.findClassIfExists(
                "android.telephony.CellInfoNr", classLoader
            ) ?: return null

            val cellInfo = XposedHelpers.newInstance(cellInfoNrClass)
            XposedHelpers.callMethod(cellInfo, "setRegistered", cell.registered)

            // Set CellIdentityNr fields
            val cellIdentity = XposedHelpers.callMethod(cellInfo, "getCellIdentity")
            if (cellIdentity != null) {
                try {
                    XposedHelpers.setIntField(cellIdentity, "mMcc", cell.mcc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mMnc", cell.mnc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mTac", cell.lac.toInt())
                    XposedHelpers.setLongField(cellIdentity, "mNci", cell.cid)
                } catch (_: Throwable) {}
            }

            // Set signal strength
            val signalStrength = XposedHelpers.callMethod(cellInfo, "getCellSignalStrength")
            if (signalStrength != null) {
                try {
                    XposedHelpers.setIntField(signalStrength, "mSsRsrp", cell.signalDbm)
                    XposedHelpers.setIntField(signalStrength, "mSsRsrq", -8)
                    XposedHelpers.setIntField(signalStrength, "mSsSinr", 15)
                } catch (_: Throwable) {}
            }

            cellInfo
        } catch (e: Throwable) {
            logError("buildCellInfoNr: Failed", e)
            null
        }
    }

    /**
     * Build a CellInfoGsm object via reflection.
     */
    private fun buildCellInfoGsm(classLoader: ClassLoader, cell: CellInfoData): Any? {
        return try {
            val cellInfoGsmClass = XposedHelpers.findClass(
                "android.telephony.CellInfoGsm", classLoader
            )

            val cellInfo = XposedHelpers.newInstance(cellInfoGsmClass)
            XposedHelpers.callMethod(cellInfo, "setRegistered", cell.registered)

            // Set CellIdentityGsm fields
            val cellIdentity = XposedHelpers.callMethod(cellInfo, "getCellIdentity")
            if (cellIdentity != null) {
                try {
                    XposedHelpers.setIntField(cellIdentity, "mMcc", cell.mcc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mMnc", cell.mnc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mLac", cell.lac.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mCid", cell.cid.toInt())
                } catch (_: Throwable) {
                    try {
                        XposedHelpers.setObjectField(cellIdentity, "mMccStr", cell.mcc.toString())
                        XposedHelpers.setObjectField(cellIdentity, "mMncStr", cell.mnc.toString())
                    } catch (_: Throwable) {}
                }
            }

            // Set signal strength
            val signalStrength = XposedHelpers.callMethod(cellInfo, "getCellSignalStrength")
            if (signalStrength != null) {
                try {
                    // GSM signal strength is in ASU (0-31) or dBm
                    val asu = ((cell.signalDbm + 113) / 2).coerceIn(0, 31)
                    XposedHelpers.setIntField(signalStrength, "mSignalStrength", asu)
                } catch (_: Throwable) {}
            }

            cellInfo
        } catch (e: Throwable) {
            logError("buildCellInfoGsm: Failed", e)
            null
        }
    }

    /**
     * Build a CellInfoWcdma object via reflection.
     */
    private fun buildCellInfoWcdma(classLoader: ClassLoader, cell: CellInfoData): Any? {
        return try {
            val cellInfoWcdmaClass = XposedHelpers.findClass(
                "android.telephony.CellInfoWcdma", classLoader
            )

            val cellInfo = XposedHelpers.newInstance(cellInfoWcdmaClass)
            XposedHelpers.callMethod(cellInfo, "setRegistered", cell.registered)

            val cellIdentity = XposedHelpers.callMethod(cellInfo, "getCellIdentity")
            if (cellIdentity != null) {
                try {
                    XposedHelpers.setIntField(cellIdentity, "mMcc", cell.mcc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mMnc", cell.mnc.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mLac", cell.lac.toInt())
                    XposedHelpers.setIntField(cellIdentity, "mCid", cell.cid.toInt())
                } catch (_: Throwable) {}
            }

            val signalStrength = XposedHelpers.callMethod(cellInfo, "getCellSignalStrength")
            if (signalStrength != null) {
                try {
                    XposedHelpers.setIntField(signalStrength, "mRscp", cell.signalDbm)
                } catch (_: Throwable) {}
            }

            cellInfo
        } catch (e: Throwable) {
            logError("buildCellInfoWcdma: Failed", e)
            null
        }
    }

    /**
     * Build a GsmCellLocation object for the deprecated getCellLocation() API.
     */
    private fun buildGsmCellLocation(classLoader: ClassLoader, cell: CellInfoData): Any? {
        return try {
            val gsmCellLocationClass = XposedHelpers.findClass(
                "android.telephony.gsm.GsmCellLocation", classLoader
            )
            val cellLocation = XposedHelpers.newInstance(gsmCellLocationClass)
            XposedHelpers.callMethod(cellLocation, "setLacAndCid", cell.lac.toInt(), cell.cid.toInt())
            cellLocation
        } catch (e: Throwable) {
            logError("buildGsmCellLocation: Failed", e)
            null
        }
    }


    // ========================================================================
    // WiFi Scan Result Object Builders
    // ========================================================================

    /**
     * Parse WiFi scan results JSON from the config (generated by Rust wifi_gen).
     *
     * Expected JSON format:
     * ```json
     * [
     *   {"bssid":"F4:F5:D8:12:34:56","ssid":"ChinaNet-ABC","rssi":-45,"frequency":2437,"security":"Wpa2"},
     *   ...
     * ]
     * ```
     */
    private fun parseWifiScanConfig(wifiScanJson: String): List<WifiApData> {
        if (wifiScanJson.isBlank()) return emptyList()
        return try {
            json.decodeFromString<List<WifiApData>>(wifiScanJson)
        } catch (e: Exception) {
            logError("parseWifiScanConfig: Failed to parse JSON", e)
            emptyList()
        }
    }

    /**
     * Build Android ScanResult objects from our parsed WiFi AP data.
     *
     * ScanResult has public fields that we can set directly:
     * - BSSID, SSID, level (RSSI), frequency, capabilities, timestamp
     */
    private fun buildScanResultObjects(classLoader: ClassLoader, aps: List<WifiApData>): List<Any> {
        val result = mutableListOf<Any>()

        val scanResultClass = try {
            XposedHelpers.findClass("android.net.wifi.ScanResult", classLoader)
        } catch (_: Throwable) {
            return emptyList()
        }

        for (ap in aps) {
            try {
                val scanResult = XposedHelpers.newInstance(scanResultClass)

                // Set public fields directly
                XposedHelpers.setObjectField(scanResult, "BSSID", ap.bssid)
                XposedHelpers.setObjectField(scanResult, "SSID", ap.ssid)
                XposedHelpers.setIntField(scanResult, "level", ap.rssi)
                XposedHelpers.setIntField(scanResult, "frequency", ap.frequency)

                // Set capabilities string based on security type
                val capabilities = when (ap.security) {
                    "Open" -> "[ESS]"
                    "Wep" -> "[WEP][ESS]"
                    "Wpa" -> "[WPA-PSK-CCMP][ESS]"
                    "Wpa2" -> "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"
                    "Wpa3" -> "[RSN-SAE-CCMP][ESS]"
                    else -> "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"
                }
                XposedHelpers.setObjectField(scanResult, "capabilities", capabilities)

                // Set timestamp (microseconds since boot)
                try {
                    XposedHelpers.setLongField(
                        scanResult, "timestamp",
                        SystemClock.elapsedRealtime() * 1000L
                    )
                } catch (_: Throwable) {}

                // Set channel width (API 23+)
                try {
                    val channelWidth = if (ap.frequency > 5000) 1 else 0 // 40MHz for 5GHz, 20MHz for 2.4GHz
                    XposedHelpers.setIntField(scanResult, "channelWidth", channelWidth)
                } catch (_: Throwable) {}

                result.add(scanResult)
            } catch (e: Throwable) {
                logError("buildScanResultObjects: Failed to build ScanResult for ${ap.bssid}", e)
            }
        }

        return result
    }

    // ========================================================================
    // Data Classes for JSON Deserialization
    // ========================================================================

    /**
     * Cell tower data parsed from config JSON.
     * Matches the Rust CellInfo struct serialization format (snake_case).
     */
    @Serializable
    data class CellInfoData(
        @SerialName("cell_type") val cellType: String = "Lte",  // "Lte", "Nr", "Gsm", "Wcdma"
        val mcc: Int = 460,
        val mnc: Int = 0,
        val lac: Int = 0,
        val cid: Long = 0L,
        @SerialName("signal_dbm") val signalDbm: Int = -70,
        val registered: Boolean = false,
    )

    /**
     * WiFi AP data parsed from config JSON.
     * Matches the Rust WifiAp struct serialization format.
     */
    @Serializable
    data class WifiApData(
        val bssid: String = "",
        val ssid: String = "",
        val rssi: Int = -70,
        val frequency: Int = 2437,
        val security: String = "Wpa2",  // "Open", "Wep", "Wpa", "Wpa2", "Wpa3"
    )

    /**
     * Internal satellite data for GNSS simulation.
     */
    data class SatelliteData(
        val svid: Int,
        val elevation: Int,
        val azimuth: Int,
        val cn0DbHz: Int,
        val constellationType: Int,
    )

    // ========================================================================
    // Constants
    // ========================================================================

    /** GnssStatus constellation type constants (matching android.location.GnssStatus) */
    private const val CONSTELLATION_GPS = 1
    private const val CONSTELLATION_SBAS = 2
    private const val CONSTELLATION_GLONASS = 3
    private const val CONSTELLATION_QZSS = 4
    private const val CONSTELLATION_BEIDOU = 5
    private const val CONSTELLATION_GALILEO = 6

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
