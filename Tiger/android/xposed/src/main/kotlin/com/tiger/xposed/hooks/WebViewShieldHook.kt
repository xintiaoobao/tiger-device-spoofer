package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.webkit.WebView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.WebViewMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.DisplayMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.BatteryMaskConfig
import com.tiger.xposed.util.CanvasNoiseBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * WebView deep fingerprint defense hooks.
 *
 * This hook module provides comprehensive browser fingerprint defense by injecting
 * JavaScript into WebView pages BEFORE any page scripts execute. It covers:
 *
 * 1. **Screen spoofing** — screen.width/height/availWidth/availHeight/colorDepth/pixelDepth,
 *    window.innerWidth/outerWidth/innerHeight/outerHeight, devicePixelRatio
 * 2. **Canvas noise** — Override toDataURL() and getImageData() with per-Profile
 *    deterministic noise using seeded xorshift128 PRNG
 * 3. **WebGL spoofing** — Override getParameter() for UNMASKED_VENDOR/RENDERER,
 *    VERSION, SHADING_LANGUAGE_VERSION, getExtension, getSupportedExtensions
 * 4. **AudioContext noise** — Override getChannelData() with imperceptible perturbation
 * 5. **Font enumeration defense** — Report spoofed font list
 * 6. **Navigator spoofing** — hardwareConcurrency, deviceMemory, platform,
 *    userAgentData, plugins, mimeTypes, languages
 * 7. **Battery API** — Override navigator.getBattery() with spoofed values
 *
 * Additionally hooks:
 * - WebSettings.getUserAgentString() to return spoofed UA
 * - Request headers: User-Agent, Sec-CH-UA, Sec-CH-UA-Platform, Sec-CH-UA-Mobile
 *
 * Requirements: 17.1, 17.2, 17.3, 17.4, 17.5, 17.6, 17.7, 17.8, 17.9
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object WebViewShieldHook {

    private const val TAG = "Tiger.WebViewShield"

    /**
     * Install all WebView fingerprint defense hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing all spoof values
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val webviewConfig = config.webview
        val displayConfig = config.display
        val batteryConfig = config.battery

        // Skip if no webview config is meaningful
        if (webviewConfig.userAgent.isEmpty() && webviewConfig.gpuVendor.isEmpty() &&
            webviewConfig.canvasNoiseSeed.isEmpty()
        ) {
            log("install: No WebView config for ${lpparam.packageName}, skipping")
            return
        }

        // ====================================================================
        // Canvas noise backend selection (Task 11.1 / 11.2 / 11.3, Req 6.1/6.10)
        //
        // Task 11.3 — parse the Profile-global `canvas_noise_seed` string (a
        // decimal u64 produced by Tiger_App's CanvasNoiseSeedDerivation, see
        // Task 10.1) into a Kotlin Long whose 64 bits match the Rust FFI's
        // `u64` parameter bit-for-bit. Empty/unparseable values disable the
        // Rust path and the caller falls back to the existing JS shim.
        //
        // Task 11.1 — pick a backend:
        //   - `config.canvasNoiseBackend == "js_xorshift"` (default) → always
        //     use the in-page xorshift128 PRNG injected by
        //     `buildCanvasNoiseScript`. This is the backward-compatible path
        //     and is the behavior enforced by the design doc (§10.4:
        //     "provided ≠ forced to use").
        //   - `config.canvasNoiseBackend == "rust_xoshiro"` AND the seed
        //     parses → intended to dispatch to
        //     `CanvasNoiseBridge.apply(seed, pixels)` which wraps the Rust
        //     `tiger_canvas_apply_noise` FFI.
        //
        // Task 11.2 scaffold — the full Rust round-trip requires installing
        // a `@JavascriptInterface`-annotated object on every `WebView`
        // instance at runtime so the injected JS can synchronously call
        // back into Kotlin with `ImageData.data` + seed. Wiring a
        // JavascriptInterface onto arbitrary WebView instances via Xposed
        // is non-trivial (`WebView.addJavascriptInterface` must run on the
        // UI thread of each WebView, and the interface classloader must be
        // reachable from the WebView's script context). Additionally the
        // current `CanvasNoiseBridge.apply` placeholder throws
        // `UnsatisfiedLinkError`, so even if the interface were installed
        // every call would fall through to the JS backend anyway.
        //
        // TODO(tiger-panda-parity Task 11.4): wire a per-WebView
        //   JavascriptInterface that exposes
        //   `canvasApplyNoise(seed: Long, pixelsB64: String): String`,
        //   delegating to `CanvasNoiseBridge.apply` and catching
        //   `UnsatisfiedLinkError` to fall back to the JS path.
        //
        // For this task scope we *log* the backend decision and *retain*
        // the JS xorshift implementation as the active runtime. A live
        // reference to `CanvasNoiseBridge` is taken below so the symbol
        // stays reachable from this class for the future Task 11.4 wiring
        // and so this hook module participates in the dependency graph
        // that Task 11.4 will pick up.
        // ====================================================================
        val backend = config.canvasNoiseBackend  // "js_xorshift" | "rust_xoshiro"
        val canvasNoiseSeedLong: Long? = parseCanvasNoiseSeed(webviewConfig.canvasNoiseSeed)
        val useRustBackend = backend == "rust_xoshiro" && canvasNoiseSeedLong != null

        if (!config.canvasNoiseEnabled) {
            log("install: Canvas noise disabled (canvasNoiseEnabled=false) for ${lpparam.packageName}")
        } else if (webviewConfig.canvasNoiseSeed.isEmpty()) {
            log("install: Canvas noise seed empty for ${lpparam.packageName}, noise disabled")
        } else if (canvasNoiseSeedLong == null) {
            // Task 11.3 error path — seed present but not a valid u64.
            log("install: Canvas noise seed '${webviewConfig.canvasNoiseSeed}' is not a valid u64 for ${lpparam.packageName}, falling back to JS backend with string hash")
        } else if (useRustBackend) {
            // Task 11.2 scaffold — see rationale above. We do *not* attempt
            // the full JavascriptInterface round-trip yet; keep JS active.
            log(
                "install: Canvas backend 'rust_xoshiro' requested for " +
                        "${lpparam.packageName} (seed=$canvasNoiseSeedLong), but the " +
                        "WebView→JNI bridge is not yet wired (Task 11.4 TODO). " +
                        "Falling back to JS xorshift backend. " +
                        "CanvasNoiseBridge placeholder: ${CanvasNoiseBridge::class.java.name}"
            )
        } else {
            log("install: Canvas backend 'js_xorshift' active for ${lpparam.packageName} (seed=${webviewConfig.canvasNoiseSeed})")
        }

        // Build the defense JavaScript once (immutable for this process lifetime)
        val defenseJs = buildDefenseJavaScript(webviewConfig, displayConfig, batteryConfig)

        // 1. Hook WebView.loadUrl to inject JS before page load
        hookWebViewLoadUrl(lpparam.classLoader, defenseJs)

        // 2. Hook WebView.loadData and loadDataWithBaseURL
        hookWebViewLoadData(lpparam.classLoader, defenseJs)

        // 3. Hook WebViewClient.onPageStarted for SPA navigation coverage
        hookWebViewClientOnPageStarted(lpparam.classLoader, defenseJs)

        // 4. Hook WebSettings.getUserAgentString() to return spoofed UA
        hookWebSettingsUserAgent(lpparam.classLoader, webviewConfig)

        // 5. Hook WebViewClient.shouldInterceptRequest for header modification
        hookRequestHeaders(lpparam.classLoader, webviewConfig)

        log("install: All WebView defense hooks installed for ${lpparam.packageName}")
    }


    // ========================================================================
    // 1. WebView.loadUrl Hook
    // ========================================================================

    /**
     * Hook WebView.loadUrl(String) and WebView.loadUrl(String, Map<String, String>)
     * to inject defense JavaScript via evaluateJavascript before the page loads.
     *
     * We use afterHookedMethod to call evaluateJavascript immediately after loadUrl
     * is initiated, ensuring our script runs before page scripts.
     */
    private fun hookWebViewLoadUrl(classLoader: ClassLoader, defenseJs: String) {
        try {
            val webViewClass = XposedHelpers.findClass("android.webkit.WebView", classLoader)

            // Hook loadUrl(String url)
            XposedHelpers.findAndHookMethod(
                webViewClass, "loadUrl", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebView.loadUrl(url)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val webView = param.thisObject as? WebView ?: return
                        val url = param.args[0] as? String ?: return
                        // Don't inject into javascript: URLs or about: pages
                        if (url.startsWith("javascript:") || url.startsWith("about:")) return
                        injectDefenseScript(webView, defenseJs)
                    }
                })
            )

            // Hook loadUrl(String url, Map<String, String> additionalHttpHeaders)
            try {
                XposedHelpers.findAndHookMethod(
                    webViewClass, "loadUrl", String::class.java, Map::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "WebView.loadUrl(url,headers)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Inject spoofed headers into the map
                            @Suppress("UNCHECKED_CAST")
                            val headers = param.args[1] as? MutableMap<String, String>
                            if (headers != null) {
                                injectSpoofedHeaders(headers)
                            } else {
                                // If headers map is null, create one with our spoofed headers
                                val newHeaders = mutableMapOf<String, String>()
                                injectSpoofedHeaders(newHeaders)
                                param.args[1] = newHeaders
                            }
                        }

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val webView = param.thisObject as? WebView ?: return
                            val url = param.args[0] as? String ?: return
                            if (url.startsWith("javascript:") || url.startsWith("about:")) return
                            injectDefenseScript(webView, defenseJs)
                        }
                    })
                )
            } catch (_: Throwable) {
                // loadUrl with headers may not exist on all API levels
            }

            log("hookWebViewLoadUrl: loadUrl hooks installed")
        } catch (e: Throwable) {
            logError("hookWebViewLoadUrl: Failed", e)
        }
    }

    // ========================================================================
    // 2. WebView.loadData / loadDataWithBaseURL Hook
    // ========================================================================

    /**
     * Hook WebView.loadData and loadDataWithBaseURL to inject defense JS
     * into HTML content before it's loaded.
     */
    private fun hookWebViewLoadData(classLoader: ClassLoader, defenseJs: String) {
        try {
            val webViewClass = XposedHelpers.findClass("android.webkit.WebView", classLoader)

            // Hook loadData(String data, String mimeType, String encoding)
            XposedHelpers.findAndHookMethod(
                webViewClass, "loadData",
                String::class.java, String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebView.loadData"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val data = param.args[0] as? String ?: return
                        val mimeType = param.args[1] as? String ?: ""
                        // Only inject into HTML content
                        if (mimeType.contains("html", ignoreCase = true) || mimeType.isEmpty()) {
                            param.args[0] = injectScriptIntoHtml(data, defenseJs)
                        }
                    }
                })
            )

            // Hook loadDataWithBaseURL(String baseUrl, String data, String mimeType,
            //                          String encoding, String historyUrl)
            XposedHelpers.findAndHookMethod(
                webViewClass, "loadDataWithBaseURL",
                String::class.java, String::class.java, String::class.java,
                String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebView.loadDataWithBaseURL"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val data = param.args[1] as? String ?: return
                        val mimeType = param.args[2] as? String ?: ""
                        if (mimeType.contains("html", ignoreCase = true) || mimeType.isEmpty()) {
                            param.args[1] = injectScriptIntoHtml(data, defenseJs)
                        }
                    }
                })
            )

            log("hookWebViewLoadData: loadData hooks installed")
        } catch (e: Throwable) {
            logError("hookWebViewLoadData: Failed", e)
        }
    }

    // ========================================================================
    // 3. WebViewClient.onPageStarted Hook (SPA Navigation Coverage)
    // ========================================================================

    /**
     * Hook WebViewClient.onPageStarted to inject defense JS on every navigation,
     * including SPA (Single Page Application) navigations that don't trigger loadUrl.
     *
     * This ensures coverage for:
     * - pushState/replaceState navigations
     * - Hash-based routing
     * - Dynamic page loads within the same WebView
     */
    private fun hookWebViewClientOnPageStarted(classLoader: ClassLoader, defenseJs: String) {
        try {
            val webViewClientClass = XposedHelpers.findClass(
                "android.webkit.WebViewClient", classLoader
            )

            XposedHelpers.findAndHookMethod(
                webViewClientClass, "onPageStarted",
                "android.webkit.WebView", String::class.java, "android.graphics.Bitmap",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebViewClient.onPageStarted"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val webView = param.args[0] as? WebView ?: return
                        val url = param.args[1] as? String ?: return
                        if (url.startsWith("about:")) return
                        injectDefenseScript(webView, defenseJs)
                    }
                })
            )

            log("hookWebViewClientOnPageStarted: onPageStarted hook installed")
        } catch (e: Throwable) {
            logError("hookWebViewClientOnPageStarted: Failed", e)
        }
    }

    // ========================================================================
    // 4. WebSettings.getUserAgentString() Hook
    // ========================================================================

    /**
     * Hook WebSettings.getUserAgentString() to return the spoofed User-Agent.
     * This ensures that any code reading the UA from WebSettings gets our value.
     */
    private fun hookWebSettingsUserAgent(classLoader: ClassLoader, config: WebViewMaskConfig) {
        if (config.userAgent.isEmpty()) return

        try {
            val webSettingsClass = XposedHelpers.findClass(
                "android.webkit.WebSettings", classLoader
            )

            // Hook getUserAgentString()
            XposedHelpers.findAndHookMethod(
                webSettingsClass, "getUserAgentString",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebSettings.getUserAgentString"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.userAgent
                    }
                })
            )

            // Also hook setUserAgentString to prevent apps from overriding our UA
            // We intercept the set and force our value
            XposedHelpers.findAndHookMethod(
                webSettingsClass, "setUserAgentString", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "WebSettings.setUserAgentString"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Replace whatever UA the app tries to set with our spoofed one
                        param.args[0] = config.userAgent
                    }
                })
            )

            log("hookWebSettingsUserAgent: UA hooks installed")
        } catch (e: Throwable) {
            logError("hookWebSettingsUserAgent: Failed", e)
        }
    }

    // ========================================================================
    // 5. Request Header Modification (Sec-CH-UA, etc.)
    // ========================================================================

    /**
     * Hook WebViewClient.shouldInterceptRequest to modify outgoing request headers.
     *
     * Modifies: User-Agent, Sec-CH-UA, Sec-CH-UA-Platform, Sec-CH-UA-Mobile
     */
    private fun hookRequestHeaders(classLoader: ClassLoader, config: WebViewMaskConfig) {
        if (config.userAgent.isEmpty() && config.secChUa.isEmpty()) return

        try {
            val webViewClientClass = XposedHelpers.findClass(
                "android.webkit.WebViewClient", classLoader
            )

            // Hook shouldInterceptRequest(WebView, WebResourceRequest) — API 21+
            try {
                val webResourceRequestClass = XposedHelpers.findClass(
                    "android.webkit.WebResourceRequest", classLoader
                )

                XposedHelpers.findAndHookMethod(
                    webViewClientClass, "shouldInterceptRequest",
                    "android.webkit.WebView", webResourceRequestClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "WebViewClient.shouldInterceptRequest"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // WebResourceRequest headers are read-only in the standard API,
                            // but we can modify them via reflection on the internal implementation
                            val request = param.args[1] ?: return
                            try {
                                val headersField = request.javaClass.getDeclaredField("mHeaders")
                                headersField.isAccessible = true
                                @Suppress("UNCHECKED_CAST")
                                val headers = headersField.get(request) as? MutableMap<String, String>
                                if (headers != null) {
                                    injectSpoofedHeaders(headers)
                                }
                            } catch (_: Throwable) {
                                // Internal implementation may vary — fail silently
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // shouldInterceptRequest with WebResourceRequest may not be available
            }

            log("hookRequestHeaders: Request header hooks installed")
        } catch (e: Throwable) {
            logError("hookRequestHeaders: Failed", e)
        }
    }


    // ========================================================================
    // Defense JavaScript Builder
    // ========================================================================

    /** Cached spoofed headers for request modification */
    private var cachedSpoofedHeaders: Map<String, String> = emptyMap()

    /**
     * Build the complete defense JavaScript that will be injected into every page.
     *
     * The script is built once per process and reused for all WebView loads.
     * It uses Object.defineProperty to override browser APIs with spoofed values,
     * making the overrides non-enumerable and non-configurable to resist detection.
     *
     * The script uses a seeded xorshift128 PRNG for deterministic noise generation,
     * ensuring the same Profile always produces the same fingerprint.
     */
    private fun buildDefenseJavaScript(
        webviewConfig: WebViewMaskConfig,
        displayConfig: DisplayMaskConfig,
        batteryConfig: BatteryMaskConfig
    ): String {
        // Store headers for request modification
        cachedSpoofedHeaders = buildSpoofedHeadersMap(webviewConfig)

        val sb = StringBuilder(8192)
        sb.append("(function(){")
        sb.append("'use strict';")

        // === PRNG (xorshift128) for deterministic noise ===
        sb.append(buildPrngScript(webviewConfig.canvasNoiseSeed))

        // === 1. Screen Spoofing (Requirement 17.1) ===
        sb.append(buildScreenSpoofScript(displayConfig))

        // === 2. Canvas Noise (Requirement 17.2) ===
        if (webviewConfig.canvasNoiseSeed.isNotEmpty()) {
            sb.append(buildCanvasNoiseScript(webviewConfig.canvasNoiseSeed))
        }

        // === 3. WebGL Spoofing (Requirement 17.3) ===
        if (webviewConfig.gpuVendor.isNotEmpty() || webviewConfig.gpuRenderer.isNotEmpty()) {
            sb.append(buildWebGLSpoofScript(webviewConfig))
        }

        // === 4. AudioContext Noise (Requirement 17.4) ===
        if (webviewConfig.audioNoiseSeed.isNotEmpty()) {
            sb.append(buildAudioNoiseScript(webviewConfig.audioNoiseSeed))
        }

        // === 5. Font Enumeration Defense (Requirement 17.5) ===
        if (webviewConfig.fontList.isNotEmpty()) {
            sb.append(buildFontDefenseScript(webviewConfig.fontList))
        }

        // === 6. Navigator Spoofing (Requirements 17.7, 17.8) ===
        sb.append(buildNavigatorSpoofScript(webviewConfig))

        // === 7. Battery API Spoofing (Requirement 17.9) ===
        sb.append(buildBatterySpoofScript(batteryConfig))

        sb.append("})();")
        return sb.toString()
    }

    // ========================================================================
    // PRNG Script (xorshift128 — deterministic per-Profile)
    // ========================================================================

    /**
     * Build the seeded xorshift128 PRNG JavaScript.
     *
     * This PRNG is used by canvas noise and audio noise to generate
     * deterministic perturbations. Same seed = same noise = same fingerprint.
     *
     * xorshift128 is fast, has good statistical properties, and produces
     * 32-bit values suitable for noise injection.
     */
    private fun buildPrngScript(seed: String): String {
        // Convert seed string to 4 uint32 state values
        val seedHash = seed.hashCode()
        val s0 = seedHash.toLong() and 0xFFFFFFFFL
        val s1 = (seedHash.toLong() * 6364136223846793005L + 1) and 0xFFFFFFFFL
        val s2 = (s1 * 6364136223846793005L + 1) and 0xFFFFFFFFL
        val s3 = (s2 * 6364136223846793005L + 1) and 0xFFFFFFFFL

        return """
var _ts=[${s0},$s1,$s2,$s3];
function _tr(){var t=_ts[3];var s=_ts[0];_ts[3]=_ts[2];_ts[2]=_ts[1];_ts[1]=s;t^=t<<11;t^=t>>>8;_ts[0]=t^s^(s>>>19);return(_ts[0]>>>0)/4294967296;}
"""
    }

    // ========================================================================
    // 1. Screen Spoofing Script
    // ========================================================================

    /**
     * Override screen and window dimension properties.
     *
     * Uses Object.defineProperty on Screen.prototype and Window.prototype
     * to make overrides non-configurable and non-enumerable.
     */
    private fun buildScreenSpoofScript(display: DisplayMaskConfig): String {
        val w = display.widthPixels
        val h = display.heightPixels
        val dpr = display.density

        // Status bar height approximation (24dp * density)
        val statusBarHeight = (24 * dpr).toInt()
        // Navigation bar height approximation (48dp * density)
        val navBarHeight = (48 * dpr).toInt()
        val availH = h - statusBarHeight
        val innerH = h - statusBarHeight - navBarHeight
        val outerH = h

        return """
var _dp=Object.defineProperty.bind(Object);
try{
_dp(Screen.prototype,'width',{get:function(){return $w;},configurable:false});
_dp(Screen.prototype,'height',{get:function(){return $h;},configurable:false});
_dp(Screen.prototype,'availWidth',{get:function(){return $w;},configurable:false});
_dp(Screen.prototype,'availHeight',{get:function(){return $availH;},configurable:false});
_dp(Screen.prototype,'colorDepth',{get:function(){return 24;},configurable:false});
_dp(Screen.prototype,'pixelDepth',{get:function(){return 24;},configurable:false});
_dp(window,'innerWidth',{get:function(){return $w;},configurable:false});
_dp(window,'innerHeight',{get:function(){return $innerH;},configurable:false});
_dp(window,'outerWidth',{get:function(){return $w;},configurable:false});
_dp(window,'outerHeight',{get:function(){return $outerH;},configurable:false});
_dp(window,'devicePixelRatio',{get:function(){return $dpr;},configurable:false});
}catch(e){}
"""
    }

    // ========================================================================
    // 2. Canvas Noise Script
    // ========================================================================

    /**
     * Override HTMLCanvasElement.toDataURL() and CanvasRenderingContext2D.getImageData()
     * to inject per-Profile deterministic noise.
     *
     * The noise is imperceptible (±1 on random color channels of random pixels)
     * but sufficient to produce a unique fingerprint per Profile while remaining
     * consistent across multiple calls within the same Profile.
     *
     * Uses a separate PRNG state seeded from canvasNoiseSeed to ensure
     * canvas noise is independent of other noise sources.
     */
    private fun buildCanvasNoiseScript(canvasNoiseSeed: String): String {
        // Derive a canvas-specific seed
        val cSeed = canvasNoiseSeed.hashCode().toLong() and 0xFFFFFFFFL
        val cs1 = (cSeed * 1103515245L + 12345L) and 0xFFFFFFFFL
        val cs2 = (cs1 * 1103515245L + 12345L) and 0xFFFFFFFFL
        val cs3 = (cs2 * 1103515245L + 12345L) and 0xFFFFFFFFL

        return """
var _cs=[${cSeed},$cs1,$cs2,$cs3];
function _cr(){var t=_cs[3];var s=_cs[0];_cs[3]=_cs[2];_cs[2]=_cs[1];_cs[1]=s;t^=t<<11;t^=t>>>8;_cs[0]=t^s^(s>>>19);return(_cs[0]>>>0)/4294967296;}
(function(){
var _origToDataURL=HTMLCanvasElement.prototype.toDataURL;
var _origGetImageData=CanvasRenderingContext2D.prototype.getImageData;
HTMLCanvasElement.prototype.toDataURL=function(){
try{
var ctx=this.getContext('2d');
if(ctx){
var w=this.width,h=this.height;
var imgData=_origGetImageData.call(ctx,0,0,w,h);
var d=imgData.data;
var len=d.length;
var noiseCount=Math.min(Math.floor(len/40),200);
for(var i=0;i<noiseCount;i++){
var idx=Math.floor(_cr()*len)&~3;
var ch=Math.floor(_cr()*3);
var delta=(_cr()>0.5)?1:-1;
var v=d[idx+ch]+delta;
d[idx+ch]=v>255?255:(v<0?0:v);
}
ctx.putImageData(imgData,0,0);
}
}catch(e){}
return _origToDataURL.apply(this,arguments);
};
CanvasRenderingContext2D.prototype.getImageData=function(){
var imgData=_origGetImageData.apply(this,arguments);
try{
var d=imgData.data;
var len=d.length;
var noiseCount=Math.min(Math.floor(len/40),200);
for(var i=0;i<noiseCount;i++){
var idx=Math.floor(_cr()*len)&~3;
var ch=Math.floor(_cr()*3);
var delta=(_cr()>0.5)?1:-1;
var v=d[idx+ch]+delta;
d[idx+ch]=v>255?255:(v<0?0:v);
}
}catch(e){}
return imgData;
};
})();
"""
    }


    // ========================================================================
    // 3. WebGL Spoofing Script
    // ========================================================================

    /**
     * Override WebGL getParameter() to return spoofed GPU information.
     *
     * Covers:
     * - UNMASKED_VENDOR_WEBGL (extension WEBGL_debug_renderer_info, param 0x9245)
     * - UNMASKED_RENDERER_WEBGL (extension WEBGL_debug_renderer_info, param 0x9246)
     * - VERSION
     * - SHADING_LANGUAGE_VERSION
     * - getExtension() — filter/modify available extensions
     * - getSupportedExtensions() — return spoofed extension list
     */
    private fun buildWebGLSpoofScript(config: WebViewMaskConfig): String {
        val vendor = escapeJsString(config.gpuVendor)
        val renderer = escapeJsString(config.gpuRenderer)
        val glVersion = escapeJsString(config.glVersion.ifEmpty { "WebGL 1.0 (OpenGL ES 2.0 Chromium)" })
        val glslVersion = "WebGL GLSL ES 1.0 (OpenGL ES GLSL ES 1.0 Chromium)"

        // Build extensions array
        val extensions = if (config.glExtensions.isNotEmpty()) {
            config.glExtensions.joinToString(",") { "'${escapeJsString(it)}'" }
        } else {
            // Default common WebGL extensions
            "'ANGLE_instanced_arrays','EXT_blend_minmax','EXT_color_buffer_half_float'," +
                "'EXT_float_blend','EXT_frag_depth','EXT_shader_texture_lod'," +
                "'EXT_texture_filter_anisotropic','OES_element_index_uint'," +
                "'OES_standard_derivatives','OES_texture_float','OES_texture_float_linear'," +
                "'OES_texture_half_float','OES_texture_half_float_linear'," +
                "'OES_vertex_array_object','WEBGL_color_buffer_float'," +
                "'WEBGL_compressed_texture_s3tc','WEBGL_debug_renderer_info'," +
                "'WEBGL_depth_texture','WEBGL_draw_buffers','WEBGL_lose_context'"
        }

        // Derive WebGL noise seed for parameter hash
        val wSeed = (config.webglNoiseSeed.hashCode().toLong() and 0xFFFFFFFFL)

        return """
(function(){
var _glExts=[$extensions];
var _glVendor='$vendor';
var _glRenderer='$renderer';
var _glVersion='$glVersion';
var _glslVersion='$glslVersion';
var _VENDOR=0x9245;
var _RENDERER=0x9246;
var _VERSION=0x1F02;
var _SLVERSION=0x8B8C;
var _proto1=WebGLRenderingContext.prototype;
var _origGetParam1=_proto1.getParameter;
var _origGetExt1=_proto1.getExtension;
var _origGetSupExt1=_proto1.getSupportedExtensions;
_proto1.getParameter=function(p){
if(p===_VENDOR)return _glVendor;
if(p===_RENDERER)return _glRenderer;
if(p===_VERSION)return _glVersion;
if(p===_SLVERSION)return _glslVersion;
return _origGetParam1.call(this,p);
};
_proto1.getExtension=function(name){
if(name==='WEBGL_debug_renderer_info'){
return{UNMASKED_VENDOR_WEBGL:_VENDOR,UNMASKED_RENDERER_WEBGL:_RENDERER};
}
return _origGetExt1.call(this,name);
};
_proto1.getSupportedExtensions=function(){return _glExts.slice();};
try{
var _proto2=WebGL2RenderingContext.prototype;
var _origGetParam2=_proto2.getParameter;
var _origGetExt2=_proto2.getExtension;
var _origGetSupExt2=_proto2.getSupportedExtensions;
_proto2.getParameter=function(p){
if(p===_VENDOR)return _glVendor;
if(p===_RENDERER)return _glRenderer;
if(p===_VERSION)return _glVersion;
if(p===_SLVERSION)return _glslVersion;
return _origGetParam2.call(this,p);
};
_proto2.getExtension=function(name){
if(name==='WEBGL_debug_renderer_info'){
return{UNMASKED_VENDOR_WEBGL:_VENDOR,UNMASKED_RENDERER_WEBGL:_RENDERER};
}
return _origGetExt2.call(this,name);
};
_proto2.getSupportedExtensions=function(){return _glExts.slice();};
}catch(e){}
})();
"""
    }

    // ========================================================================
    // 4. AudioContext Noise Script
    // ========================================================================

    /**
     * Override AudioContext/OfflineAudioContext getChannelData() to inject
     * imperceptible per-Profile noise.
     *
     * The noise amplitude is extremely small (1e-7 to 1e-5 range) to be
     * inaudible but sufficient to alter the audio fingerprint hash.
     *
     * Uses a separate PRNG seeded from audioNoiseSeed for deterministic results.
     */
    private fun buildAudioNoiseScript(audioNoiseSeed: String): String {
        val aSeed = audioNoiseSeed.hashCode().toLong() and 0xFFFFFFFFL
        val as1 = (aSeed * 1664525L + 1013904223L) and 0xFFFFFFFFL
        val as2 = (as1 * 1664525L + 1013904223L) and 0xFFFFFFFFL
        val as3 = (as2 * 1664525L + 1013904223L) and 0xFFFFFFFFL

        return """
(function(){
var _as=[${aSeed},$as1,$as2,$as3];
function _ar(){var t=_as[3];var s=_as[0];_as[3]=_as[2];_as[2]=_as[1];_as[1]=s;t^=t<<11;t^=t>>>8;_as[0]=t^s^(s>>>19);return(_as[0]>>>0)/4294967296;}
var _origGetChannelData=AudioBuffer.prototype.getChannelData;
AudioBuffer.prototype.getChannelData=function(ch){
var data=_origGetChannelData.call(this,ch);
try{
var len=data.length;
var noiseCount=Math.min(Math.floor(len/100),500);
for(var i=0;i<noiseCount;i++){
var idx=Math.floor(_ar()*len);
data[idx]+=(_ar()-0.5)*0.0001;
}
}catch(e){}
return data;
};
try{
var _origCopyFrom=AudioBuffer.prototype.copyFromChannel;
if(_origCopyFrom){
AudioBuffer.prototype.copyFromChannel=function(dest,ch,off){
_origCopyFrom.call(this,dest,ch,off||0);
try{
var len=dest.length;
var noiseCount=Math.min(Math.floor(len/100),500);
for(var i=0;i<noiseCount;i++){
var idx=Math.floor(_ar()*len);
dest[idx]+=(_ar()-0.5)*0.0001;
}
}catch(e){}
};
}
}catch(e){}
var _origGetFloat=null;
try{_origGetFloat=AnalyserNode.prototype.getFloatFrequencyData;}catch(e){}
if(_origGetFloat){
AnalyserNode.prototype.getFloatFrequencyData=function(arr){
_origGetFloat.call(this,arr);
try{
var len=arr.length;
var noiseCount=Math.min(Math.floor(len/20),100);
for(var i=0;i<noiseCount;i++){
var idx=Math.floor(_ar()*len);
arr[idx]+=(_ar()-0.5)*0.01;
}
}catch(e){}
};
}
})();
"""
    }

    // ========================================================================
    // 5. Font Enumeration Defense Script
    // ========================================================================

    /**
     * Defense against font enumeration fingerprinting.
     *
     * Font fingerprinting works by measuring text width/height with different fonts
     * and comparing against a known baseline. We override the measurement APIs
     * to report consistent dimensions for our spoofed font list.
     *
     * Strategy:
     * - Override document.fonts.check() to only report fonts in our list
     * - Override offsetWidth/offsetHeight on elements with font-family detection patterns
     */
    private fun buildFontDefenseScript(fontList: List<String>): String {
        val fontsJs = fontList.joinToString(",") { "'${escapeJsString(it)}'" }

        return """
(function(){
var _spoofedFonts=new Set([$fontsJs]);
var _baseFonts=['monospace','sans-serif','serif'];
if(document.fonts&&document.fonts.check){
var _origCheck=document.fonts.check.bind(document.fonts);
document.fonts.check=function(font,text){
try{
var parts=font.split(',');
for(var i=0;i<parts.length;i++){
var f=parts[i].trim().replace(/['"]/g,'');
if(_baseFonts.indexOf(f)>=0)continue;
if(!_spoofedFonts.has(f))return false;
}
}catch(e){}
return _origCheck(font,text||'');
};
}
if(document.fonts&&document.fonts.forEach){
var _origForEach=document.fonts.forEach.bind(document.fonts);
document.fonts.forEach=function(cb,thisArg){
_spoofedFonts.forEach(function(f){
try{cb.call(thisArg||null,{family:f,style:'normal',weight:'400',stretch:'normal',unicodeRange:'U+0-10FFFF',variant:'normal',featureSettings:'normal',display:'auto',loaded:Promise.resolve()});}catch(e){}
});
};
}
})();
"""
    }


    // ========================================================================
    // 6. Navigator Spoofing Script
    // ========================================================================

    /**
     * Override navigator properties to match the spoofed Profile.
     *
     * Covers:
     * - navigator.hardwareConcurrency — CPU core count
     * - navigator.deviceMemory — RAM in GB
     * - navigator.platform — OS platform string
     * - navigator.userAgentData — NavigatorUAData object (Client Hints)
     * - navigator.plugins — PluginArray (empty for mobile)
     * - navigator.mimeTypes — MimeTypeArray (empty for mobile)
     * - navigator.languages — language preference list
     */
    private fun buildNavigatorSpoofScript(config: WebViewMaskConfig): String {
        val cores = config.hardwareConcurrency
        val memory = config.deviceMemory
        val platform = escapeJsString(config.platform.ifEmpty { "Linux armv81" })
        val ua = escapeJsString(config.userAgent)
        val secChUa = escapeJsString(config.secChUa)
        val languages = config.languages.joinToString(",") { "'${escapeJsString(it)}'" }

        // Parse Sec-CH-UA for userAgentData brands
        // Format: "Chromium";v="120", "Not A(Brand";v="99"
        val brands = parseBrandsFromSecChUa(config.secChUa)

        return """
(function(){
var _dp=Object.defineProperty.bind(Object);
var _nav=Navigator.prototype;
try{
_dp(_nav,'hardwareConcurrency',{get:function(){return $cores;},configurable:false,enumerable:true});
_dp(_nav,'deviceMemory',{get:function(){return $memory;},configurable:false,enumerable:true});
_dp(_nav,'platform',{get:function(){return '$platform';},configurable:false,enumerable:true});
_dp(_nav,'languages',{get:function(){return [$languages];},configurable:false,enumerable:true});
_dp(_nav,'language',{get:function(){return ${if (config.languages.isNotEmpty()) "'${escapeJsString(config.languages[0])}'" else "'zh-CN'"};},configurable:false,enumerable:true});
_dp(_nav,'userAgent',{get:function(){return '$ua';},configurable:false,enumerable:true});
_dp(_nav,'appVersion',{get:function(){return '${escapeJsString(ua.removePrefix("Mozilla/"))}';},configurable:false,enumerable:true});
}catch(e){}
try{
_dp(_nav,'plugins',{get:function(){return{length:0,item:function(){return null;},namedItem:function(){return null;},refresh:function(){}};},configurable:false,enumerable:true});
_dp(_nav,'mimeTypes',{get:function(){return{length:0,item:function(){return null;},namedItem:function(){return null;}};},configurable:false,enumerable:true});
}catch(e){}
try{
var _uaData={
brands:[$brands],
mobile:true,
platform:'Android',
getHighEntropyValues:function(hints){
return Promise.resolve({
architecture:'arm',
bitness:'64',
brands:[$brands],
fullVersionList:[$brands],
mobile:true,
model:'',
platform:'Android',
platformVersion:'14.0.0',
uaFullVersion:'120.0.6099.144'
});
},
toJSON:function(){return{brands:this.brands,mobile:this.mobile,platform:this.platform};}
};
_dp(_nav,'userAgentData',{get:function(){return _uaData;},configurable:false,enumerable:true});
}catch(e){}
})();
"""
    }

    // ========================================================================
    // 7. Battery API Spoofing Script
    // ========================================================================

    /**
     * Override navigator.getBattery() to return spoofed battery values.
     *
     * Returns a fake BatteryManager object with values from the Profile's
     * battery configuration, ensuring consistency between the Java-level
     * BatteryManager hooks and the JavaScript Battery API.
     */
    private fun buildBatterySpoofScript(battery: BatteryMaskConfig): String {
        val level = battery.capacityPercent / 100.0
        val charging = battery.status == 2 || battery.status == 5 // CHARGING or FULL
        // Estimate charging/discharging time
        val chargingTime = if (charging) {
            ((100 - battery.capacityPercent) * 60).coerceAtLeast(0) // seconds remaining
        } else {
            Int.MAX_VALUE // Infinity when not charging
        }
        val dischargingTime = if (!charging) {
            (battery.capacityPercent * 120).coerceAtLeast(0) // rough estimate
        } else {
            Int.MAX_VALUE // Infinity when charging
        }

        return """
(function(){
var _batteryData={
charging:${charging},
chargingTime:${if (charging) chargingTime else "Infinity"},
dischargingTime:${if (!charging) dischargingTime else "Infinity"},
level:$level,
addEventListener:function(){},
removeEventListener:function(){},
dispatchEvent:function(){return true;},
onchargingchange:null,
onchargingtimechange:null,
ondischargingtimechange:null,
onlevelchange:null
};
var _dp=Object.defineProperty.bind(Object);
try{
_dp(Navigator.prototype,'getBattery',{value:function(){return Promise.resolve(_batteryData);},configurable:false,writable:false,enumerable:true});
}catch(e){}
})();
"""
    }

    // ========================================================================
    // Helper Methods
    // ========================================================================

    /**
     * Inject the defense script into a WebView via evaluateJavascript.
     *
     * evaluateJavascript runs the script in the page's JavaScript context,
     * allowing us to override prototypes and define properties.
     */
    private fun injectDefenseScript(webView: WebView, script: String) {
        try {
            webView.evaluateJavascript(script, null)
        } catch (e: Throwable) {
            // evaluateJavascript may fail if WebView is not ready or destroyed
            logError("injectDefenseScript: Failed", e)
        }
    }

    /**
     * Inject defense script into HTML content by prepending a <script> tag.
     *
     * This is used for loadData/loadDataWithBaseURL where we can modify
     * the HTML content directly before it's loaded.
     */
    private fun injectScriptIntoHtml(html: String, script: String): String {
        val scriptTag = "<script>$script</script>"

        // Try to inject after <head> tag for earliest execution
        val headIndex = html.indexOf("<head>", ignoreCase = true)
        if (headIndex >= 0) {
            val insertPos = headIndex + "<head>".length
            return html.substring(0, insertPos) + scriptTag + html.substring(insertPos)
        }

        // Try to inject after <html> tag
        val htmlIndex = html.indexOf("<html", ignoreCase = true)
        if (htmlIndex >= 0) {
            val closeTag = html.indexOf('>', htmlIndex)
            if (closeTag >= 0) {
                val insertPos = closeTag + 1
                return html.substring(0, insertPos) + scriptTag + html.substring(insertPos)
            }
        }

        // Fallback: prepend to the entire content
        return scriptTag + html
    }

    /**
     * Inject spoofed HTTP headers into a mutable headers map.
     */
    private fun injectSpoofedHeaders(headers: MutableMap<String, String>) {
        cachedSpoofedHeaders.forEach { (key, value) ->
            headers[key] = value
        }
    }

    /**
     * Build the map of spoofed HTTP headers from WebView config.
     */
    private fun buildSpoofedHeadersMap(config: WebViewMaskConfig): Map<String, String> {
        val headers = mutableMapOf<String, String>()

        if (config.userAgent.isNotEmpty()) {
            headers["User-Agent"] = config.userAgent
        }
        if (config.secChUa.isNotEmpty()) {
            headers["Sec-CH-UA"] = config.secChUa
        }
        if (config.platform.isNotEmpty()) {
            headers["Sec-CH-UA-Platform"] = "\"${config.platform}\""
        } else {
            headers["Sec-CH-UA-Platform"] = "\"Android\""
        }
        headers["Sec-CH-UA-Mobile"] = "?1"

        return headers
    }

    /**
     * Parse Sec-CH-UA header string into JavaScript brand objects.
     *
     * Input format: "Chromium";v="120", "Not A(Brand";v="99"
     * Output: {brand:'Chromium',version:'120'},{brand:'Not A(Brand',version:'99'}
     */
    private fun parseBrandsFromSecChUa(secChUa: String): String {
        if (secChUa.isEmpty()) {
            // Default brands for Chrome on Android
            return "{brand:'Chromium',version:'120'},{brand:'Not_A Brand',version:'8'},{brand:'Google Chrome',version:'120'}"
        }

        val brands = mutableListOf<String>()
        // Parse format: "BrandName";v="Version"
        val regex = Regex(""""([^"]+)";v="([^"]+)"""")
        for (match in regex.findAll(secChUa)) {
            val brand = escapeJsString(match.groupValues[1])
            val version = escapeJsString(match.groupValues[2])
            brands.add("{brand:'$brand',version:'$version'}")
        }

        return if (brands.isNotEmpty()) {
            brands.joinToString(",")
        } else {
            "{brand:'Chromium',version:'120'},{brand:'Not_A Brand',version:'8'},{brand:'Google Chrome',version:'120'}"
        }
    }

    /**
     * Escape a string for safe inclusion in JavaScript string literals.
     * Handles: single quotes, backslashes, newlines, carriage returns, null bytes.
     */
    private fun escapeJsString(input: String): String {
        return input
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\u0000", "")
            .replace("</script>", "<\\/script>")
    }

    // ========================================================================
    // Canvas noise seed parsing (Task 11.3)
    // ========================================================================

    /**
     * Parse `canvas_noise_seed` string from
     * [ConfigBridge.WebViewMaskConfig] into a 64-bit Long whose bit pattern
     * matches the Rust FFI `u64` parameter.
     *
     * Accepts:
     * - Decimal u64 string (e.g. `"18446744073709551615"`) — the canonical
     *   format produced by Tiger_App's
     *   `CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed(profileId)` (Task 10.1).
     *   Values above `Long.MAX_VALUE` are accepted and bit-preserved via
     *   `toULong().toLong()`.
     * - Empty string → `null` (fall back to JS backend, semantically
     *   equivalent to "noise disabled" per Req 6 AC 7).
     * - Unparseable → `null` (caller logs and falls back to JS backend).
     *
     * This matches the contract used by the `rust_xoshiro` backend in
     * `design.md` §3.6 and the FFI declaration in
     * `CanvasNoiseBridge.apply(seed: Long, pixels: ByteArray)`.
     *
     * @param seedStr the raw `canvasNoiseSeed` string from the Profile
     * @return the parsed 64-bit seed, or `null` when it cannot be used
     */
    private fun parseCanvasNoiseSeed(seedStr: String): Long? {
        if (seedStr.isEmpty()) return null
        return try {
            // `toULong()` accepts the full u64 domain [0, 2^64 - 1];
            // `.toLong()` reinterprets the bit pattern without losing
            // information, matching how the Rust FFI does `jlong as u64`.
            seedStr.toULong().toLong()
        } catch (_: NumberFormatException) {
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
