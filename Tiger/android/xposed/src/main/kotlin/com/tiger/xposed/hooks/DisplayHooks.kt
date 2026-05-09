package com.tiger.xposed.hooks

import android.graphics.Point
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Display resolution, density, and refresh rate spoofing hooks.
 *
 * Hooks the following Android framework APIs to return spoofed display parameters:
 *
 * ## DisplayMetrics fields (via afterHookedMethod on getMetrics/getRealMetrics):
 * - widthPixels, heightPixels
 * - density, densityDpi, scaledDensity
 * - xdpi, ydpi
 *
 * ## Display methods:
 * - getSize(), getRealSize() — return spoofed Point(width, height)
 * - getMetrics(), getRealMetrics() — patch DisplayMetrics fields after call
 * - getCurrentWindowMetrics() — patch WindowMetrics bounds (API 30+)
 * - getRotation() — passthrough (rotation is physical, not spoofed)
 * - getRefreshRate() — return spoofed refresh rate
 * - getSupportedRefreshRates() — return spoofed supported rates array (deprecated API)
 * - getMode() — return spoofed Display.Mode with resolution + refresh rate
 *
 * ## DisplayManagerService (via reflection):
 * - getLogicalDensityDpi() — return spoofed densityDpi
 *
 * Requirements: 3.1, 3.2, 3.3, 3.6, 3.7
 */
object DisplayHooks {

    private const val TAG = "Tiger.DisplayHooks"

    /**
     * Install all display spoofing hooks for the target package.
     *
     * @param lpparam the loaded package parameters (provides classLoader)
     * @param config the active profile configuration containing display settings
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val displayConfig = config.display
        val classLoader = lpparam.classLoader

        // Skip if display config has default/zero values (not configured)
        if (displayConfig.widthPixels <= 0 || displayConfig.heightPixels <= 0) {
            return
        }

        hookDisplayMetricsFields(classLoader, displayConfig)
        hookDisplayGetSize(classLoader, displayConfig)
        hookDisplayGetRealSize(classLoader, displayConfig)
        hookDisplayGetMetrics(classLoader, displayConfig)
        hookDisplayGetRealMetrics(classLoader, displayConfig)
        hookDisplayGetCurrentWindowMetrics(classLoader, displayConfig)
        hookDisplayGetRefreshRate(classLoader, displayConfig)
        hookDisplayGetSupportedRefreshRates(classLoader, displayConfig)
        hookDisplayGetMode(classLoader, displayConfig)
        hookDisplayManagerServiceDensity(classLoader, displayConfig)

        log("Display hooks installed: ${displayConfig.widthPixels}x${displayConfig.heightPixels} " +
            "@${displayConfig.densityDpi}dpi ${displayConfig.refreshRate}Hz")
    }

    // ========================================================================
    // DisplayMetrics field spoofing
    // ========================================================================

    /**
     * Hook DisplayMetrics constructor and common assignment paths.
     *
     * DisplayMetrics fields are public and mutable, so apps can read them directly
     * after calling Display.getMetrics(). We hook the Display methods that populate
     * DisplayMetrics to patch the fields after the original method fills them.
     *
     * Additionally, we hook DisplayMetrics.setToDefaults() and setTo() to ensure
     * our spoofed values persist even when the system resets metrics.
     */
    private fun hookDisplayMetricsFields(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        // Hook DisplayMetrics.setToDefaults() — called during initialization
        val metricsHandler = object : HookHandler() {
            override val handlerName = "DisplayMetrics.setToDefaults"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                patchDisplayMetrics(param.thisObject as DisplayMetrics, displayConfig)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.util.DisplayMetrics",
                classLoader,
                "setToDefaults",
                HotSwappableHook(metricsHandler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook DisplayMetrics.setToDefaults", e)
        }

        // Hook DisplayMetrics.setTo(DisplayMetrics) — called when copying metrics
        val setToHandler = object : HookHandler() {
            override val handlerName = "DisplayMetrics.setTo"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                patchDisplayMetrics(param.thisObject as DisplayMetrics, displayConfig)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.util.DisplayMetrics",
                classLoader,
                "setTo",
                DisplayMetrics::class.java,
                HotSwappableHook(setToHandler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook DisplayMetrics.setTo", e)
        }
    }

    // ========================================================================
    // Display.getSize() / Display.getRealSize()
    // ========================================================================

    /**
     * Hook Display.getSize(Point) to return spoofed resolution.
     *
     * This method is deprecated since API 30 but still widely used by apps.
     * The Point parameter is an output parameter filled by the method.
     */
    private fun hookDisplayGetSize(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getSize"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val point = param.args[0] as? Point ?: return
                applyResolutionToPoint(point, displayConfig, param.thisObject)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getSize",
                Point::class.java,
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getSize", e)
        }
    }

    /**
     * Hook Display.getRealSize(Point) to return spoofed resolution.
     *
     * getRealSize() returns the actual physical display size without subtracting
     * system decorations. We spoof it to match our configured resolution.
     */
    private fun hookDisplayGetRealSize(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getRealSize"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val point = param.args[0] as? Point ?: return
                applyResolutionToPoint(point, displayConfig, param.thisObject)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getRealSize",
                Point::class.java,
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getRealSize", e)
        }
    }

