package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.NfcMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * NFC hardware info spoofing hooks.
 *
 * Hooks:
 * - NfcAdapter.isEnabled() → return spoofed NFC enabled state
 * - NfcAdapter.isSecureNfcEnabled() → return spoofed secure NFC state
 * - NfcAdapter.getDefaultAdapter(Context) → return null if NFC not available
 *
 * NFC presence/absence is a device fingerprinting vector. Some budget devices
 * lack NFC, while flagships always have it. By controlling the NFC state,
 * we can make the device appear consistent with the spoofed model.
 *
 * The NFC configuration comes from [NfcMaskConfig]:
 * - nfcEnabled: whether NFC appears enabled
 * - secureNfcEnabled: whether Secure NFC appears enabled (Android 10+)
 * - nfcAvailable: whether NFC hardware appears present at all
 *
 * Requirements: 19.4
 */
@SuppressLint("PrivateApi")
object NfcMaskHook {

    private const val TAG = "Tiger.NfcMask"

    /**
     * Install NFC spoofing hooks.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val nfcConfig = config.nfc
        val classLoader = lpparam.classLoader

        // Hook NfcAdapter.getDefaultAdapter(Context)
        hookGetDefaultAdapter(classLoader, nfcConfig)

        // Hook NfcAdapter.isEnabled()
        hookIsEnabled(classLoader, nfcConfig)

        // Hook NfcAdapter.isSecureNfcEnabled() (Android 10+)
        hookIsSecureNfcEnabled(classLoader, nfcConfig)

        log("install: NFC hooks installed for ${lpparam.packageName} " +
            "(available=${nfcConfig.nfcAvailable}, enabled=${nfcConfig.nfcEnabled})")
    }

    // ========================================================================
    // NfcAdapter.getDefaultAdapter(Context) Hook
    // ========================================================================

    /**
     * Hook NfcAdapter.getDefaultAdapter(Context) to return null when NFC
     * hardware should appear unavailable on the spoofed device model.
     *
     * When nfcAvailable=false, returning null from getDefaultAdapter() signals
     * to the target app that the device has no NFC hardware at all.
     * This is the standard Android behavior for devices without NFC.
     */
    private fun hookGetDefaultAdapter(classLoader: ClassLoader, nfcConfig: NfcMaskConfig) {
        try {
            val nfcAdapterClass = XposedHelpers.findClass(
                "android.nfc.NfcAdapter", classLoader
            )

            // Hook static getDefaultAdapter(Context)
            XposedHelpers.findAndHookMethod(
                nfcAdapterClass, "getDefaultAdapter",
                android.content.Context::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "NfcAdapter.getDefaultAdapter"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (!nfcConfig.nfcAvailable) {
                            // Device model has no NFC → return null
                            param.result = null
                        }
                        // If nfcAvailable=true, let the real adapter through
                        // (isEnabled/isSecureNfcEnabled hooks will handle state)
                    }
                })
            )

            log("hookGetDefaultAdapter: Hooked (nfcAvailable=${nfcConfig.nfcAvailable})")
        } catch (e: Throwable) {
            logError("hookGetDefaultAdapter: Failed", e)
        }
    }

    // ========================================================================
    // NfcAdapter.isEnabled() Hook
    // ========================================================================

    /**
     * Hook NfcAdapter.isEnabled() to return the spoofed NFC enabled state.
     *
     * This controls whether NFC appears to be turned on in the device settings.
     * Must be consistent with nfcAvailable — if NFC hardware is not available,
     * this method shouldn't be reachable (getDefaultAdapter returns null).
     */
    private fun hookIsEnabled(classLoader: ClassLoader, nfcConfig: NfcMaskConfig) {
        try {
            val nfcAdapterClass = XposedHelpers.findClass(
                "android.nfc.NfcAdapter", classLoader
            )

            XposedHelpers.findAndHookMethod(
                nfcAdapterClass, "isEnabled",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "NfcAdapter.isEnabled"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (!nfcConfig.nfcAvailable) {
                            // No NFC hardware → always disabled
                            param.result = false
                        } else {
                            param.result = nfcConfig.nfcEnabled
                        }
                    }
                })
            )

            log("hookIsEnabled: Hooked → ${nfcConfig.nfcEnabled}")
        } catch (e: Throwable) {
            logError("hookIsEnabled: Failed", e)
        }
    }

    // ========================================================================
    // NfcAdapter.isSecureNfcEnabled() Hook (Android 10+)
    // ========================================================================

    /**
     * Hook NfcAdapter.isSecureNfcEnabled() to return the spoofed secure NFC state.
     *
     * Secure NFC (Android 10+) requires the screen to be unlocked for NFC
     * transactions. This is a minor fingerprinting vector but should be
     * consistent with the spoofed device model's capabilities.
     */
    private fun hookIsSecureNfcEnabled(classLoader: ClassLoader, nfcConfig: NfcMaskConfig) {
        try {
            val nfcAdapterClass = XposedHelpers.findClass(
                "android.nfc.NfcAdapter", classLoader
            )

            // isSecureNfcEnabled() was added in Android 10 (API 29)
            XposedHelpers.findAndHookMethod(
                nfcAdapterClass, "isSecureNfcEnabled",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "NfcAdapter.isSecureNfcEnabled"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (!nfcConfig.nfcAvailable || !nfcConfig.nfcEnabled) {
                            // No NFC or NFC disabled → secure NFC also disabled
                            param.result = false
                        } else {
                            param.result = nfcConfig.secureNfcEnabled
                        }
                    }
                })
            )

            log("hookIsSecureNfcEnabled: Hooked → ${nfcConfig.secureNfcEnabled}")
        } catch (e: Throwable) {
            // isSecureNfcEnabled may not exist on older API levels — safe to ignore
            logError("hookIsSecureNfcEnabled: Failed (may not exist on this API level)", e)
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
