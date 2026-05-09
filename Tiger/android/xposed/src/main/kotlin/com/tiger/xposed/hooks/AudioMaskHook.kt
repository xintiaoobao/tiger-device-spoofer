package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.media.AudioManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.AudioMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Audio hardware info spoofing hooks.
 *
 * Hooks:
 * - AudioManager.getProperty(String) → return spoofed audio hardware properties
 *   - PROPERTY_OUTPUT_SAMPLE_RATE → native output sample rate (e.g., "48000")
 *   - PROPERTY_OUTPUT_FRAMES_PER_BUFFER → native output buffer size (e.g., "192")
 *   - PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED → audio source support
 *
 * Audio hardware properties are a device fingerprinting vector because different
 * SoCs and audio DACs have different native sample rates and buffer sizes:
 * - Qualcomm Snapdragon: typically 48000 Hz, 192 frames
 * - MediaTek Dimensity: typically 48000 Hz, 240 frames
 * - Samsung Exynos: typically 48000 Hz, 96 or 192 frames
 * - Google Tensor: typically 48000 Hz, 128 frames
 *
 * By spoofing these values to match the target device model, we prevent
 * audio-based hardware fingerprinting.
 *
 * The audio configuration comes from [AudioMaskConfig]:
 * - outputSampleRate: native output sample rate string (e.g., "48000")
 * - outputFramesPerBuffer: native output buffer size string (e.g., "192")
 *
 * Requirements: 19.5
 */
@SuppressLint("PrivateApi")
object AudioMaskHook {

    private const val TAG = "Tiger.AudioMask"

    /**
     * AudioManager property key constants.
     * These match the values in android.media.AudioManager.
     */
    private const val PROPERTY_OUTPUT_SAMPLE_RATE = "android.media.property.OUTPUT_SAMPLE_RATE"
    private const val PROPERTY_OUTPUT_FRAMES_PER_BUFFER = "android.media.property.OUTPUT_FRAMES_PER_BUFFER"
    private const val PROPERTY_SUPPORT_MIC_NEAR_ULTRASOUND = "android.media.property.SUPPORT_MIC_NEAR_ULTRASOUND"
    private const val PROPERTY_SUPPORT_SPEAKER_NEAR_ULTRASOUND = "android.media.property.SUPPORT_SPEAKER_NEAR_ULTRASOUND"
    private const val PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED = "android.media.property.SUPPORT_AUDIO_SOURCE_UNPROCESSED"

