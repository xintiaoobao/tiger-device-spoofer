package com.tiger.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.bridge.NativeHookBridge
import com.tiger.xposed.bridge.HookTracerBridge
import com.tiger.xposed.bridge.PluginHookBridge
import com.tiger.xposed.hooks.DeviceMaskHook
import com.tiger.xposed.hooks.SimMaskHook
import com.tiger.xposed.hooks.LocationMaskHook
import com.tiger.xposed.hooks.AppHideHook
import com.tiger.xposed.hooks.AppHideHookHMA
import com.tiger.xposed.hooks.SensorHook
import com.tiger.xposed.hooks.WebViewShieldHook
import com.tiger.xposed.hooks.ResourceMaskHook
import com.tiger.xposed.hooks.DetectionEvasionHook
import com.tiger.xposed.hooks.IntegrityBypassHook
import com.tiger.xposed.hooks.HoneyPotHook
import com.tiger.xposed.hooks.BiometricBypassHook
import com.tiger.xposed.hooks.DisplayHooks
import com.tiger.xposed.hooks.LocaleOverrideHook
import com.tiger.xposed.hooks.HardwareMaskHook
import com.tiger.xposed.hooks.NetworkReplayHook
import com.tiger.xposed.hooks.OaidHookModule
import com.tiger.xposed.hooks.MiuiHookModule
import com.tiger.xposed.hooks.LockscreenSpoofHook
import com.tiger.xposed.hooks.SkipLockscreenHook
import com.tiger.xposed.hooks.A11yHideHook
import com.tiger.xposed.hooks.InstallTimeHook
import com.tiger.xposed.hooks.TlsJa3Hook
import com.tiger.xposed.hooks.SubscriptionTripleHook
import com.tiger.xposed.hooks.LocationServiceDualHook
import com.tiger.xposed.hooks.NtnPhoneHook

/**
 * Tiger Xposed Module entry point.
 *
 * Implements both [IXposedHookLoadPackage] (per-app hook registration)
 * and [IXposedHookZygoteInit] (earliest system-wide initialization).
 *
 * Lifecycle:
 * 1. initZygote — called once at Zygote start, before any app forks.
 *    Used for native /proc/self/maps filtering setup.
 * 2. handleLoadPackage — called for each app process that loads.
 *    Fetches config, checks whitelist, registers per-app hooks.
 */
class Main : IXposedHookLoadPackage, IXposedHookZygoteInit {

    companion object {
        private const val TAG = "Tiger"

        /**
         * Global flag indicating whether HookTracer is enabled.
         * Checked by [com.tiger.xposed.util.HotSwappableHook] on every hook invocation.
         * When false, tracing has zero overhead (simple boolean check).
         */
        @Volatile
        @JvmStatic
        var hookTracerEnabled: Boolean = false
            private set
    }

    // ========================================================================
    // IXposedHookZygoteInit — Earliest initialization
    // ========================================================================