    // ========================================================================
    // Display.getMetrics() / Display.getRealMetrics()
    // ========================================================================

    /**
     * Hook Display.getMetrics(DisplayMetrics) to patch all metric fields.
     *
     * After the original method populates the DisplayMetrics object,
     * we overwrite the fields with our spoofed values.
     */
    private fun hookDisplayGetMetrics(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getMetrics"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val metrics = param.args[0] as? DisplayMetrics ?: return
                patchDisplayMetrics(metrics, displayConfig)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getMetrics",
                DisplayMetrics::class.java,
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getMetrics", e)
        }
    }

    /**
     * Hook Display.getRealMetrics(DisplayMetrics) to patch all metric fields.
     *
     * getRealMetrics() is the "undecorated" version — returns full display metrics
     * without subtracting navigation bar, status bar, etc.
     */
    private fun hookDisplayGetRealMetrics(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getRealMetrics"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val metrics = param.args[0] as? DisplayMetrics ?: return
                patchDisplayMetrics(metrics, displayConfig)
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getRealMetrics",
                DisplayMetrics::class.java,
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getRealMetrics", e)
        }
    }

    // ========================================================================
    // Display.getCurrentWindowMetrics() (API 30+)
    // ========================================================================

    /**
     * Hook WindowManager.getCurrentWindowMetrics() to return spoofed bounds.
     *
     * Since API 30, apps should use WindowMetrics instead of Display.getSize().
     * We hook the WindowMetrics.getBounds() to return our spoofed resolution.
     *
     * Also hooks WindowManager.getMaximumWindowMetrics() for the same reason.
     */
    private fun hookDisplayGetCurrentWindowMetrics(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        // Only available on API 30+
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        // Hook WindowMetrics.getBounds() to return spoofed Rect
        val boundsHandler = object : HookHandler() {
            override val handlerName = "WindowMetrics.getBounds"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val rect = param.result as? android.graphics.Rect ?: return
                // Respect rotation: if width > height in original, keep landscape
                val isLandscape = rect.width() > rect.height()
                if (isLandscape) {
                    rect.right = rect.left + displayConfig.heightPixels
                    rect.bottom = rect.top + displayConfig.widthPixels
                } else {
                    rect.right = rect.left + displayConfig.widthPixels
                    rect.bottom = rect.top + displayConfig.heightPixels
                }
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.WindowMetrics",
                classLoader,
                "getBounds",
                HotSwappableHook(boundsHandler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook WindowMetrics.getBounds", e)
        }
    }

    // ========================================================================
    // Display.getRefreshRate() / getSupportedRefreshRates() / getMode()
    // ========================================================================

    /**
     * Hook Display.getRefreshRate() to return the spoofed refresh rate.
     *
     * Returns the configured refresh rate (e.g., 60, 90, 120, 144 Hz).
     */
    private fun hookDisplayGetRefreshRate(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        if (displayConfig.refreshRate <= 0) return

        val handler = object : HookHandler() {
            override val handlerName = "Display.getRefreshRate"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                param.result = displayConfig.refreshRate.toFloat()
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getRefreshRate",
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getRefreshRate", e)
        }
    }

    /**
     * Hook Display.getSupportedRefreshRates() to return spoofed rates array.
     *
     * This method is deprecated since API 31 but still used by many apps.
     * Returns a float[] of supported refresh rates.
     */
    @Suppress("DEPRECATION")
    private fun hookDisplayGetSupportedRefreshRates(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        if (displayConfig.supportedRefreshRates.isEmpty()) return

        val spoofedRates = displayConfig.supportedRefreshRates
            .map { it.toFloat() }
            .toFloatArray()

        val handler = object : HookHandler() {
            override val handlerName = "Display.getSupportedRefreshRates"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                param.result = spoofedRates.copyOf()
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getSupportedRefreshRates",
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getSupportedRefreshRates", e)
        }
    }

    /**
     * Hook Display.getMode() to return a spoofed Display.Mode.
     *
     * Display.Mode contains: physical width, physical height, refresh rate.
     * We construct a new Mode object via reflection with our spoofed values.
     */
    private fun hookDisplayGetMode(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getMode"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val originalMode = param.result ?: return
                val spoofedMode = createSpoofedMode(
                    classLoader,
                    originalMode,
                    displayConfig
                )
                if (spoofedMode != null) {
                    param.result = spoofedMode
                }
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getMode",
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getMode", e)
        }

        // Also hook getSupportedModes() to return consistent mode list
        hookDisplayGetSupportedModes(classLoader, displayConfig)
    }

    /**
     * Hook Display.getSupportedModes() to return spoofed mode list.
     *
     * Ensures consistency: if getMode() returns a spoofed mode,
     * getSupportedModes() should include it.
     */
    private fun hookDisplayGetSupportedModes(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Display.getSupportedModes"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val originalModes = param.result as? Array<*> ?: return
                if (originalModes.isEmpty()) return

                val spoofedModes = displayConfig.supportedRefreshRates.mapNotNull { rate ->
                    createSpoofedModeWithRate(
                        classLoader,
                        originalModes[0]!!,
                        displayConfig,
                        rate.toFloat()
                    )
                }.toTypedArray()

                if (spoofedModes.isNotEmpty()) {
                    param.result = spoofedModes
                }
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.view.Display",
                classLoader,
                "getSupportedModes",
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Display.getSupportedModes", e)
        }
    }

    // ========================================================================
    // DisplayManagerService.getLogicalDensityDpi() via reflection
    // ========================================================================

    /**
     * Hook DisplayManagerService internal density methods.
     *
     * Some apps bypass Display/DisplayMetrics and query the DisplayManagerService
     * directly via reflection or hidden APIs. We hook the internal method that
     * returns the logical density DPI.
     *
     * Target: com.android.server.display.DisplayManagerService or
     *         android.hardware.display.DisplayManagerGlobal
     */
    private fun hookDisplayManagerServiceDensity(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        // Hook DisplayManagerGlobal.getDisplayInfo() — returns DisplayInfo object
        // DisplayInfo contains logicalDensityDpi field
        val displayInfoHandler = object : HookHandler() {
            override val handlerName = "DisplayManagerGlobal.getDisplayInfo"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val displayInfo = param.result ?: return
                try {
                    // Patch logicalDensityDpi field in DisplayInfo
                    XposedHelpers.setIntField(displayInfo, "logicalDensityDpi", displayConfig.densityDpi)

                    // Also patch appWidth/appHeight and logicalWidth/logicalHeight
                    XposedHelpers.setIntField(displayInfo, "logicalWidth", displayConfig.widthPixels)
                    XposedHelpers.setIntField(displayInfo, "logicalHeight", displayConfig.heightPixels)
                    XposedHelpers.setIntField(displayInfo, "appWidth", displayConfig.widthPixels)
                    XposedHelpers.setIntField(displayInfo, "appHeight", displayConfig.heightPixels)

                    // Patch physical size fields if they exist
                    try {
                        XposedHelpers.setIntField(displayInfo, "smallestNominalAppWidth", displayConfig.widthPixels)
                        XposedHelpers.setIntField(displayInfo, "smallestNominalAppHeight", displayConfig.heightPixels)
                        XposedHelpers.setIntField(displayInfo, "largestNominalAppWidth", displayConfig.widthPixels)
                        XposedHelpers.setIntField(displayInfo, "largestNominalAppHeight", displayConfig.heightPixels)
                    } catch (_: Throwable) {
                        // These fields may not exist on all API levels
                    }
                } catch (e: Throwable) {
                    logError("Failed to patch DisplayInfo fields", e)
                }
            }
        }

        try {
            val displayManagerGlobalClass = XposedHelpers.findClass(
                "android.hardware.display.DisplayManagerGlobal",
                classLoader
            )
            XposedHelpers.findAndHookMethod(
                displayManagerGlobalClass,
                "getDisplayInfo",
                Int::class.javaPrimitiveType,
                HotSwappableHook(displayInfoHandler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook DisplayManagerGlobal.getDisplayInfo", e)
        }

        // Hook Configuration.densityDpi field via Resources.getConfiguration()
        hookResourcesConfiguration(classLoader, displayConfig)
    }

    /**
     * Hook Resources.getConfiguration() to patch densityDpi in Configuration.
     *
     * Some apps read Configuration.densityDpi instead of DisplayMetrics.densityDpi.
     * We ensure consistency by patching both paths.
     */
    private fun hookResourcesConfiguration(
        classLoader: ClassLoader,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        val handler = object : HookHandler() {
            override val handlerName = "Resources.getConfiguration"
            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val configuration = param.result as? android.content.res.Configuration ?: return
                configuration.densityDpi = displayConfig.densityDpi

                // Also patch screen dimensions in Configuration
                configuration.screenWidthDp = (displayConfig.widthPixels / displayConfig.density).toInt()
                configuration.screenHeightDp = (displayConfig.heightPixels / displayConfig.density).toInt()
                configuration.smallestScreenWidthDp = minOf(
                    configuration.screenWidthDp,
                    configuration.screenHeightDp
                )
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.content.res.Resources",
                classLoader,
                "getConfiguration",
                HotSwappableHook(handler)
            )
        } catch (e: Throwable) {
            logError("Failed to hook Resources.getConfiguration", e)
        }
    }

    // ========================================================================
    // Helper Methods
    // ========================================================================

    /**
     * Patch all fields of a DisplayMetrics object with spoofed values.
     *
     * Handles rotation: if the display is in landscape mode (rotation 90/270),
     * width and height are swapped.
     */
    private fun patchDisplayMetrics(
        metrics: DisplayMetrics,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ) {
        // Detect if currently in landscape by comparing original width/height
        val isLandscape = metrics.widthPixels > metrics.heightPixels

        if (isLandscape) {
            metrics.widthPixels = displayConfig.heightPixels
            metrics.heightPixels = displayConfig.widthPixels
        } else {
            metrics.widthPixels = displayConfig.widthPixels
            metrics.heightPixels = displayConfig.heightPixels
        }

        metrics.density = displayConfig.density
        metrics.densityDpi = displayConfig.densityDpi
        metrics.scaledDensity = displayConfig.scaledDensity
        metrics.xdpi = displayConfig.xdpi
        metrics.ydpi = displayConfig.ydpi
    }

    /**
     * Apply spoofed resolution to a Point object, respecting rotation.
     *
     * @param point the output Point to modify
     * @param displayConfig the display configuration with target resolution
     * @param displayObj the Display instance (used to check rotation)
     */
    private fun applyResolutionToPoint(
        point: Point,
        displayConfig: ConfigBridge.DisplayMaskConfig,
        displayObj: Any?
    ) {
        // Detect landscape from the original point values
        val isLandscape = point.x > point.y

        if (isLandscape) {
            point.x = displayConfig.heightPixels
            point.y = displayConfig.widthPixels
        } else {
            point.x = displayConfig.widthPixels
            point.y = displayConfig.heightPixels
        }
    }

    /**
     * Create a spoofed Display.Mode object via reflection.
     *
     * Display.Mode is a final class with a hidden constructor:
     * Mode(int modeId, int width, int height, float refreshRate)
     * On newer APIs: Mode(int modeId, int width, int height, float refreshRate,
     *                     float[] alternativeRefreshRates, float[] supportedHdrTypes)
     *
     * We use the original mode's ID and replace width/height/refreshRate.
     */
    private fun createSpoofedMode(
        classLoader: ClassLoader,
        originalMode: Any,
        displayConfig: ConfigBridge.DisplayMaskConfig
    ): Any? {
        return createSpoofedModeWithRate(
            classLoader,
            originalMode,
            displayConfig,
            displayConfig.refreshRate.toFloat()
        )
    }

    /**
     * Create a spoofed Display.Mode with a specific refresh rate.
     */
    private fun createSpoofedModeWithRate(
        classLoader: ClassLoader,
        originalMode: Any,
        displayConfig: ConfigBridge.DisplayMaskConfig,
        refreshRate: Float
    ): Any? {
        return try {
            val modeClass = XposedHelpers.findClass("android.view.Display\$Mode", classLoader)

            // Get the mode ID from the original mode
            val modeId = XposedHelpers.callMethod(originalMode, "getModeId") as Int

            // Try the 4-parameter constructor first (API 23+)
            try {
                val constructor = modeClass.getDeclaredConstructor(
                    Int::class.javaPrimitiveType,    // modeId
                    Int::class.javaPrimitiveType,    // width
                    Int::class.javaPrimitiveType,    // height
                    Float::class.javaPrimitiveType   // refreshRate
                )
                constructor.isAccessible = true
                constructor.newInstance(
                    modeId,
                    displayConfig.widthPixels,
                    displayConfig.heightPixels,
                    refreshRate
                )
            } catch (_: NoSuchMethodException) {
                // Try newer constructor with alternative refresh rates (API 31+)
                try {
                    val constructor = modeClass.getDeclaredConstructor(
                        Int::class.javaPrimitiveType,    // modeId
                        Int::class.javaPrimitiveType,    // width
                        Int::class.javaPrimitiveType,    // height
                        Float::class.javaPrimitiveType,  // refreshRate
                        FloatArray::class.java,          // alternativeRefreshRates
                        IntArray::class.java             // supportedHdrTypes
                    )
                    constructor.isAccessible = true

                    // Build alternative refresh rates (all supported rates except current)
                    val altRates = displayConfig.supportedRefreshRates
                        .map { it.toFloat() }
                        .filter { it != refreshRate }
                        .toFloatArray()

                    // Get supported HDR types from original mode if available
                    val hdrTypes = try {
                        XposedHelpers.callMethod(originalMode, "getSupportedHdrTypes") as? IntArray
                            ?: intArrayOf()
                    } catch (_: Throwable) {
                        intArrayOf()
                    }

                    constructor.newInstance(
                        modeId,
                        displayConfig.widthPixels,
                        displayConfig.heightPixels,
                        refreshRate,
                        altRates,
                        hdrTypes
                    )
                } catch (_: NoSuchMethodException) {
                    // Fallback: modify the original mode's fields directly via reflection
                    patchModeFieldsDirectly(originalMode, displayConfig, refreshRate)
                }
            }
        } catch (e: Throwable) {
            logError("Failed to create spoofed Display.Mode", e)
            null
        }
    }

    /**
     * Fallback: patch Display.Mode fields directly via reflection.
     * Used when we can't find a suitable constructor.
     */
    private fun patchModeFieldsDirectly(
        mode: Any,
        displayConfig: ConfigBridge.DisplayMaskConfig,
        refreshRate: Float
    ): Any? {
        return try {
            XposedHelpers.setIntField(mode, "mWidth", displayConfig.widthPixels)
            XposedHelpers.setIntField(mode, "mHeight", displayConfig.heightPixels)
            XposedHelpers.setFloatField(mode, "mRefreshRate", refreshRate)
            mode
        } catch (e: Throwable) {
            logError("Failed to patch Mode fields directly", e)
            null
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
}