    /**
     * Install audio hardware spoofing hooks.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val audioConfig = config.audio
        val classLoader = lpparam.classLoader

        // Build the property override map
        val propertyOverrides = buildPropertyOverrides(audioConfig)

        if (propertyOverrides.isEmpty()) {
            log("install: No audio config for ${lpparam.packageName}, skipping")
            return
        }

        // Hook AudioManager.getProperty(String)
        hookGetProperty(classLoader, propertyOverrides)

        // Hook AudioManager.getDevices() for output/input channel count (Android 6+)
        hookGetDevices(classLoader, audioConfig)

        log("install: Audio hooks installed for ${lpparam.packageName} " +
            "(sampleRate=${audioConfig.outputSampleRate}, " +
            "framesPerBuffer=${audioConfig.outputFramesPerBuffer})")
    }

    // ========================================================================
    // AudioManager.getProperty(String) Hook
    // ========================================================================

    /**
     * Hook AudioManager.getProperty(String key) to return spoofed audio
     * hardware properties matching the target device model.
     *
     * This is the primary API apps use to query native audio capabilities.
     * The returned values directly affect audio fingerprinting and are
     * used by AudioTrack/AudioRecord for optimal buffer configuration.
     */
    private fun hookGetProperty(classLoader: ClassLoader, propertyOverrides: Map<String, String>) {
        try {
            val audioManagerClass = XposedHelpers.findClass(
                "android.media.AudioManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                audioManagerClass, "getProperty",
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "AudioManager.getProperty"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return

                        // Check if we have an override for this property key
                        val spoofedValue = propertyOverrides[key]
                        if (spoofedValue != null) {
                            param.result = spoofedValue
                        }
                    }
                })
            )

            log("hookGetProperty: Hooked with ${propertyOverrides.size} property overrides")
        } catch (e: Throwable) {
            logError("hookGetProperty: Failed", e)
        }
    }

    // ========================================================================
    // AudioManager.getDevices() Hook (Android 6+)
    // ========================================================================

    /**
     * Hook AudioManager.getDevices(int flags) to modify the reported
     * audio device channel counts if configured.
     *
     * This provides additional audio hardware fingerprint consistency by
     * ensuring the reported output/input channel counts match the spoofed model.
     */
    private fun hookGetDevices(classLoader: ClassLoader, audioConfig: AudioMaskConfig) {
        try {
            val audioManagerClass = XposedHelpers.findClass(
                "android.media.AudioManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                audioManagerClass, "getDevices",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "AudioManager.getDevices"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val devices = param.result as? Array<*> ?: return
                        if (devices.isEmpty()) return

                        // Modify channel counts on returned AudioDeviceInfo objects
                        for (device in devices) {
                            if (device == null) continue
                            modifyAudioDeviceInfo(device, audioConfig, classLoader)
                        }
                    }
                })
            )

            log("hookGetDevices: AudioManager.getDevices hook installed")
        } catch (e: Throwable) {
            logError("hookGetDevices: Failed", e)
        }
    }

    /**
     * Modify an AudioDeviceInfo object's channel count fields via reflection.
     *
     * AudioDeviceInfo is a read-only class backed by internal AudioPort data.
     * We modify the internal fields to report spoofed channel counts.
     */
    private fun modifyAudioDeviceInfo(
        deviceInfo: Any,
        audioConfig: AudioMaskConfig,
        classLoader: ClassLoader
    ) {
        try {
            val deviceInfoClass = deviceInfo.javaClass

            // Try to modify the internal mPort's channel masks
            // This is best-effort — the internal structure varies by Android version
            val portField = try {
                deviceInfoClass.getDeclaredField("mPort")
            } catch (_: NoSuchFieldException) {
                null
            }

            if (portField != null) {
                portField.isAccessible = true
                val port = portField.get(deviceInfo) ?: return

                // Modify channel count on the AudioPort
                try {
                    val channelCountsField = port.javaClass.getDeclaredField("mChannelCounts")
                    channelCountsField.isAccessible = true

                    // Determine if this is an output or input device
                    val isSinkMethod = try {
                        deviceInfoClass.getMethod("isSink")
                    } catch (_: NoSuchMethodException) {
                        null
                    }

                    val isSink = isSinkMethod?.invoke(deviceInfo) as? Boolean ?: true
                    val targetChannelCount = if (isSink) {
                        audioConfig.audioOutputChannelCount
                    } else {
                        audioConfig.audioInputChannelCount
                    }

                    if (targetChannelCount > 0) {
                        channelCountsField.set(port, intArrayOf(targetChannelCount))
                    }
                } catch (_: Throwable) {
                    // Channel count modification is best-effort
                }
            }
        } catch (_: Throwable) {
            // AudioDeviceInfo modification is best-effort — don't log noise
        }
    }

    // ========================================================================
    // Property Override Map Builder
    // ========================================================================

    /**
     * Build the map of AudioManager property keys to spoofed values.
     *
     * Only includes properties that have non-empty config values.
     */
    private fun buildPropertyOverrides(audioConfig: AudioMaskConfig): Map<String, String> {
        val overrides = mutableMapOf<String, String>()

        if (audioConfig.outputSampleRate.isNotEmpty()) {
            overrides[PROPERTY_OUTPUT_SAMPLE_RATE] = audioConfig.outputSampleRate
        }

        if (audioConfig.outputFramesPerBuffer.isNotEmpty()) {
            overrides[PROPERTY_OUTPUT_FRAMES_PER_BUFFER] = audioConfig.outputFramesPerBuffer
        }

        // Low-latency and pro audio support flags
        if (audioConfig.audioLowLatencySupported) {
            overrides[PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED] = "true"
        }

        return overrides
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
}