    /**
     * Called at Zygote start, before any application process is forked.
     * This is the earliest possible hook point.
     *
     * Used to initialize native /proc/self/maps filtering so that when
     * target apps read their own maps file, Xposed/Magisk/Tiger entries
     * are already being intercepted at the native level.
     */
    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        try {
            NativeHookBridge.initMapsFilter()
            log("initZygote: Native maps filter initialized")
        } catch (e: Throwable) {
            logError("initZygote: Failed to init native maps filter", e)
        }
    }

    // ========================================================================
    // IXposedHookLoadPackage — Per-app hook registration
    // ========================================================================

    /**
     * Called when each application package is loaded.
     * This is where we decide which hooks to install for the target app.
     *
     * Flow:
     * 1. Fetch config from ConfigProvider (with signature verification)
     * 2. Check if package is whitelisted (excluded from all hooks)
     * 3. Register hooks per per-app rules (category toggles)
     * 4. Always install detection evasion, integrity bypass, and honeypot hooks
     * 5. Optionally install biometric bypass and hook tracer
     */
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName

        // Never hook our own package — Tiger must not touch com.tiger.mask.
        if (pkg == "com.tiger.mask") return

        // Initialize CrashReportBridge context for this process so hook exceptions
        // can be reported back to the Tiger app. This is a best-effort attempt —
        // system processes (android / com.android.systemui / com.android.phone) may
        // not have a currentApplication at this point; the catch-all silently tolerates it.
        try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val currentApp = activityThread.getMethod("currentApplication")
            val context = currentApp.invoke(null) as? android.content.Context
            if (context != null) {
                CrashReportBridge.setContext(context)
            }
        } catch (_: Throwable) {
            // Non-fatal: crash reporting will be unavailable but hooks still work
        }

        // 1. Fetch config from ConfigProvider (with signature verification + HMAC)
        val config = try {
            ConfigBridge.fetchConfig(pkg)
        } catch (e: Throwable) {
            logError("handleLoadPackage: Failed to fetch config for $pkg", e)
            return
        }

        // No config available — module not configured or provider unreachable
        if (config == null) return

        // 2. Per-process dispatch.
        //
        // System processes (system_server / SystemUI / Telephony) do NOT fall through
        // to the Target_App pipeline (installCategoryHooks / installAlwaysOnHooks /
        // installOptionalHooks). They receive ONLY the cross-process hooks specified
        // by the Tiger-Panda-Parity spec (Req 2 / 3 / 4 / 8 / 10) via dedicated
        // sub-dispatch functions. Module-level exception isolation continues to be
        // provided by `safeInstall` at each registration site inside those helpers.
        when (pkg) {
            "android" -> {
                installSystemServerHooks(lpparam, config)
                return
            }
            "com.android.systemui" -> {
                installSystemUiHooks(lpparam, config)
                return
            }
            "com.android.phone" -> {
                installTelephonyProcessHooks(lpparam, config)
                return
            }
        }

        // 3. Target_App path — existing flow preserved.

        // Check whitelist — whitelisted apps get zero hooks.
        if (config.isWhitelisted(pkg)) {
            log("handleLoadPackage: $pkg is whitelisted, skipping all hooks")
            return
        }

        // Update global tracer state (Target_App only — system processes do not
        // participate in the HotSwappableHook tracer instrumentation).
        hookTracerEnabled = config.hookTracerEnabled

        // Register hooks per per-app rules.
        val perApp = config.getPerAppRule(pkg)
        installCategoryHooks(lpparam, config, perApp)

        // Always install: DetectionEvasion, IntegrityBypass, HoneyPot
        // These are critical for anti-detection and must run regardless of per-app toggles.
        installAlwaysOnHooks(lpparam, config)

        // Optional: BiometricBypass (only if explicitly enabled per-app).
        installOptionalHooks(lpparam, config, perApp)

        log("handleLoadPackage: Hooks installed for $pkg")
    }

    // ========================================================================
    // Hook Installation — Cross-process dispatchers (Tiger-Panda-Parity spec)
    // ========================================================================
    //
    // The three functions below are invoked only when handleLoadPackage receives
    // a system process (android / com.android.systemui / com.android.phone) and
    // are explicitly scoped to the Tiger-Panda-Parity spec's cross-process
    // hooks (Req 2 / 3 / 4 / 8 / 10). They are skeletons at this point; concrete
    // module registration is wired up in Task 19 of the parity spec.
    //
    // Invariants:
    //   - Each concrete module registration inside these helpers MUST be wrapped
    //     in `safeInstall("<ModuleName>") { ... }` so that one module's failure
    //     cannot propagate to others in the same process (Req cross-cutting 1,
    //     see design.md §6.3).
    //   - These helpers MUST NOT invoke installCategoryHooks / installAlwaysOnHooks /
    //     installOptionalHooks — those are Target_App-only pipelines whose hooks
    //     target client-side Android APIs, not server-side classes.

    /**
     * Dispatcher for the `system_server` process (pkg == "android").
     *
     * Planned modules (Task 19):
     *  - LockscreenSpoofHook.installForSystemServer (Req 2 AC 2)
     *  - SubscriptionTripleHook.install             (Req 3 AC 1, system_server path)
     *  - LocationServiceDualHook.install            (Req 4 AC 1)
     *  - A11yHideHook.installForSystemServer        (Req 8)
     */
    private fun installSystemServerHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload
    ) {
        safeInstall("LockscreenSpoof.systemServer") { LockscreenSpoofHook.install(lpparam, config) }
        safeInstall("SubscriptionTriple.systemServer") { SubscriptionTripleHook.install(lpparam, config) }
        safeInstall("NtnPhone.systemServer") { NtnPhoneHook.install(lpparam, config) }
        safeInstall("LocationServiceDual") { LocationServiceDualHook.install(lpparam, config) }
        safeInstall("A11yHide.systemServer") { A11yHideHook.install(lpparam, config) }
    }

    /**
     * Dispatcher for the SystemUI process (pkg == "com.android.systemui").
     *
     * Planned modules (Task 19):
     *  - LockscreenSpoofHook.installForSystemUI (Req 2 AC 3)
     */
    private fun installSystemUiHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload
    ) {
        safeInstall("LockscreenSpoof.systemUI") { LockscreenSpoofHook.install(lpparam, config) }
    }

    /**
     * Dispatcher for the Telephony process (pkg == "com.android.phone").
     *
     * Planned modules (Task 19):
     *  - SubscriptionTripleHook.install (Req 3 AC 1, com.android.phone path)
     *  - NtnPhoneHook.install           (Req 10 AC 1)
     */
    private fun installTelephonyProcessHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload
    ) {
        safeInstall("SubscriptionTriple.phone") { SubscriptionTripleHook.install(lpparam, config) }
        safeInstall("NtnPhone") { NtnPhoneHook.install(lpparam, config) }
    }

    // ========================================================================
    // Hook Installation — Category-based
    // ========================================================================

    /**
     * Install hooks based on per-app category toggles.
     * Each category can be independently enabled/disabled per target app.
     * If no per-app rule exists, all categories default to enabled.
     */
    private fun installCategoryHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        perApp: ConfigBridge.PerAppConfig?
    ) {
        // Device identifiers (Build.*, SystemProperties, IMEI, MAC, etc.)
        if (perApp?.deviceEnabled != false) {
            safeInstall("DeviceMask") { DeviceMaskHook.install(lpparam, config) }
            safeInstall("Display") { DisplayHooks.install(lpparam, config) }
        }

        // SIM / Carrier / eSIM / 5G NR
        if (perApp?.simEnabled != false) {
            safeInstall("SimMask") { SimMaskHook.install(lpparam, config) }
        }

        // GPS / NMEA / Cell / WiFi location
        if (perApp?.locationEnabled != false) {
            safeInstall("LocationMask") { LocationMaskHook.install(lpparam, config) }
        }

        // Application hiding (PackageManager, filesystem, process).
        //
        // Registration order inside this group is load-bearing: AppHideHookHMA
        // MUST be registered BEFORE the legacy AppHideHook during the Req 1
        // parity transition (Req 1 AC 5 — HMA-backed filtering takes precedence,
        // while AppHideHook remains as a fall-through safety net). LSPosed
        // invokes afterHookedMethod in registration order; the later-registered
        // AppHideHook sees HMA's already-filtered `param.result` and either
        // passes it through or adds its legacy pattern match.
        if (perApp?.appHideEnabled != false) {
            safeInstall("AppHideHookHMA") { AppHideHookHMA.install(lpparam, config) }
            safeInstall("AppHide") { AppHideHook.install(lpparam, config) }
        }

        // Lockscreen spoofing group (Tiger-Panda-Parity Req 2 / Req 9).
        //
        // Registration order inside this group is load-bearing: LockscreenSpoofHook
        // MUST be registered BEFORE SkipLockscreenHook (Req 9 AC 6). LSPosed
        // invokes afterHookedMethod in registration order, so the later-registered
        // SkipLockscreenHook is the one that sees the last chance to rewrite
        // `param.result` on overlapping client-side methods (`isKeyguardSecure` /
        // `isDeviceSecure` on `android.app.KeyguardManager`). SkipLockscreenHook
        // self-defers to `lockscreen_spoof_mode` per Req 9 AC 5 (see design.md §2).
        //
        // The per-app `lockscreenEnabled` toggle gates registration of BOTH
        // modules; the finer-grained off/secure/insecure selection lives in the
        // per-app `lockscreenSpoofMode` field, which each module reads itself.
        if (perApp?.lockscreenEnabled != false) {
            safeInstall("LockscreenSpoof") { LockscreenSpoofHook.install(lpparam, config) }
            // SkipLockscreenHook MUST be registered AFTER LockscreenSpoofHook (Req 9 AC 6).
            // LSPosed invokes afterHookedMethod in registration order, so the later-
            // registered SkipLockscreenHook gets the final say on overlapping
            // client-side methods (`isKeyguardSecure` / `isDeviceSecure` on
            // `android.app.KeyguardManager`). SkipLockscreenHook self-defers to
            // `lockscreen_spoof_mode` per Req 9 AC 5.
            safeInstall("SkipLockscreen") { SkipLockscreenHook.install(lpparam, config) }
        }

        // Accessibility-hide group (Tiger-Panda-Parity Req 8).
        //
        // Gated by per-app `a11yEnabled`; the global `hideAccessibilityEnabled`
        // and per-app `hideAccessibilityEnabledOverride` are consumed inside the
        // module itself (see design.md §3.8 resolution table).
        if (perApp?.a11yEnabled != false) {
            safeInstall("A11yHide") { A11yHideHook.install(lpparam, config) }
        }

        // Sensor fingerprint spoofing
        if (perApp?.sensorEnabled != false) {
            safeInstall("Sensor") { SensorHook.install(lpparam, config) }
        }

        // WebView deep fingerprint defense (Canvas/WebGL/Audio/Font/UA)
        if (perApp?.webviewEnabled != false) {
            safeInstall("WebViewShield") { WebViewShieldHook.install(lpparam, config) }
        }

        // Install-time spoofing group (Tiger-Panda-Parity Req 7).
        //
        // Gated by per-app `installTimeEnabled`; the global
        // `config.installTimeEnabled` short-circuit (Req 7 AC 5) is enforced
        // inside InstallTimeHook.install itself so module ordering and the
        // category dispatch remain uniform with the rest of the pipeline.
        if (perApp?.installTimeEnabled != false) {
            safeInstall("InstallTime") { InstallTimeHook.install(lpparam, config) }
        }

        // Battery / CPU / Memory / Storage spoofing
        if (perApp?.batteryEnabled != false) {
            safeInstall("ResourceMask") { ResourceMaskHook.install(lpparam, config) }
        }

        // Hardware peripheral spoofing (Camera, Bluetooth, NFC, Audio)
        if (perApp?.cameraEnabled != false || perApp?.bluetoothEnabled != false) {
            safeInstall("HardwareMask") { HardwareMaskHook.install(lpparam, config) }
        }

        // Locale / Timezone override
        safeInstall("LocaleOverride") { LocaleOverrideHook.install(lpparam, config, perApp) }
    }

    // ========================================================================
    // Hook Installation — Always-on (anti-detection critical)
    // ========================================================================

    /**
     * Install hooks that must always be active regardless of per-app rules.
     * These are essential for maintaining the illusion of a clean device.
     */
    private fun installAlwaysOnHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload
    ) {
        // Root / Xposed / Emulator / Frida detection evasion
        safeInstall("DetectionEvasion") { DetectionEvasionHook.install(lpparam, config) }

        // Play Integrity / SafetyNet / Widevine bypass
        safeInstall("IntegrityBypass") { IntegrityBypassHook.install(lpparam, config) }

        // Advertising ID / Attribution honeypot (AAID, OAID, etc.)
        safeInstall("HoneyPot") { HoneyPotHook.install(lpparam, config) }

        // OAID bindService intercept — redirects OAID SDK bindings to Tiger's OAIDService
        safeInstall("OaidHook") { OaidHookModule.install(lpparam, config) }

        // MIUI/HyperOS specific hooks — intercepts Xiaomi system package identifiers
        // Self-gates on MIUI detection: no-op on non-MIUI ROMs
        safeInstall("MiuiHook") { MiuiHookModule.install(lpparam, config) }
    }

    // ========================================================================
    // Hook Installation — Optional (per-app explicit enable)
    // ========================================================================

    /**
     * Install hooks that require explicit per-app opt-in.
     * These are potentially dangerous or app-specific features.
     */
    private fun installOptionalHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        perApp: ConfigBridge.PerAppConfig?
    ) {
        // Biometric bypass — only if explicitly enabled for this app
        val biometricMode = perApp?.biometricBypass
        if (biometricMode != null && biometricMode != "off") {
            safeInstall("BiometricBypass") {
                BiometricBypassHook.install(lpparam, config, biometricMode)
            }
        }

        // HookTracer — if globally enabled, install trace instrumentation
        if (hookTracerEnabled) {
            safeInstall("HookTracer") { HookTracerBridge.installTracer(lpparam) }
        }

        // Network Traffic Replay — intercept HTTP requests and return template responses
        // Always install; the hook self-disables if no templates are loaded from ContentProvider
        safeInstall("NetworkReplay") { NetworkReplayHook.install(lpparam, config) }

        // WASM Plugin hooks — dynamic hooks registered by loaded plugins
        safeInstall("PluginHooks") { PluginHookBridge.installPluginHooks(lpparam) }

        // TLS JA3 fingerprint spoofing (Tiger-Panda-Parity Req 5).
        //
        // Mounted in the optional pipeline per design.md §2. Enablement is
        // decided inside TlsJa3Hook.install itself: it resolves
        // `perApp?.tlsJa3EnabledOverride ?: config.tlsJa3Enabled` and returns
        // early when disabled (Req 5 AC 5 + AC 10). We register unconditionally
        // so the per-app override path can be honoured even when the global
        // flag is off — TlsJa3Hook.install carries the full truth table.
        safeInstall("TlsJa3") { TlsJa3Hook.install(lpparam, config) }
    }

    // ========================================================================
    // Utility
    // ========================================================================

    /**
     * Safely install a hook module, catching and logging any exceptions.
     * A single hook failure should not prevent other hooks from installing.
     * Exceptions are reported to CrashReporter via CrashReportBridge (Requirement 12.3).
     */
    private inline fun safeInstall(moduleName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            logError("Failed to install $moduleName hook", e)
            // Report hook installation failure to Tiger CrashReporter
            CrashReportBridge.reportHookException(
                exception = e,
                hookClass = "com.tiger.xposed.hooks.$moduleName",
                targetMethod = "install()",
                targetPackage = "unknown"
            )
        }
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, throwable: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message")
        XposedBridge.log(throwable)
    }
}
