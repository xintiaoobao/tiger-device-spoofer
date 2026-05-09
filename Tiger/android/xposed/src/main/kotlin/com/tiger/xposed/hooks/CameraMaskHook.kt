package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.util.SizeF
import android.util.Size
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.CameraMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Camera hardware info spoofing hooks.
 *
 * Hooks:
 * - CameraManager.getCameraIdList() → return spoofed camera ID list
 * - CameraManager.getCameraCharacteristics(cameraId) → return spoofed characteristics
 *   (sensor size, focal length, aperture, max resolution)
 *
 * The camera configuration is stored as JSON in [CameraMaskConfig.camerasJson]:
 * ```json
 * [
 *   {"id": "0", "facing": "back", "sensorWidth": 7.56, "sensorHeight": 5.67,
 *    "focalLength": 6.3, "aperture": 1.7, "maxWidth": 12000, "maxHeight": 9000},
 *   {"id": "1", "facing": "front", "sensorWidth": 3.6, "sensorHeight": 2.7,
 *    "focalLength": 3.5, "aperture": 2.2, "maxWidth": 4000, "maxHeight": 3000}
 * ]
 * ```
 *
 * Requirements: 19.1
 */
@SuppressLint("PrivateApi")
object CameraMaskHook {

    private const val TAG = "Tiger.CameraMask"

    /** JSON parser for camera config deserialization */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Install camera spoofing hooks.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val cameraConfig = config.camera

        // Parse camera specs from JSON
        val cameras = parseCameraSpecs(cameraConfig.camerasJson)
        if (cameras.isEmpty()) {
            log("install: No camera config for ${lpparam.packageName}, skipping")
            return
        }

        // Hook CameraManager.getCameraIdList()
        hookGetCameraIdList(lpparam.classLoader, cameras)

        // Hook CameraManager.getCameraCharacteristics(String)
        hookGetCameraCharacteristics(lpparam.classLoader, cameras)

