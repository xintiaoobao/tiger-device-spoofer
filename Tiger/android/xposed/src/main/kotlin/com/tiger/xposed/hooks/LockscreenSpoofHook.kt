package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Lockscreen State Spoofing Hook — LockPatternUtils full-suite (Req 2, Tiger-Panda-Parity spec).
 *
 * Replicates the full Panda lockscreen-state spoofing surface (`PANDA_HOOK_ANATOMY.md`
 * §3.7): the 14 `com.android.internal.widget.LockPatternUtils` query methods in the
 * Target_App process, the cross-Binder query paths inside `system_server`
 * (`LockSettingsService` / `TrustManagerService` / `PhoneWindowManager` /
 * `WindowManagerService`), and the SystemUI-side `KeyguardViewMediator` queries.
 *
 * This file is the **skeleton** produced by Task 4.1 of the `tiger-panda-parity` spec.
 * The cross-process hook wiring lands incrementally in later tasks:
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 4.1  | **This file** — mode constants, truth table, [install] router, process stubs |
 * | 4.2  | [installForTargetApp] — 14 `LockPatternUtils` methods in app processes |
 * | 4.3  | [installForSystemServer] — 4 system-service classes on `pkg == "android"` |
 * | 4.4  | [installForSystemUI] — `KeyguardViewMediator` on `com.android.systemui` |
 *
 * ## Acceptance Criteria addressed here (Req 2)
 *
 * This skeleton discharges the routing and early-exit obligations of Req 2:
 *
 * - **AC 4** — `PerAppConfig.lockscreenSpoofMode` is consumed as a `String`
 *   enum over `"off" | "secure" | "insecure"`, with `"off"` as the default.
 *   An unrecognised value is treated as `"off"` with a warning log.
 * - **AC 7** — `lockscreenSpoofMode == "off"` (the default) returns immediately
 *   from [install] without registering any hook. An additional Tiger-side
 *   switch `PerAppConfig.lockscreenEnabled` (design.md §3.2 "Configuration
 *   Fields") must also be `true`; this field is independent of Req 9's
 *   `SkipLockscreenHook` master switch per Req 9 AC 6 module-isolation.
 * - **AC 1** — the 14 `LockPatternUtils` query methods targeted by
 *   [installForTargetApp] are enumerated up-front in this file's KDoc.
 *
 * The truth-table values driving AC 5 / AC 6 are captured in [SpoofValues]
 * and looked up via [valuesFor] so Tasks 4.2/4.3/4.4 share one source of
 * truth rather than duplicating literals across three files.
 *
 * ## Process Routing
 *
 * Req 2 AC 2 / AC 3 require hooks in three distinct processes. LSPosed
 * invokes `handleLoadPackage` once per process, so we dispatch by
 * `lpparam.packageName`:
 *
 * | `lpparam.packageName`     | Handler                 |
 * |---------------------------|-------------------------|
 * | `"android"`               | [installForSystemServer] |
 * | `"com.android.systemui"`  | [installForSystemUI]     |
 * | anything else             | [installForTargetApp]    |
 *
 * Task 1.4 (`xposed_scope.list`) and Task 1.5 (`Main.handleLoadPackage`
 * dispatch refactor) are prerequisites that make the two privileged-process
 * branches actually reachable. Until those land, only the Target_App branch
 * fires in practice — but the router is already in place so later wiring is
 * a pure `Main.kt` change.
 *
 * ## Truth Table (Req 2 AC 5 / AC 6)
 *
 * Every hooked method falls into one of three return-value categories. The
 * spoofed values per mode are fixed at module load time:
 *
 * | Category                                   | `"secure"`                            | `"insecure"`                          |
 * |--------------------------------------------|---------------------------------------|---------------------------------------|
 * | Boolean queries (`isSecure` / `isDeviceSecure` / `isDeviceSecureInner` / `hasSecureLockScreen` / `isKeyguardSecure` / `isKeyguardSecureLocked` / `isLockPasswordEnabled`) | `true`                                | `false`                               |
 * | `getCredentialType` / `getCredentialTypeForUser` | `3` (`CREDENTIAL_TYPE_PASSWORD`) | `-1` (`CREDENTIAL_TYPE_NONE`)         |
 * | `getActivePasswordQuality*`                | `0x20000` (`PASSWORD_QUALITY_NUMERIC`) | `0` (`PASSWORD_QUALITY_UNSPECIFIED`)  |
 *
 * For `"off"` no hook is registered at all, so the table is undefined and
 * [valuesFor] returns `null`. Methods that this module fails to register
 * (Req 2 AC 8 / AC 9 — class or overload missing at runtime) fall through
 * to the platform's native return value, as specified in AC 5 / AC 6
 * ("未被成功拦截的调用 SHALL 保持原生返回值").
 *
 * ## Thread Safety
 *
 * [SpoofValues] is an immutable data class and the two compile-time constants
 * [SECURE_VALUES] / [INSECURE_VALUES] are shared read-only across all hook
 * callbacks. No per-invocation mutable state is introduced by the skeleton.
 *
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.lockscreenEnabled
 *   per-app master switch independent of Req 9
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.lockscreenSpoofMode
 *   per-app mode selector over `"off" | "secure" | "insecure"`
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object LockscreenSpoofHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.LockscreenSpoof"

    // ========================================================================
    // Mode constants (Req 2 AC 4)
    // ========================================================================

    /**
     * No spoofing — the module installs no hooks and every query returns the
     * platform's native value. This is the default value for
     * `PerAppConfig.lockscreenSpoofMode` per Req 2 AC 4 / AC 7.
     */
    const val MODE_OFF: String = "off"

    /**
     * Secure mode — the device appears locked behind a numeric credential.
     * Boolean queries report `true`, credential type reports
     * `CREDENTIAL_TYPE_PASSWORD`, active quality reports
     * `PASSWORD_QUALITY_NUMERIC`. See [SECURE_VALUES].
     */
    const val MODE_SECURE: String = "secure"

    /**
     * Insecure mode — the device appears unlocked with no credential set.
     * Boolean queries report `false`, credential type reports
     * `CREDENTIAL_TYPE_NONE`, active quality reports
     * `PASSWORD_QUALITY_UNSPECIFIED`. See [INSECURE_VALUES].
     */
    const val MODE_INSECURE: String = "insecure"

    // ========================================================================
    // Truth table (Req 2 AC 5 / AC 6)
    // ========================================================================

    /**
     * The three spoofed return values every hook point in this module needs.
     *
     * @property booleanResult value returned for `isSecure` / `isDeviceSecure`
     *   / `isDeviceSecureInner` / `hasSecureLockScreen` / `isKeyguardSecure`
     *   / `isKeyguardSecureLocked` / `isLockPasswordEnabled` and all their
     *   `(int userId)` overloads.
     * @property credentialType value returned for `getCredentialType()` and
     *   `getCredentialTypeForUser(int)`. Maps to `LockPatternUtils`
     *   `CREDENTIAL_TYPE_PASSWORD` (`3`) in secure mode, `CREDENTIAL_TYPE_NONE`
     *   (`-1`) in insecure mode.
     * @property passwordQuality value returned for `getActivePasswordQuality()`
     *   and `getActivePasswordQuality(int)`. Maps to
     *   `DevicePolicyManager.PASSWORD_QUALITY_NUMERIC` (`0x20000` == `131072`)
     *   in secure mode, `PASSWORD_QUALITY_UNSPECIFIED` (`0`) in insecure mode.
     */
    internal data class SpoofValues(
        val booleanResult: Boolean,
        val credentialType: Int,
        val passwordQuality: Int,
    )

    /** Mirror of `LockPatternUtils.CREDENTIAL_TYPE_PASSWORD`. Req 2 AC 5. */
    private const val CREDENTIAL_TYPE_PASSWORD: Int = 3

    /** Mirror of `LockPatternUtils.CREDENTIAL_TYPE_NONE`. Req 2 AC 6. */
    private const val CREDENTIAL_TYPE_NONE: Int = -1

    /**
     * Mirror of `DevicePolicyManager.PASSWORD_QUALITY_NUMERIC` (`0x20000` ==
     * `131072`). Req 2 AC 5.
     */
    private const val PASSWORD_QUALITY_NUMERIC: Int = 0x20000

    /** Mirror of `DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED`. Req 2 AC 6. */
    private const val PASSWORD_QUALITY_UNSPECIFIED: Int = 0

    /** Pre-computed spoof values for [MODE_SECURE]. Req 2 AC 5. */
    internal val SECURE_VALUES: SpoofValues = SpoofValues(
        booleanResult = true,
        credentialType = CREDENTIAL_TYPE_PASSWORD,
        passwordQuality = PASSWORD_QUALITY_NUMERIC,
    )

    /** Pre-computed spoof values for [MODE_INSECURE]. Req 2 AC 6. */
    internal val INSECURE_VALUES: SpoofValues = SpoofValues(
        booleanResult = false,
        credentialType = CREDENTIAL_TYPE_NONE,
        passwordQuality = PASSWORD_QUALITY_UNSPECIFIED,
    )

    /**
     * Resolve the truth-table entry for a configured mode string.
     *
     * @return [SECURE_VALUES] when [mode] is [MODE_SECURE], [INSECURE_VALUES]
     *   when [mode] is [MODE_INSECURE], `null` when [mode] is [MODE_OFF] or
     *   any unrecognised string (callers treat `null` as "no spoofing —
     *   register no hooks").
     */
    internal fun valuesFor(mode: String): SpoofValues? = when (mode) {
        MODE_SECURE -> SECURE_VALUES
        MODE_INSECURE -> INSECURE_VALUES
        else -> null
    }

    // ========================================================================
    // Entry point — per-process router
    // ========================================================================

    /**
     * Install the appropriate set of lockscreen-state spoofing hooks for the
     * loaded package.
     *
     * Short-circuits (per Req 2 AC 7 and the module-isolation constraint in
     * Req 9 AC 6) when either:
     *
     * - The per-app master switch [ConfigBridge.PerAppConfig.lockscreenEnabled]
     *   is `false`.
     * - The per-app [ConfigBridge.PerAppConfig.lockscreenSpoofMode] resolves to
     *   [MODE_OFF] (either explicitly configured or defaulted when the
     *   per-app rule is absent).
     * - The mode string is non-empty but unrecognised — `XposedBridge.log`
     *   records a warning, no hook is registered, and the call returns.
     *
     * When the mode is [MODE_SECURE] or [MODE_INSECURE], dispatches to the
     * per-process installer determined by `lpparam.packageName`:
     *
     * - `"android"` → [installForSystemServer] (Req 2 AC 2)
     * - `"com.android.systemui"` → [installForSystemUI] (Req 2 AC 3)
     * - any other package → [installForTargetApp] (Req 2 AC 1)
     *
     * The private installers are empty stubs in this skeleton and are filled
     * in by Tasks 4.2 / 4.3 / 4.4 respectively.
     *
     * @param lpparam LSPosed loaded-package handle for the current process.
     * @param config  active profile payload; per-app overrides are resolved via
     *   [ConfigBridge.ConfigPayload.getPerAppRule].
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val perApp = config.getPerAppRule(lpparam.packageName)

        // Req 2 AC 7 (and design.md §3.2 "Configuration Fields"): the per-app
        // master switch is independent of Req 9's SkipLockscreenHook so either
        // module can be disabled without affecting the other.
        if (perApp?.lockscreenEnabled == false) {
            return
        }

        // Req 2 AC 4 / AC 7: default mode is "off"; absent per-app rule ⇒ off.
        val mode = perApp?.lockscreenSpoofMode ?: MODE_OFF
        if (mode == MODE_OFF) {
            return
        }

        val values = valuesFor(mode) ?: run {
            // AC 7 implicit contract: unrecognised mode values are treated as
            // "off" with a diagnostic, rather than defaulting to one polarity
            // and silently spoofing.
            XposedBridge.log(
                "[$TAG] unrecognised lockscreenSpoofMode='$mode' for ${lpparam.packageName}; treating as off"
            )
            return
        }

        when (lpparam.packageName) {
            "android" -> installForSystemServer(lpparam, values)
            "com.android.systemui" -> installForSystemUI(lpparam, values)
            else -> installForTargetApp(lpparam, values)
        }
    }

    // ========================================================================
    // Per-process stubs — filled in by Tasks 4.2 / 4.3 / 4.4
    // ========================================================================

    /**
     * Install the 14 `com.android.internal.widget.LockPatternUtils` hooks in a
     * regular Target_App process (Req 2 AC 1). Target methods:
     *
     * - `getCredentialType()` / `getCredentialTypeForUser(int)`
     * - `isSecure()` / `isSecure(int)`
     * - `isDeviceSecure()` / `isDeviceSecure(int)`
     * - `isDeviceSecureInner()`
     * - `hasSecureLockScreen()`
     * - `isKeyguardSecure()`
     * - `isKeyguardSecureLocked()`
     * - `isLockPasswordEnabled()` / `isLockPasswordEnabled(int)`
     * - `getActivePasswordQuality()` / `getActivePasswordQuality(int)`
     *
     * Each method is intercepted in `beforeHookedMethod` by writing the truth-
     * table value from [values] directly into `param.result`. The original
     * `LockPatternUtils` implementation is never invoked — this avoids the
     * Binder round-trip to `system_server` and the `SecurityException` some
     * OEMs throw when the caller lacks `ACCESS_KEYGUARD_SECURE_STORAGE`.
     *
     * Per-method failure classification (Req 2 AC 8 / AC 9):
     *
     * - `LockPatternUtils` class itself missing in the target classloader
     *   (theoretically impossible on stock AOSP but observed on heavily
     *   stripped MIUI/HarmonyOS forks) → single `XposedBridge.log` line,
     *   **entire class skipped**, no `CrashReportBridge` report (AC 8).
     * - Individual method signature missing (e.g. `hasSecureLockScreen` on
     *   API < 29, `isKeyguardSecureLocked` on AOSP builds, `isDeviceSecureInner`
     *   on pre-Pie) → `CrashReportBridge.reportHookException`, other methods
     *   continue to register (AC 9).
     * - `param.returnEarly` is intentionally **not** set (design.md §3.2):
     *   leaving it `false` preserves LSPosed's ability to invoke hooks that
     *   other modules may register against the same method later in the
     *   loading sequence.
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are read.
     * @param values  truth-table entry for the currently active mode;
     *   [SpoofValues.booleanResult] / [SpoofValues.credentialType] /
     *   [SpoofValues.passwordQuality] are written verbatim into `param.result`.
     */
    private fun installForTargetApp(
        lpparam: XC_LoadPackage.LoadPackageParam,
        values: SpoofValues,
    ) {
        // Class-level probe (Req 2 AC 8): a missing LockPatternUtils class
        // aborts this entire installer silently. Nothing further can be hooked
        // in this process — a single diagnostic line is all the observability
        // required by the acceptance criteria.
        val lpuClass: Class<*> = try {
            XposedHelpers.findClass(
                "com.android.internal.widget.LockPatternUtils",
                lpparam.classLoader,
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            XposedBridge.log(
                "[$TAG] LockPatternUtils class not present in classloader for " +
                    "pkg=${lpparam.packageName}; skip installForTargetApp"
            )
            return
        }

        val bool = values.booleanResult
        val credType = values.credentialType
        val pwQuality = values.passwordQuality
        val intPrim: Class<*> = Int::class.javaPrimitiveType!!

        // Boolean queries — signatures () and (int userId).
        // Each entry maps `methodName` → (overload-parameter-types).
        hookReturn(lpuClass, lpparam.packageName, "isSecure", bool)
        hookReturn(lpuClass, lpparam.packageName, "isSecure", bool, intPrim)
        hookReturn(lpuClass, lpparam.packageName, "isDeviceSecure", bool)
        hookReturn(lpuClass, lpparam.packageName, "isDeviceSecure", bool, intPrim)
        hookReturn(lpuClass, lpparam.packageName, "isDeviceSecureInner", bool)
        hookReturn(lpuClass, lpparam.packageName, "hasSecureLockScreen", bool)
        hookReturn(lpuClass, lpparam.packageName, "isKeyguardSecure", bool)
        hookReturn(lpuClass, lpparam.packageName, "isKeyguardSecureLocked", bool)
        hookReturn(lpuClass, lpparam.packageName, "isLockPasswordEnabled", bool)
        hookReturn(lpuClass, lpparam.packageName, "isLockPasswordEnabled", bool, intPrim)

        // Credential type — () returns LockPatternUtils.CREDENTIAL_TYPE_*, and
        // the (int userId) overload has the same semantics just scoped per user.
        hookReturn(lpuClass, lpparam.packageName, "getCredentialType", credType)
        hookReturn(lpuClass, lpparam.packageName, "getCredentialTypeForUser", credType, intPrim)

        // Active password quality — DevicePolicyManager.PASSWORD_QUALITY_* bitmask.
        hookReturn(lpuClass, lpparam.packageName, "getActivePasswordQuality", pwQuality)
        hookReturn(lpuClass, lpparam.packageName, "getActivePasswordQuality", pwQuality, intPrim)

        XposedBridge.log(
            "[$TAG] installForTargetApp: LockPatternUtils hooks registered for " +
                "pkg=${lpparam.packageName} " +
                "(bool=$bool, credType=$credType, pwQuality=$pwQuality)"
        )
    }

    /**
     * Register a single `LockPatternUtils` method hook whose only job is to
     * write [result] into `param.result` before the original implementation
     * runs.
     *
     * This helper centralises three concerns that would otherwise be duplicated
     * 14 times inside [installForTargetApp]:
     *
     * 1. Wrapping the `HookHandler` in a fresh [HotSwappableHook] so plugin-
     *    driven hot-swap remains available (Req 2 AC 10 / cross-cutting
     *    constraint 4). Each hook point gets its **own** `HotSwappableHook`
     *    instance because `XposedHelpers.findAndHookMethod` stores the hook in
     *    the method's unhook registry and two different method registrations
     *    must not share one handler reference.
     * 2. Per-point exception routing (Req 2 AC 9, design.md §6.1):
     *    `NoSuchMethodError` from LSPosed's signature match — forwarded to
     *    [CrashReportBridge.reportHookException] but registration continues
     *    for the remaining 13 targets. `NoSuchMethodException` is caught for
     *    defence-in-depth; the Xposed runtime canonically throws
     *    `NoSuchMethodError` but wrapped JVM reflective exceptions have been
     *    observed on some LSPosed versions.
     * 3. Observability: every unclassified `Throwable` is logged through
     *    `XposedBridge.log` rather than escaping into the caller. Losing a
     *    single hook point must not abort [installForTargetApp].
     *
     * Omits setting `param.returnEarly = true` by design (see
     * [installForTargetApp] docs and design.md §3.2 "关键伪代码" rationale).
     *
     * @param cls         resolved `LockPatternUtils` class (already probed in
     *   [installForTargetApp]); guaranteed non-null.
     * @param targetPkg   loaded package name; forwarded verbatim to
     *   [CrashReportBridge.reportHookException] so the report surfaces the
     *   Target_App the hook was meant to cover.
     * @param methodName  simple method name on `LockPatternUtils`; paired with
     *   [paramTypes] to pick the specific overload.
     * @param result      truth-table value captured from [SpoofValues]; written
     *   verbatim to `param.result`. Must box correctly for primitive return
     *   types — `Boolean` / `Int` values already auto-box in Kotlin.
     * @param paramTypes  vararg overload selector; pass no arguments to hook
     *   the no-arg overload, pass `Int::class.javaPrimitiveType` to hook the
     *   `(int userId)` overload, etc.
     */
    private fun hookReturn(
        cls: Class<*>,
        targetPkg: String,
        methodName: String,
        result: Any,
        vararg paramTypes: Class<*>,
    ) {
        val handler = HotSwappableHook(object : HookHandler() {
            override val handlerName: String = "LockPatternUtils.$methodName"

            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                // Direct assignment of the truth-table value. `param.returnEarly`
                // is intentionally left at its default `false` so LSPosed can
                // still dispatch hooks registered by other modules against the
                // same method (design.md §3.2 "不设置 param.returnEarly").
                param.result = result
            }
        })

        // Build the trailing argument list for XposedHelpers.findAndHookMethod,
        // which takes (className/class, classLoader, methodName, paramTypes...,
        // callback). When called with a resolved Class<*> the classLoader
        // argument is omitted.
        val findAndHookArgs: Array<Any> = Array(paramTypes.size + 1) { idx ->
            if (idx < paramTypes.size) paramTypes[idx] else handler
        }

        try {
            XposedHelpers.findAndHookMethod(cls, methodName, *findAndHookArgs)
        } catch (e: NoSuchMethodError) {
            // Req 2 AC 9: signature mismatch (e.g. the overload doesn't exist
            // on this Android version / OEM fork) is treated as an install-
            // time anomaly worth reporting but never fatal — continue wiring
            // the remaining targets.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LockscreenSpoofHook",
                targetMethod = "${cls.name}.$methodName",
                targetPackage = targetPkg,
            )
        } catch (e: NoSuchMethodException) {
            // Defence-in-depth: some LSPosed builds surface a reflective
            // NoSuchMethodException instead of the Xposed-native Error.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LockscreenSpoofHook",
                targetMethod = "${cls.name}.$methodName",
                targetPackage = targetPkg,
            )
        } catch (e: Throwable) {
            // Catch-all for genuinely unexpected failures inside
            // findAndHookMethod (e.g. LSPosed proxy verification failures).
            // Keep the single failed point isolated — other targets must
            // still register (design.md §6.3 module-level isolation).
            XposedBridge.log(
                "[$TAG] hookReturn failed for ${cls.name}.$methodName: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    /**
     * Install cross-Binder lockscreen-state hooks inside the `system_server`
     * process (Req 2 AC 2, design.md §3.2 Hook Target List Group B).
     *
     * Target classes and methods:
     *
     * | Class                                                        | Method                                 | Return value           |
     * |--------------------------------------------------------------|----------------------------------------|------------------------|
     * | `com.android.server.locksettings.LockSettingsService`        | `getCredentialType(int)`               | [SpoofValues.credentialType] |
     * | `com.android.server.locksettings.LockSettingsService`        | `hasSecureLockScreen()`                | [SpoofValues.booleanResult]  |
     * | `com.android.server.trust.TrustManagerService`               | `isDeviceSecure(int)`                  | [SpoofValues.booleanResult]  |
     * | `com.android.server.trust.TrustManagerService`               | `isTrustUsuallyManaged(int)`           | [SpoofValues.booleanResult]  |
     * | `com.android.server.policy.PhoneWindowManager`               | `isKeyguardSecure(int)`                | [SpoofValues.booleanResult]  |
     * | `com.android.server.wm.WindowManagerService`                 | `isKeyguardSecure(int)`                | [SpoofValues.booleanResult]  |
     *
     * Requires Task 1.4 (`xposed_scope.list` includes `android`) and Task 1.5
     * (`Main.handleLoadPackage` dispatches the `"android"` package to this
     * module rather than early-returning) to actually fire at runtime.
     *
     * ## Error-handling contract (Req 2 AC 8 / AC 9)
     *
     * Each target class is resolved independently via
     * [XposedHelpers.findClass]; a [XposedHelpers.ClassNotFoundError] is
     * treated as "this Android version / OEM fork does not expose this
     * service class" and results in a single `XposedBridge.log` line plus
     * skipping the entire class (AC 8). Method-level failures inside
     * [hookReturnSystemSafe] route to
     * [CrashReportBridge.reportHookException] (AC 9) without aborting the
     * remaining targets.
     *
     * ## Double-layer exception protection (design.md §10.7)
     *
     * Unlike [installForTargetApp], the system_server hook callbacks run
     * inside Android's most privileged process. An unhandled `Throwable`
     * escaping `beforeHookedMethod` on the system_server side can propagate
     * into the Binder dispatcher and in worst cases trigger a
     * `system_server` crash (which reboots the device). [hookReturnSystemSafe]
     * therefore wraps the `param.result` assignment in a second, inner
     * try/catch that swallows every `Throwable` — on failure the hook falls
     * through to the native implementation with only a log line left behind
     * (it intentionally does not touch `param.result`).
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are consumed.
     * @param values  truth-table entry for the currently active mode.
     */
    private fun installForSystemServer(
        lpparam: XC_LoadPackage.LoadPackageParam,
        values: SpoofValues,
    ) {
        val classLoader = lpparam.classLoader
        val targetPkg = lpparam.packageName
        val intPrim: Class<*> = Int::class.javaPrimitiveType!!
        val bool = values.booleanResult
        val credType = values.credentialType

        // --- com.android.server.locksettings.LockSettingsService ---------
        probeSystemClass(
            classLoader,
            "com.android.server.locksettings.LockSettingsService",
        )?.let { cls ->
            hookReturnSystemSafe(cls, targetPkg, "getCredentialType", credType, intPrim)
            hookReturnSystemSafe(cls, targetPkg, "hasSecureLockScreen", bool)
        }

        // --- com.android.server.trust.TrustManagerService ----------------
        probeSystemClass(
            classLoader,
            "com.android.server.trust.TrustManagerService",
        )?.let { cls ->
            hookReturnSystemSafe(cls, targetPkg, "isDeviceSecure", bool, intPrim)
            hookReturnSystemSafe(cls, targetPkg, "isTrustUsuallyManaged", bool, intPrim)
        }

        // --- com.android.server.policy.PhoneWindowManager ----------------
        probeSystemClass(
            classLoader,
            "com.android.server.policy.PhoneWindowManager",
        )?.let { cls ->
            hookReturnSystemSafe(cls, targetPkg, "isKeyguardSecure", bool, intPrim)
        }

        // --- com.android.server.wm.WindowManagerService ------------------
        probeSystemClass(
            classLoader,
            "com.android.server.wm.WindowManagerService",
        )?.let { cls ->
            hookReturnSystemSafe(cls, targetPkg, "isKeyguardSecure", bool, intPrim)
        }

        XposedBridge.log(
            "[$TAG] installForSystemServer: cross-binder hooks registered " +
                "(bool=$bool, credType=$credType)"
        )
    }

    /**
     * Runtime-probe a system_server class by fully-qualified name.
     *
     * Req 2 AC 8 classifies "target class absent on this build" as a silent
     * skip with a single diagnostic line — never a [CrashReportBridge]
     * report. This helper centralises that policy for all four
     * system_server target classes used by [installForSystemServer].
     *
     * @return the resolved [Class] on success, `null` when the class is
     *   absent from the system_server classloader.
     */
    private fun probeSystemClass(
        classLoader: ClassLoader?,
        fqcn: String,
    ): Class<*>? = try {
        XposedHelpers.findClass(fqcn, classLoader)
    } catch (_: XposedHelpers.ClassNotFoundError) {
        XposedBridge.log(
            "[$TAG] system_server class absent, skipping: $fqcn"
        )
        null
    }

    /**
     * Variant of [hookReturn] that hardens the `beforeHookedMethod` callback
     * for execution inside the `system_server` (and SystemUI) process.
     *
     * Compared with [hookReturn] the only behavioural difference is an
     * **inner try/catch** inside the hook callback. Per design.md §10.7
     * Revision Proposal, any `Throwable` that escapes `beforeHookedMethod`
     * inside `system_server` has a disproportionate blast radius (worst-case
     * device reboot via `system_server` crash). Swallowing every `Throwable`
     * at the callback boundary and leaving `param.result` untouched yields a
     * benign fallback: the original implementation runs and returns its
     * native value, which is strictly safer than propagating the exception.
     *
     * Apart from the callback hardening, install-time exception routing
     * matches [hookReturn] verbatim so the two code paths stay in lockstep:
     *
     * - [NoSuchMethodError] / [NoSuchMethodException] →
     *   [CrashReportBridge.reportHookException] (Req 2 AC 9).
     * - [XposedHelpers.ClassNotFoundError] caught as a safety net even
     *   though callers probe the class up front — a classloader-race
     *   between probe and registration would otherwise escape here.
     * - Any other `Throwable` at install time → single
     *   `XposedBridge.log` line; registration continues for sibling targets
     *   (design.md §6.3 module-level isolation).
     *
     * The [HotSwappableHook] wrap is preserved so hot-swap semantics and
     * `HookTracer` integration remain available on system_server hooks just
     * like the Target_App ones (cross-cutting constraint 4).
     *
     * @param cls         resolved system_server class (already probed by
     *   [probeSystemClass]); guaranteed non-null.
     * @param targetPkg   loaded-package name; forwarded to
     *   [CrashReportBridge.reportHookException].
     * @param methodName  simple method name on [cls]; paired with
     *   [paramTypes] to pick the specific overload.
     * @param result      truth-table value to write into `param.result`
     *   verbatim on callback invocation.
     * @param paramTypes  vararg overload selector.
     */
    private fun hookReturnSystemSafe(
        cls: Class<*>,
        targetPkg: String,
        methodName: String,
        result: Any,
        vararg paramTypes: Class<*>,
    ) {
        val handlerName = "${cls.simpleName}.$methodName"
        val handler = HotSwappableHook(object : HookHandler() {
            override val handlerName: String = handlerName

            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                // Inner try/catch — design.md §10.7 Revision Proposal: any
                // Throwable escaping a system_server hook callback can take
                // the device down. Swallow everything, log once, and leave
                // `param.result` untouched so the original implementation
                // runs unmodified (safer than a partially-spoofed reply).
                try {
                    param.result = result
                } catch (e: Throwable) {
                    XposedBridge.log(
                        "[$TAG] system-safe callback for $handlerName threw " +
                            "${e.javaClass.simpleName}: ${e.message}; " +
                            "falling through to native implementation"
                    )
                }
            }
        })

        val findAndHookArgs: Array<Any> = Array(paramTypes.size + 1) { idx ->
            if (idx < paramTypes.size) paramTypes[idx] else handler
        }

        try {
            XposedHelpers.findAndHookMethod(cls, methodName, *findAndHookArgs)
        } catch (e: NoSuchMethodError) {
            // Req 2 AC 9: overload missing on this Android version / OEM
            // build — report but continue the remaining targets.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LockscreenSpoofHook",
                targetMethod = "${cls.name}.$methodName",
                targetPackage = targetPkg,
            )
        } catch (e: NoSuchMethodException) {
            // Defence-in-depth: some LSPosed builds surface the reflective
            // checked exception rather than the Xposed-native Error.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LockscreenSpoofHook",
                targetMethod = "${cls.name}.$methodName",
                targetPackage = targetPkg,
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Classloader race between probe and registration. Treat as
            // "class absent" (Req 2 AC 8) — silent skip, no crash report.
            XposedBridge.log(
                "[$TAG] system_server class became unresolvable mid-install " +
                    "for ${cls.name}.$methodName"
            )
        } catch (e: Throwable) {
            // Catch-all: isolate the single failed target, keep siblings.
            XposedBridge.log(
                "[$TAG] hookReturnSystemSafe failed for ${cls.name}.$methodName: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
    }

    /**
     * Install `com.android.systemui.keyguard.KeyguardViewMediator` lockscreen
     * query hooks inside the SystemUI process (Req 2 AC 3, design.md §3.2
     * Hook Target List Group C).
     *
     * Target methods — every entry is a **read-only state query** the
     * SystemUI keyguard uses to decide whether the lockscreen is currently
     * presented and/or secured:
     *
     * | Method                      | Signature        | Return value              |
     * |-----------------------------|------------------|---------------------------|
     * | `isSecure()`                | `() → boolean`   | [SpoofValues.booleanResult] |
     * | `isSecure(int userId)`      | `(int) → boolean`| [SpoofValues.booleanResult] |
     * | `isShowingAndNotOccluded()` | `() → boolean`   | [SpoofValues.booleanResult] |
     *
     * `isShowingAndNotOccluded` returns whether the keyguard is currently
     * rendered on top of the stack — its value aligns with
     * [SpoofValues.booleanResult] by construction: in secure mode we report
     * "keyguard showing" (`true`); in insecure mode we report "keyguard not
     * showing" (`false`). No separate truth-table entry is required.
     *
     * ## Version-tolerance policy (tasks.md §4.4)
     *
     * design.md §3.2 Group C explicitly allows every Hook point to
     * **independently probe for existence**; the SystemUI method list
     * varies across AOSP revisions and OEM forks and Req 2 AC 3 does not
     * require every method to be hit. Concretely:
     *
     * - `isSecure()` — historical AOSP signature, still present on
     *   Android 10+ stock builds.
     * - `isSecure(int userId)` — added alongside multi-user keyguard;
     *   coexists with the no-arg form on most modern builds.
     * - `isShowingAndNotOccluded()` — canonical public-signalling helper
     *   that aggregates `mShowing && !mOccluded`.
     *
     * Each hook registration goes through [hookReturnSystemSafe], which
     * catches `NoSuchMethodError` / `NoSuchMethodException` per-method and
     * routes them to [CrashReportBridge.reportHookException] (Req 2 AC 9)
     * without preventing the other two registrations from completing.
     *
     * ## Error-handling contract (Req 2 AC 8 / AC 9)
     *
     * - `KeyguardViewMediator` class missing from the SystemUI classloader
     *   (rare — it has existed since API 17) → single `XposedBridge.log`
     *   line from [probeSystemClass], installer returns without touching
     *   `CrashReportBridge` (AC 8).
     * - Individual method signature missing (e.g. `isSecure(int)` on
     *   pre-multi-user builds) → [CrashReportBridge.reportHookException]
     *   from inside [hookReturnSystemSafe]; other methods continue
     *   registering (AC 9).
     *
     * ## Double-layer exception protection (design.md §10.7)
     *
     * SystemUI is the user-facing shell; an unhandled `Throwable` escaping
     * a `beforeHookedMethod` callback on the SystemUI side can take down
     * the status bar / keyguard and force a SystemUI restart. The inner
     * try/catch inside [hookReturnSystemSafe]'s callback swallows every
     * `Throwable` and leaves `param.result` untouched on failure, so the
     * worst case degrades to "native implementation runs" rather than
     * "SystemUI crash-loops". This matches the policy [installForSystemServer]
     * applies to `system_server`, since both processes share the same
     * blast-radius concern (tasks.md 4.4: "同 Task 4.3 的双层 try/catch
     * 保护").
     *
     * Requires Task 1.4 (`xposed_scope.list` includes `com.android.systemui`)
     * and Task 1.5 (`Main.handleLoadPackage` dispatches the
     * `"com.android.systemui"` package to this module rather than early-
     * returning) to actually fire at runtime.
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are consumed.
     * @param values  truth-table entry for the currently active mode; only
     *   [SpoofValues.booleanResult] is read by this installer.
     */
    private fun installForSystemUI(
        lpparam: XC_LoadPackage.LoadPackageParam,
        values: SpoofValues,
    ) {
        val classLoader = lpparam.classLoader
        val targetPkg = lpparam.packageName
        val intPrim: Class<*> = Int::class.javaPrimitiveType!!
        val bool = values.booleanResult

        // --- com.android.systemui.keyguard.KeyguardViewMediator ----------
        val cls = probeSystemClass(
            classLoader,
            "com.android.systemui.keyguard.KeyguardViewMediator",
        ) ?: return

        // isSecure() — historical no-arg overload.
        hookReturnSystemSafe(cls, targetPkg, "isSecure", bool)

        // isSecure(int userId) — multi-user overload; coexists with the
        // no-arg form on modern builds, independently probed per AC 9.
        hookReturnSystemSafe(cls, targetPkg, "isSecure", bool, intPrim)

        // isShowingAndNotOccluded() — aggregates mShowing && !mOccluded;
        // polarity matches booleanResult (secure ⇒ showing ⇒ true).
        hookReturnSystemSafe(cls, targetPkg, "isShowingAndNotOccluded", bool)

        XposedBridge.log(
            "[$TAG] installForSystemUI: KeyguardViewMediator hooks registered " +
                "(bool=$bool)"
        )
    }
}
