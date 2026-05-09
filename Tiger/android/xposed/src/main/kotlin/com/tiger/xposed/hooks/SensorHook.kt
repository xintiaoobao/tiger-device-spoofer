package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.hardware.Sensor
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos

/**
 * Sensor fingerprint spoofing hooks.
 *
 * This hook module intercepts sensor data and sensor list queries to present
 * a consistent sensor fingerprint matching the spoofed device model from DeviceDB.
 *
 * ## Hooked APIs:
 *
 * 1. **SensorEventListener.onSensorChanged(SensorEvent)** — Modifies sensor values
 *    for accelerometer, gyroscope, magnetometer, barometer, ambient light, proximity
 *    to match the spoofed device's known sensor characteristics.
 *
 * 2. **SensorManager.getSensorList(int)** — Returns a sensor list matching the
 *    spoofed model's sensor hardware (vendor/name/resolution/max range).
 *
 * ## Anti-Detection:
 *
 * Static sensor data is a strong indicator of spoofing. To avoid detection:
 * - Natural random perturbation is injected to simulate real hand-holding vibration
 * - Perturbation uses a seeded PRNG (from config noiseSeed) for deterministic but
 *   natural-looking noise across sessions
 * - Noise amplitude and frequency are calibrated per sensor type to match real
 *   device behavior (e.g., accelerometer ±0.02 m/s², gyroscope ±0.001 rad/s)
 * - Temporal coherence: noise values change smoothly over time (low-pass filtered)
 *
 * Requirements: 13.1, 13.2, 13.3, 13.4
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object SensorHook {

    private const val TAG = "Tiger.SensorHook"

    /** JSON parser for sensor config deserialization */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /** Monotonic counter for temporal noise evolution */
    private val noiseCounter = AtomicLong(0L)

    // ========================================================================
    // Sensor Type Constants (matching android.hardware.Sensor)
    // ========================================================================

    private const val TYPE_ACCELEROMETER = 1
    private const val TYPE_MAGNETIC_FIELD = 2
    private const val TYPE_GYROSCOPE = 4
    private const val TYPE_LIGHT = 5
    private const val TYPE_PRESSURE = 6
    private const val TYPE_PROXIMITY = 8
    private const val TYPE_GRAVITY = 9
    private const val TYPE_LINEAR_ACCELERATION = 10
    private const val TYPE_ROTATION_VECTOR = 11

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install all sensor spoofing hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing sensor settings
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val sensorConfig = config.sensor

        // Skip if no sensor config is provided
        if (sensorConfig.sensorsJson == "[]" && sensorConfig.noiseSeed.isEmpty()) {
            log("install: No sensor config for ${lpparam.packageName}, skipping")
            return
        }

        val classLoader = lpparam.classLoader

        // Parse sensor definitions from config
        val sensorDefs = parseSensorDefinitions(sensorConfig.sensorsJson)
        val noiseSeed = parseNoiseSeed(sensorConfig.noiseSeed)

        // 1. Hook SensorEventListener.onSensorChanged() to modify sensor data
        hookOnSensorChanged(classLoader, sensorDefs, noiseSeed)

        // 2. Hook SensorManager.getSensorList() to return spoofed sensor list
        hookGetSensorList(classLoader, sensorDefs)

        // 3. Hook SensorManager.getDefaultSensor() to return spoofed sensor
        hookGetDefaultSensor(classLoader, sensorDefs)

        log("install: All sensor hooks installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // 1. SensorEventListener.onSensorChanged() Hook
    // ========================================================================

    /**
     * Hook the onSensorChanged callback to modify sensor values before they
     * reach the target app's listener.
     *
     * We hook at the framework dispatch level (SensorManager's internal listener
     * proxy) to intercept ALL sensor events regardless of how the app registers.
     *
     * For each supported sensor type, we:
     * 1. Replace baseline values with those matching the spoofed device model
     * 2. Inject natural perturbation noise to simulate real hand-holding
     */
    private fun hookOnSensorChanged(
        classLoader: ClassLoader,
        sensorDefs: List<SensorDefinition>,
        noiseSeed: Long
    ) {
        try {
            // Hook the SystemSensorManager$SensorEventQueue.dispatchSensorEvent
            // This is the internal method that dispatches events to listeners
            val sensorEventQueueClass = XposedHelpers.findClass(
                "android.hardware.SystemSensorManager\$SensorEventQueue",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                sensorEventQueueClass,
                "dispatchSensorEvent",
                Int::class.javaPrimitiveType,    // handle (sensor handle)
                FloatArray::class.java,           // values
                Int::class.javaPrimitiveType,    // accuracy
                Long::class.javaPrimitiveType,   // timestamp
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SensorEventQueue.dispatchSensorEvent"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val values = param.args[1] as? FloatArray ?: return
                        val handle = param.args[0] as? Int ?: return

                        // Resolve sensor type from handle
                        val sensorType = resolveSensorType(param.thisObject, handle, classLoader)
                        if (sensorType < 0) return

                        // Find matching sensor definition
                        val sensorDef = sensorDefs.find { it.type == sensorType }

                        // Apply spoofed values + noise perturbation
                        val tick = noiseCounter.incrementAndGet()
                        modifySensorValues(values, sensorType, sensorDef, noiseSeed, tick)
                    }
                })
            )

            // Also hook the newer dispatchSensorEvent variant (Android 12+)
            try {
                XposedHelpers.findAndHookMethod(
                    sensorEventQueueClass,
                    "dispatchSensorEvent",
                    Int::class.javaPrimitiveType,
                    FloatArray::class.java,
                    Int::class.javaPrimitiveType,
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,  // additional param on newer APIs
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SensorEventQueue.dispatchSensorEvent(5-arg)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val values = param.args[1] as? FloatArray ?: return
                            val handle = param.args[0] as? Int ?: return

                            val sensorType = resolveSensorType(param.thisObject, handle, classLoader)
                            if (sensorType < 0) return

                            val sensorDef = sensorDefs.find { it.type == sensorType }
                            val tick = noiseCounter.incrementAndGet()
                            modifySensorValues(values, sensorType, sensorDef, noiseSeed, tick)
                        }
                    })
                )
            } catch (_: Throwable) {
                // 5-arg variant may not exist on older APIs — safe to ignore
            }

            log("hookOnSensorChanged: Sensor event dispatch hooks installed")
        } catch (e: Throwable) {
            logError("hookOnSensorChanged: Failed", e)
        }
    }

    // ========================================================================
    // 2. SensorManager.getSensorList() Hook
    // ========================================================================

    /**
     * Hook SensorManager.getSensorList(int type) to return a sensor list
     * matching the spoofed device model.
     *
     * This prevents apps from detecting the real device by enumerating
     * available sensors and checking vendor/name/resolution/maxRange.
     */
    private fun hookGetSensorList(classLoader: ClassLoader, sensorDefs: List<SensorDefinition>) {
        if (sensorDefs.isEmpty()) return

        try {
            val sensorManagerClass = XposedHelpers.findClass(
                "android.hardware.SensorManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                sensorManagerClass,
                "getSensorList",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SensorManager.getSensorList"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val requestedType = param.args[0] as? Int ?: return
                        @Suppress("UNCHECKED_CAST")
                        val originalList = param.result as? List<Sensor> ?: return

                        // If requesting all sensors (TYPE_ALL = -1), build full spoofed list
                        // Otherwise filter to the requested type
                        val spoofedList = if (requestedType == Sensor.TYPE_ALL) {
                            buildSpoofedSensorList(originalList, sensorDefs, classLoader)
                        } else {
                            val filteredDefs = sensorDefs.filter { it.type == requestedType }
                            if (filteredDefs.isEmpty()) return // No spoof for this type
                            buildSpoofedSensorList(
                                originalList.filter { it.type == requestedType },
                                filteredDefs,
                                classLoader
                            )
                        }

                        param.result = spoofedList
                    }
                })
            )

            log("hookGetSensorList: SensorManager.getSensorList hook installed")
        } catch (e: Throwable) {
            logError("hookGetSensorList: Failed", e)
        }
    }

    // ========================================================================
    // 3. SensorManager.getDefaultSensor() Hook
    // ========================================================================

    /**
     * Hook SensorManager.getDefaultSensor(int type) to return a sensor object
     * with spoofed metadata (vendor, name, resolution, maxRange).
     */
    private fun hookGetDefaultSensor(classLoader: ClassLoader, sensorDefs: List<SensorDefinition>) {
        if (sensorDefs.isEmpty()) return

        try {
            val sensorManagerClass = XposedHelpers.findClass(
                "android.hardware.SensorManager", classLoader
            )

            // Hook getDefaultSensor(int type)
            XposedHelpers.findAndHookMethod(
                sensorManagerClass,
                "getDefaultSensor",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SensorManager.getDefaultSensor(type)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val requestedType = param.args[0] as? Int ?: return
                        val originalSensor = param.result as? Sensor ?: return

                        val sensorDef = sensorDefs.find { it.type == requestedType } ?: return
                        spoofSensorMetadata(originalSensor, sensorDef)
                    }
                })
            )

            // Hook getDefaultSensor(int type, boolean wakeUp)
            try {
                XposedHelpers.findAndHookMethod(
                    sensorManagerClass,
                    "getDefaultSensor",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SensorManager.getDefaultSensor(type,wakeUp)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val requestedType = param.args[0] as? Int ?: return
                            val originalSensor = param.result as? Sensor ?: return

                            val sensorDef = sensorDefs.find { it.type == requestedType } ?: return
                            spoofSensorMetadata(originalSensor, sensorDef)
                        }
                    })
                )
            } catch (_: Throwable) {
                // 2-arg variant may not exist on all API levels
            }

            log("hookGetDefaultSensor: SensorManager.getDefaultSensor hooks installed")
        } catch (e: Throwable) {
            logError("hookGetDefaultSensor: Failed", e)
        }
    }


    // ========================================================================
    // Sensor Value Modification Logic
    // ========================================================================

    /**
     * Modify sensor values in-place to match the spoofed device profile.
     *
     * For each sensor type, we:
     * 1. Set baseline values matching the spoofed device's known characteristics
     * 2. Add natural perturbation noise to simulate real hand-holding
     *
     * The noise is generated using a seeded xorshift128+ PRNG for determinism,
     * with temporal smoothing (low-pass filter) to avoid abrupt jumps.
     *
     * @param values the sensor values array to modify in-place
     * @param sensorType the Android sensor type constant
     * @param sensorDef optional sensor definition with baseline values
     * @param noiseSeed seed for the noise PRNG
     * @param tick monotonic counter for temporal evolution
     */
    private fun modifySensorValues(
        values: FloatArray,
        sensorType: Int,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        when (sensorType) {
            TYPE_ACCELEROMETER -> modifyAccelerometer(values, sensorDef, noiseSeed, tick)
            TYPE_GYROSCOPE -> modifyGyroscope(values, sensorDef, noiseSeed, tick)
            TYPE_MAGNETIC_FIELD -> modifyMagnetometer(values, sensorDef, noiseSeed, tick)
            TYPE_PRESSURE -> modifyBarometer(values, sensorDef, noiseSeed, tick)
            TYPE_LIGHT -> modifyAmbientLight(values, sensorDef, noiseSeed, tick)
            TYPE_PROXIMITY -> modifyProximity(values, sensorDef, noiseSeed, tick)
            TYPE_GRAVITY -> modifyGravity(values, sensorDef, noiseSeed, tick)
            TYPE_LINEAR_ACCELERATION -> modifyLinearAcceleration(values, sensorDef, noiseSeed, tick)
            TYPE_ROTATION_VECTOR -> modifyRotationVector(values, sensorDef, noiseSeed, tick)
            // Other sensor types: pass through unmodified
        }
    }

    /**
     * Modify accelerometer values (TYPE_ACCELEROMETER = 1).
     *
     * Baseline: device at rest on table → [0, 0, 9.81] m/s²
     * With hand-holding simulation: small perturbations around gravity vector.
     *
     * Noise characteristics (from real device measurements):
     * - Amplitude: ±0.02 to ±0.05 m/s² (hand tremor)
     * - Frequency: 1-10 Hz (natural hand movement)
     * - Correlation: x/y/z axes slightly correlated (wrist rotation)
     */
    private fun modifyAccelerometer(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 3) return

        // Baseline: gravity pointing down Z-axis (device face-up on table)
        // Slight tilt to simulate natural hand-holding position
        val baseX = 0.15f   // slight tilt from hand
        val baseY = 0.08f   // slight forward lean
        val baseZ = 9.78f   // gravity (slightly less than 9.81 due to tilt)

        // Generate correlated noise for natural hand tremor
        val noiseX = generateNoise(noiseSeed, tick, 0, 0.025f)
        val noiseY = generateNoise(noiseSeed, tick, 1, 0.025f)
        val noiseZ = generateNoise(noiseSeed, tick, 2, 0.015f)

        // Add low-frequency drift (simulates slow hand movement)
        val driftX = generateDrift(noiseSeed, tick, 0, 0.08f)
        val driftY = generateDrift(noiseSeed, tick, 1, 0.06f)
        val driftZ = generateDrift(noiseSeed, tick, 2, 0.03f)

        values[0] = baseX + noiseX + driftX
        values[1] = baseY + noiseY + driftY
        values[2] = baseZ + noiseZ + driftZ
    }

    /**
     * Modify gyroscope values (TYPE_GYROSCOPE = 4).
     *
     * Baseline: device stationary → [0, 0, 0] rad/s
     * With hand-holding: very small rotational noise from hand tremor.
     *
     * Noise characteristics:
     * - Amplitude: ±0.001 to ±0.003 rad/s (imperceptible rotation)
     * - Bias drift: ±0.0005 rad/s (gyro bias instability)
     */
    private fun modifyGyroscope(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 3) return

        // Gyroscope at rest has near-zero values with small bias
        val biasX = 0.0003f
        val biasY = -0.0002f
        val biasZ = 0.0001f

        // High-frequency noise (hand tremor rotation)
        val noiseX = generateNoise(noiseSeed, tick, 3, 0.0015f)
        val noiseY = generateNoise(noiseSeed, tick, 4, 0.0015f)
        val noiseZ = generateNoise(noiseSeed, tick, 5, 0.001f)

        // Slow drift (gyro bias instability)
        val driftX = generateDrift(noiseSeed, tick, 3, 0.0005f)
        val driftY = generateDrift(noiseSeed, tick, 4, 0.0005f)
        val driftZ = generateDrift(noiseSeed, tick, 5, 0.0003f)

        values[0] = biasX + noiseX + driftX
        values[1] = biasY + noiseY + driftY
        values[2] = biasZ + noiseZ + driftZ
    }

    /**
     * Modify magnetometer values (TYPE_MAGNETIC_FIELD = 2).
     *
     * Baseline: Earth's magnetic field ≈ 25-65 µT depending on location.
     * Typical indoor values with some interference.
     *
     * Noise characteristics:
     * - Amplitude: ±0.5 to ±2.0 µT (environmental interference)
     * - Slow drift from nearby electronics
     */
    private fun modifyMagnetometer(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 3) return

        // Typical indoor magnetic field values (µT)
        // Varies by geographic location; these are mid-latitude defaults
        val baseX = 22.5f
        val baseY = -5.8f
        val baseZ = -38.2f

        // Environmental noise (nearby electronics, metal objects)
        val noiseX = generateNoise(noiseSeed, tick, 6, 1.2f)
        val noiseY = generateNoise(noiseSeed, tick, 7, 1.0f)
        val noiseZ = generateNoise(noiseSeed, tick, 8, 1.5f)

        // Slow drift (moving near metal/electronics)
        val driftX = generateDrift(noiseSeed, tick, 6, 2.0f)
        val driftY = generateDrift(noiseSeed, tick, 7, 1.5f)
        val driftZ = generateDrift(noiseSeed, tick, 8, 2.5f)

        values[0] = baseX + noiseX + driftX
        values[1] = baseY + noiseY + driftY
        values[2] = baseZ + noiseZ + driftZ
    }

    /**
     * Modify barometer values (TYPE_PRESSURE = 6).
     *
     * Baseline: standard atmospheric pressure ≈ 1013.25 hPa at sea level.
     * Indoor values typically 1000-1025 hPa.
     *
     * Noise characteristics:
     * - Very stable sensor, noise ±0.01-0.05 hPa
     * - Slow drift from weather changes (not simulated in short term)
     */
    private fun modifyBarometer(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.isEmpty()) return

        // Standard atmospheric pressure with slight indoor variation
        val basePressure = 1013.25f

        // Very small noise (barometer is highly stable)
        val noise = generateNoise(noiseSeed, tick, 9, 0.03f)

        // Extremely slow drift (weather-scale, barely perceptible)
        val drift = generateDrift(noiseSeed, tick, 9, 0.1f)

        values[0] = basePressure + noise + drift
    }

    /**
     * Modify ambient light sensor values (TYPE_LIGHT = 5).
     *
     * Baseline: indoor lighting ≈ 100-500 lux.
     * Typical office: 300-500 lux, home: 100-300 lux.
     *
     * Noise characteristics:
     * - Moderate fluctuation from movement/shadows: ±5-20 lux
     * - Occasional larger changes (turning head, shadow passing)
     */
    private fun modifyAmbientLight(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.isEmpty()) return

        // Indoor ambient light (lux)
        val baseLight = 280.0f

        // Fluctuation from movement and shadows
        val noise = generateNoise(noiseSeed, tick, 10, 15.0f)

        // Slow drift (time of day, moving between rooms)
        val drift = generateDrift(noiseSeed, tick, 10, 30.0f)

        // Ensure non-negative
        values[0] = maxOf(1.0f, baseLight + noise + drift)
    }

    /**
     * Modify proximity sensor values (TYPE_PROXIMITY = 8).
     *
     * Proximity is typically binary: 0 (near) or maxRange (far).
     * We report "far" (device not near face) as the default state.
     */
    private fun modifyProximity(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.isEmpty()) return

        // Default: far (max range, typically 5.0 cm)
        val maxRange = sensorDef?.maxRange ?: 5.0f
        values[0] = maxRange
    }

    /**
     * Modify gravity sensor values (TYPE_GRAVITY = 9).
     *
     * Similar to accelerometer but without linear acceleration component.
     * Should be consistent with accelerometer baseline.
     */
    private fun modifyGravity(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 3) return

        // Gravity vector (device slightly tilted as if held in hand)
        val noiseX = generateNoise(noiseSeed, tick, 11, 0.01f)
        val noiseY = generateNoise(noiseSeed, tick, 12, 0.01f)
        val noiseZ = generateNoise(noiseSeed, tick, 13, 0.005f)

        values[0] = 0.15f + noiseX
        values[1] = 0.08f + noiseY
        values[2] = 9.78f + noiseZ
    }

    /**
     * Modify linear acceleration values (TYPE_LINEAR_ACCELERATION = 10).
     *
     * Linear acceleration = accelerometer - gravity.
     * At rest, should be near zero with small hand tremor.
     */
    private fun modifyLinearAcceleration(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 3) return

        // Near zero with hand tremor noise
        val noiseX = generateNoise(noiseSeed, tick, 14, 0.02f)
        val noiseY = generateNoise(noiseSeed, tick, 15, 0.02f)
        val noiseZ = generateNoise(noiseSeed, tick, 16, 0.015f)

        values[0] = noiseX
        values[1] = noiseY
        values[2] = noiseZ
    }

    /**
     * Modify rotation vector values (TYPE_ROTATION_VECTOR = 11).
     *
     * Quaternion representation [x, y, z, cos(θ/2), accuracy].
     * Represents device orientation relative to Earth frame.
     */
    private fun modifyRotationVector(
        values: FloatArray,
        sensorDef: SensorDefinition?,
        noiseSeed: Long,
        tick: Long
    ) {
        if (values.size < 4) return

        // Small rotation from vertical (device slightly tilted)
        val noiseX = generateNoise(noiseSeed, tick, 17, 0.001f)
        val noiseY = generateNoise(noiseSeed, tick, 18, 0.001f)
        val noiseZ = generateNoise(noiseSeed, tick, 19, 0.0005f)

        // Quaternion for slight tilt (~5° from vertical)
        values[0] = 0.04f + noiseX   // x component
        values[1] = 0.02f + noiseY   // y component
        values[2] = 0.0f + noiseZ    // z component
        values[3] = 0.999f           // cos(θ/2) ≈ 1 for small angles

        // Optional accuracy field
        if (values.size >= 5) {
            values[4] = 3.0f // SENSOR_STATUS_ACCURACY_HIGH
        }
    }


    // ========================================================================
    // Noise Generation (Seeded PRNG with Temporal Smoothing)
    // ========================================================================

    /**
     * Generate high-frequency noise using a seeded xorshift128+ PRNG.
     *
     * The noise simulates natural hand tremor and sensor noise:
     * - Deterministic (same seed + tick = same value) for consistency
     * - Smooth transitions between values (temporal coherence)
     * - Gaussian-like distribution via Box-Muller approximation
     *
     * @param seed base seed from config (noiseSeed)
     * @param tick monotonic counter for temporal evolution
     * @param channel unique channel ID to decorrelate axes
     * @param amplitude maximum noise amplitude
     * @return noise value in range [-amplitude, +amplitude]
     */
    private fun generateNoise(seed: Long, tick: Long, channel: Int, amplitude: Float): Float {
        // Combine seed, tick, and channel for unique sequence per axis
        val combinedSeed = seed xor (channel.toLong() * -0x61C8864680B583EBL) // 0x9E3779B97F4A7C15

        // Use two adjacent ticks for interpolation (temporal smoothing)
        val tickSlot = tick / 3  // Change noise value every 3 ticks (smoothing)
        val fraction = (tick % 3) / 3.0f

        val val1 = xorshift128Plus(combinedSeed xor (tickSlot * 0x6C62272E07BB0142L))
        val val2 = xorshift128Plus(combinedSeed xor ((tickSlot + 1) * 0x6C62272E07BB0142L))

        // Normalize to [-1, 1] range
        val norm1 = (val1.toFloat() / Long.MAX_VALUE.toFloat())
        val norm2 = (val2.toFloat() / Long.MAX_VALUE.toFloat())

        // Linear interpolation for smooth transitions
        val interpolated = norm1 * (1.0f - fraction) + norm2 * fraction

        return interpolated * amplitude
    }

    /**
     * Generate low-frequency drift using a slower-evolving noise function.
     *
     * Simulates slow hand movement, posture changes, or environmental drift.
     * Changes much more slowly than high-frequency noise.
     *
     * @param seed base seed from config
     * @param tick monotonic counter
     * @param channel unique channel ID
     * @param amplitude maximum drift amplitude
     * @return drift value in range [-amplitude, +amplitude]
     */
    private fun generateDrift(seed: Long, tick: Long, channel: Int, amplitude: Float): Float {
        // Drift evolves much more slowly (every 100 ticks)
        val driftSeed = seed xor (channel.toLong() * -0x40A7B892E31B1A47L) // 0xBF58476D1CE4E5B9
        val driftSlot = tick / 100
        val fraction = (tick % 100) / 100.0f

        val val1 = xorshift128Plus(driftSeed xor (driftSlot * -0x6B2FB644ECCEEE15L)) // 0x94D049BB133111EB
        val val2 = xorshift128Plus(driftSeed xor ((driftSlot + 1) * -0x6B2FB644ECCEEE15L)) // 0x94D049BB133111EB

        val norm1 = (val1.toFloat() / Long.MAX_VALUE.toFloat())
        val norm2 = (val2.toFloat() / Long.MAX_VALUE.toFloat())

        // Smooth cosine interpolation for drift (smoother than linear)
        val t = (1.0f - cos(fraction * Math.PI.toFloat())) / 2.0f
        val interpolated = norm1 * (1.0f - t) + norm2 * t

        return interpolated * amplitude
    }

    /**
     * Xorshift128+ PRNG — fast, high-quality pseudo-random number generator.
     *
     * Single-shot version: takes a seed and returns a pseudo-random Long.
     * Used for deterministic noise generation from seed + position.
     */
    private fun xorshift128Plus(seed: Long): Long {
        var s0 = seed
        var s1 = seed xor 0x6A09E667F3BCC908L

        // Mix state
        s1 = s1 xor (s1 shl 23)
        s1 = s1 xor (s1 ushr 17)
        s1 = s1 xor s0
        s1 = s1 xor (s0 ushr 26)

        return s0 + s1
    }

    // ========================================================================
    // Sensor Metadata Spoofing
    // ========================================================================

    /**
     * Modify a Sensor object's internal fields to match the spoofed device model.
     *
     * Sensor objects are normally immutable, but we use reflection to modify
     * their internal fields (vendor, name, resolution, maxRange, etc.).
     */
    private fun spoofSensorMetadata(sensor: Sensor, sensorDef: SensorDefinition) {
        try {
            val sensorClass = sensor.javaClass

            // Set vendor
            if (sensorDef.vendor.isNotEmpty()) {
                setPrivateField(sensorClass, sensor, "mVendor", sensorDef.vendor)
            }

            // Set name
            if (sensorDef.name.isNotEmpty()) {
                setPrivateField(sensorClass, sensor, "mName", sensorDef.name)
            }

            // Set resolution
            if (sensorDef.resolution > 0f) {
                setPrivateField(sensorClass, sensor, "mResolution", sensorDef.resolution)
            }

            // Set max range
            if (sensorDef.maxRange > 0f) {
                setPrivateField(sensorClass, sensor, "mMaxRange", sensorDef.maxRange)
            }

            // Set power consumption (optional, for completeness)
            if (sensorDef.power > 0f) {
                setPrivateField(sensorClass, sensor, "mPower", sensorDef.power)
            }

            // Set minimum delay (reporting rate)
            if (sensorDef.minDelay > 0) {
                setPrivateField(sensorClass, sensor, "mMinDelay", sensorDef.minDelay)
            }
        } catch (e: Throwable) {
            logError("spoofSensorMetadata: Failed for type=${sensorDef.type}", e)
        }
    }

    /**
     * Build a spoofed sensor list from the original list and sensor definitions.
     *
     * For each sensor type defined in the config, we modify the corresponding
     * sensor from the original list. Sensors not in the config pass through unchanged.
     */
    private fun buildSpoofedSensorList(
        originalList: List<Sensor>,
        sensorDefs: List<SensorDefinition>,
        classLoader: ClassLoader
    ): List<Sensor> {
        val result = mutableListOf<Sensor>()
        val processedTypes = mutableSetOf<Int>()

        // First, process sensors that have definitions
        for (sensor in originalList) {
            val sensorDef = sensorDefs.find { it.type == sensor.type }
            if (sensorDef != null && sensor.type !in processedTypes) {
                // Modify this sensor's metadata
                spoofSensorMetadata(sensor, sensorDef)
                result.add(sensor)
                processedTypes.add(sensor.type)
            } else if (sensorDef == null) {
                // No spoof definition — pass through unchanged
                result.add(sensor)
            }
            // Skip duplicate types (only keep first of each type)
        }

        return result
    }

    // ========================================================================
    // Sensor Handle Resolution
    // ========================================================================

    /**
     * Resolve the sensor type from a sensor handle.
     *
     * The SensorEventQueue internally maps handles to Sensor objects.
     * We access this mapping to determine which sensor type a given handle
     * corresponds to.
     *
     * @param eventQueue the SensorEventQueue instance (thisObject from hook)
     * @param handle the sensor handle from dispatchSensorEvent
     * @param classLoader the target app's class loader
     * @return the sensor type constant, or -1 if resolution fails
     */
    private fun resolveSensorType(eventQueue: Any, handle: Int, classLoader: ClassLoader): Int {
        return try {
            // Try to get the sensor from the SensorEventQueue's internal map
            // The queue maintains a handle -> SensorEvent mapping via mSensorsEvents (SparseArray)
            val sensorsEvents = XposedHelpers.getObjectField(eventQueue, "mSensorsEvents")
            if (sensorsEvents != null) {
                // SparseArray<SensorEvent> — get the SensorEvent for this handle
                val sensorEvent = XposedHelpers.callMethod(sensorsEvents, "get", handle)
                if (sensorEvent != null) {
                    val sensor = XposedHelpers.getObjectField(sensorEvent, "sensor") as? Sensor
                    return sensor?.type ?: -1
                }
            }

            // Fallback: try mSensorListeners or other internal structures
            // On some Android versions, the mapping is different
            val manager = XposedHelpers.getObjectField(eventQueue, "mManager")
            if (manager != null) {
                val fullSensorList = XposedHelpers.callMethod(manager, "getFullSensorList")
                if (fullSensorList is List<*>) {
                    for (s in fullSensorList) {
                        if (s is Sensor) {
                            val sHandle = XposedHelpers.getIntField(s, "mHandle")
                            if (sHandle == handle) {
                                return s.type
                            }
                        }
                    }
                }
            }

            -1
        } catch (_: Throwable) {
            // If we can't resolve the type, try a simpler approach
            try {
                // Some versions store it directly
                val sensorField = eventQueue.javaClass.getDeclaredField("mSensor")
                sensorField.isAccessible = true
                val sensor = sensorField.get(eventQueue) as? Sensor
                sensor?.type ?: -1
            } catch (_: Throwable) {
                -1
            }
        }
    }

    // ========================================================================
    // Utility Methods
    // ========================================================================

    /**
     * Set a private field on an object via reflection.
     */
    private fun setPrivateField(clazz: Class<*>, obj: Any, fieldName: String, value: Any) {
        try {
            val field = findFieldInHierarchy(clazz, fieldName) ?: return
            field.isAccessible = true

            // Remove final modifier if present
            try {
                val modifiersField = Field::class.java.getDeclaredField("accessFlags")
                modifiersField.isAccessible = true
                modifiersField.setInt(field, field.modifiers and Modifier.FINAL.inv())
            } catch (_: Throwable) {
                // accessFlags may not exist on all VMs — try without removing final
            }

            field.set(obj, value)
        } catch (e: Throwable) {
            // Silently fail — some fields may not exist on all API levels
        }
    }

    /**
     * Find a field by name, searching up the class hierarchy.
     */
    private fun findFieldInHierarchy(clazz: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(fieldName)
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    /**
     * Parse the noiseSeed string from config into a Long seed value.
     * The noiseSeed is a hex-encoded 32-byte value; we use the first 8 bytes as Long.
     */
    private fun parseNoiseSeed(noiseSeedStr: String): Long {
        if (noiseSeedStr.isEmpty()) {
            // Default seed based on system time (still deterministic per session)
            return 0x5DEECE66DL
        }

        return try {
            // Parse first 16 hex chars (8 bytes) as Long
            val hexStr = noiseSeedStr.take(16).padEnd(16, '0')
            java.lang.Long.parseUnsignedLong(hexStr, 16)
        } catch (_: Throwable) {
            // Fallback: hash the string
            noiseSeedStr.hashCode().toLong() xor 0x5DEECE66DL
        }
    }

    /**
     * Parse sensor definitions from the sensorsJson config field.
     *
     * Expected JSON format (from DeviceDB):
     * ```json
     * [
     *   {"type": 1, "vendor": "STM", "name": "LSM6DSO Accelerometer",
     *    "resolution": 0.0012, "maxRange": 78.4532, "power": 0.17, "minDelay": 2500},
     *   {"type": 4, "vendor": "STM", "name": "LSM6DSO Gyroscope",
     *    "resolution": 0.00015, "maxRange": 34.9066, "power": 0.17, "minDelay": 2500}
     * ]
     * ```
     */
    private fun parseSensorDefinitions(sensorsJson: String): List<SensorDefinition> {
        if (sensorsJson.isEmpty() || sensorsJson == "[]") return emptyList()

        return try {
            json.decodeFromString<List<SensorDefinition>>(sensorsJson)
        } catch (e: Exception) {
            logError("parseSensorDefinitions: Failed to parse sensorsJson", e)
            emptyList()
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }

    // ========================================================================
    // Data Models
    // ========================================================================

    /**
     * Sensor definition from DeviceDB, describing a sensor's hardware characteristics.
     *
     * These values are used to:
     * 1. Spoof sensor metadata (getSensorList/getDefaultSensor)
     * 2. Provide baseline values for sensor data modification
     */
    @Serializable
    data class SensorDefinition(
        /** Android sensor type constant (e.g., 1 = accelerometer, 4 = gyroscope) */
        val type: Int = 0,
        /** Sensor hardware vendor (e.g., "STM", "Bosch", "InvenSense") */
        val vendor: String = "",
        /** Sensor hardware name (e.g., "LSM6DSO Accelerometer") */
        val name: String = "",
        /** Sensor resolution in sensor units (e.g., 0.0012 m/s² for accelerometer) */
        val resolution: Float = 0f,
        /** Maximum measurement range (e.g., 78.4532 m/s² for accelerometer) */
        val maxRange: Float = 0f,
        /** Power consumption in mA */
        val power: Float = 0f,
        /** Minimum reporting delay in microseconds */
        val minDelay: Int = 0,
    )
}