        log("install: Camera hooks installed for ${lpparam.packageName} (${cameras.size} cameras)")
    }

    // ========================================================================
    // getCameraIdList() Hook
    // ========================================================================

    /**
     * Hook CameraManager.getCameraIdList() to return our spoofed camera ID list.
     *
     * This controls which cameras the target app "sees" on the device.
     * The returned IDs must match those we handle in getCameraCharacteristics().
     */
    private fun hookGetCameraIdList(classLoader: ClassLoader, cameras: List<CameraSpec>) {
        try {
            val cameraManagerClass = XposedHelpers.findClass(
                "android.hardware.camera2.CameraManager", classLoader
            )

            val spoofedIds = cameras.map { it.id }.toTypedArray()

            XposedHelpers.findAndHookMethod(
                cameraManagerClass, "getCameraIdList",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "CameraManager.getCameraIdList"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = spoofedIds
                    }
                })
            )

            log("hookGetCameraIdList: Hooked with ${spoofedIds.size} camera IDs")
        } catch (e: Throwable) {
            logError("hookGetCameraIdList: Failed", e)
        }
    }

    // ========================================================================
    // getCameraCharacteristics() Hook
    // ========================================================================

    /**
     * Hook CameraManager.getCameraCharacteristics(String cameraId) to return
     * spoofed camera characteristics matching the Profile's device model.
     *
     * We intercept the result and modify specific keys:
     * - SENSOR_INFO_PHYSICAL_SIZE → spoofed sensor dimensions
     * - LENS_INFO_AVAILABLE_FOCAL_LENGTHS → spoofed focal length
     * - LENS_INFO_AVAILABLE_APERTURES → spoofed aperture
     * - SCALER_STREAM_CONFIGURATION_MAP → spoofed max resolution
     * - LENS_FACING → front/back/external
     * - SENSOR_INFO_PIXEL_ARRAY_SIZE → max resolution as pixel array
     * - SENSOR_INFO_ACTIVE_ARRAY_SIZE → active sensor area
     */
    private fun hookGetCameraCharacteristics(classLoader: ClassLoader, cameras: List<CameraSpec>) {
        try {
            val cameraManagerClass = XposedHelpers.findClass(
                "android.hardware.camera2.CameraManager", classLoader
            )

            // Build a lookup map: cameraId -> CameraSpec
            val cameraMap = cameras.associateBy { it.id }

            XposedHelpers.findAndHookMethod(
                cameraManagerClass, "getCameraCharacteristics",
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "CameraManager.getCameraCharacteristics"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val cameraId = param.args[0] as? String ?: return
                        val spec = cameraMap[cameraId] ?: return
                        val characteristics = param.result ?: return

                        // Modify the CameraCharacteristics object in-place
                        // CameraCharacteristics is backed by CameraMetadataNative
                        modifyCameraCharacteristics(characteristics, spec, classLoader)
                    }
                })
            )

            log("hookGetCameraCharacteristics: Hooked for ${cameraMap.size} cameras")
        } catch (e: Throwable) {
            logError("hookGetCameraCharacteristics: Failed", e)
        }
    }

    /**
     * Modify a CameraCharacteristics object to reflect spoofed camera specs.
     *
     * We use reflection to access the internal CameraMetadataNative and set
     * individual metadata keys. This approach works across Android 10-15.
     */
    private fun modifyCameraCharacteristics(
        characteristics: Any,
        spec: CameraSpec,
        classLoader: ClassLoader
    ) {
        try {
            // CameraCharacteristics extends CameraMetadata which has a mProperties field
            // of type CameraMetadataNative. We use the set() method on it.
            val cameraMetadataClass = XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraMetadataNative", classLoader
            )

            // Get the internal CameraMetadataNative from CameraCharacteristics
            val propertiesField = characteristics.javaClass.superclass?.getDeclaredField("mProperties")
                ?: characteristics.javaClass.getDeclaredField("mProperties")
            propertiesField.isAccessible = true
            val nativeMetadata = propertiesField.get(characteristics) ?: return

            // Set SENSOR_INFO_PHYSICAL_SIZE (SizeF: width x height in mm)
            if (spec.sensorWidth > 0f && spec.sensorHeight > 0f) {
                try {
                    val sensorSize = SizeF(spec.sensorWidth, spec.sensorHeight)
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, sensorSize
                    )
                } catch (e: Throwable) {
                    logError("Failed to set SENSOR_INFO_PHYSICAL_SIZE", e)
                }
            }

            // Set LENS_INFO_AVAILABLE_FOCAL_LENGTHS (float[])
            if (spec.focalLength > 0f) {
                try {
                    val focalLengths = floatArrayOf(spec.focalLength)
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, focalLengths
                    )
                } catch (e: Throwable) {
                    logError("Failed to set LENS_INFO_AVAILABLE_FOCAL_LENGTHS", e)
                }
            }

            // Set LENS_INFO_AVAILABLE_APERTURES (float[])
            if (spec.aperture > 0f) {
                try {
                    val apertures = floatArrayOf(spec.aperture)
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES, apertures
                    )
                } catch (e: Throwable) {
                    logError("Failed to set LENS_INFO_AVAILABLE_APERTURES", e)
                }
            }

            // Set SENSOR_INFO_PIXEL_ARRAY_SIZE (Size: max resolution)
            if (spec.maxWidth > 0 && spec.maxHeight > 0) {
                try {
                    val pixelArraySize = Size(spec.maxWidth, spec.maxHeight)
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, pixelArraySize
                    )
                } catch (e: Throwable) {
                    logError("Failed to set SENSOR_INFO_PIXEL_ARRAY_SIZE", e)
                }
            }

            // Set LENS_FACING (int: FRONT=0, BACK=1, EXTERNAL=2)
            try {
                val facing = when (spec.facing.lowercase()) {
                    "front" -> CameraMetadata.LENS_FACING_FRONT
                    "back" -> CameraMetadata.LENS_FACING_BACK
                    "external" -> CameraMetadata.LENS_FACING_EXTERNAL
                    else -> null
                }
                if (facing != null) {
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.LENS_FACING, facing
                    )
                }
            } catch (e: Throwable) {
                logError("Failed to set LENS_FACING", e)
            }

            // Set SENSOR_INFO_ACTIVE_ARRAY_SIZE (Rect matching pixel array)
            if (spec.maxWidth > 0 && spec.maxHeight > 0) {
                try {
                    val activeArraySize = android.graphics.Rect(0, 0, spec.maxWidth, spec.maxHeight)
                    XposedHelpers.callMethod(
                        nativeMetadata, "set",
                        CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, activeArraySize
                    )
                } catch (e: Throwable) {
                    logError("Failed to set SENSOR_INFO_ACTIVE_ARRAY_SIZE", e)
                }
            }

        } catch (e: Throwable) {
            logError("modifyCameraCharacteristics: Failed for camera ${spec.id}", e)
        }
    }

    // ========================================================================
    // Config Parsing
    // ========================================================================

    /**
     * Parse camera specifications from the JSON config string.
     *
     * Expected format:
     * ```json
     * [
     *   {"id": "0", "facing": "back", "sensorWidth": 7.56, "sensorHeight": 5.67,
     *    "focalLength": 6.3, "aperture": 1.7, "maxWidth": 12000, "maxHeight": 9000},
     *   ...
     * ]
     * ```
     */
    private fun parseCameraSpecs(camerasJson: String): List<CameraSpec> {
        if (camerasJson.isBlank() || camerasJson == "[]") return emptyList()
        return try {
            json.decodeFromString<List<CameraSpec>>(camerasJson)
        } catch (e: Exception) {
            logError("parseCameraSpecs: Failed to parse JSON", e)
            emptyList()
        }
    }

    // ========================================================================
    // Data Models
    // ========================================================================

    /**
     * Camera specification from Profile config.
     */
    @Serializable
    data class CameraSpec(
        val id: String = "0",
        val facing: String = "back",
        val sensorWidth: Float = 0f,
        val sensorHeight: Float = 0f,
        val focalLength: Float = 0f,
        val aperture: Float = 0f,
        val maxWidth: Int = 0,
        val maxHeight: Int = 0,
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
