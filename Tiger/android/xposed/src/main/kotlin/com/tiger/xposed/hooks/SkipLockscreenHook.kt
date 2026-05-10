package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import com.tiger.xposed.Main
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.bridge.HookTracerBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

/**
 * Skip Lockscreen Hook — `KeyguardManager` client-side override (Req 9,
 * Tiger-Panda-Parity spec).
 *
 * Makes a Target_App see a "device that is currently unlocked but still has a
 * credential configured" by intercepting six public `android.app.KeyguardManager`
 * APIs. The module is intentionally **narrower** than [LockscreenSpoofHook]
 * (Req 2): this hook touches the *client-side* `KeyguardManager` class only,
 * whereas [LockscreenSpoofHook] Hooks `LockPatternUtils` and the
 * `system_server` / SystemUI privileged classes. The two modules operate on
 * disjoint class sets and are specified to be mutually independent (Req 9 AC 6).
 *
 * This file is the **skeleton** produced by Task 15.1 of the
 * `tiger-panda-parity` spec. Per-method hook wiring lands incrementally:
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 15.1 | **This file** — enable-resolution, [install] entry, private stubs |
 * | 15.2 | [installUnconditionalFalseReturns] — `isKeyguardLocked` / `isDeviceLocked` / `inKeyguardRestrictedInputMode` → `false` |
 * | 15.3 | [installConditionalSecureYielding] — `isKeyguardSecure` / `isDeviceSecure` with AC 5 priority yield |
 * | 15.4 | [installRequestDismissKeyguard] — `requestDismissKeyguard` callback short-circuit + tracer-independent logging |
 *
 * ## Acceptance Criteria addressed here (Req 9)
 *
 * This skeleton discharges the routing, enable-resolution and module-
 * isolation obligations of Req 9. The three private installers consume the
 * resolved `skipEnabled` boolean and the live `perApp` reference — there is
 * no other shared truth table.
 *
 * - **AC 1** — the six `android.app.KeyguardManager` targets are divided
 *   across three private installers:
 *
 *   | Method | Installer | Semantics |
 *   |--------|-----------|-----------|
 *   | `isKeyguardLocked()` | [installUnconditionalFalseReturns] | always `false` when `skipEnabled` |
 *   | `isDeviceLocked()` | [installUnconditionalFalseReturns] | always `false` when `skipEnabled` |
 *   | `inKeyguardRestrictedInputMode()` | [installUnconditionalFalseReturns] | always `false` when `skipEnabled` |
 *   | `isKeyguardSecure()` | [installConditionalSecureYielding] | [ConfigBridge.PerAppConfig.isKeyguardSecureValue] when `spoofMode == "off"`, **unhooked** otherwise (AC 5 yield) |
 *   | `isDeviceSecure()` | [installConditionalSecureYielding] | [ConfigBridge.PerAppConfig.isDeviceSecureValue] when `spoofMode == "off"`, **unhooked** otherwise (AC 5 yield) |
 *   | `requestDismissKeyguard(Activity, KeyguardDismissCallback)` | [installRequestDismissKeyguard] | invokes `onDismissSucceeded` + short-circuits void return |
 *
 * - **AC 2** — the Profile-global switch
 *   [ConfigBridge.ConfigPayload.skipLockscreenEnabled] (default `false`)
 *   controls whether the module participates at all; it is consumed by
 *   [install] as the global fallback for the per-app override.
 * - **AC 3** — the per-app override
 *   [ConfigBridge.PerAppConfig.skipLockscreenEnabledOverride]
 *   (`Boolean?`, default `null`) takes precedence over the global switch
 *   when non-null; `null` inherits the global value. The composition rule
 *   is the `override ?: global` pattern prescribed by cross-cutting
 *   constraint 3 and is realised in [install] as
 *   `perApp?.skipLockscreenEnabledOverride ?: config.skipLockscreenEnabled`.
 * - **AC 4** — when the resolved `skipEnabled` is `false`, the three
 *   "behavioural" installers short-circuit and register nothing. The
 *   trace-only wiring of [installRequestDismissKeyguard] still runs —
 *   see AC 9 below — but its trace body is separately gated on
 *   [com.tiger.xposed.Main.hookTracerEnabled], so a disabled Target_App
 *   with a disabled tracer observes no behavioural change.
 * - **AC 5** — when `skipEnabled` is `true` but the per-app
 *   [ConfigBridge.PerAppConfig.lockscreenSpoofMode] is not `"off"`,
 *   [installConditionalSecureYielding] **does not register** the
 *   `isKeyguardSecure` / `isDeviceSecure` hooks and yields those two
 *   methods entirely to Req 2. This is a compile-time yield rather than a
 *   runtime `param.result` check because (a) the two modules Hook disjoint
 *   classes (`KeyguardManager` vs `LockPatternUtils`) so neither can
 *   overwrite the other's `param.result`, and (b) when
 *   `KeyguardManager.isKeyguardSecure` is left unhooked it delegates
 *   naturally to `LockPatternUtils.isSecure` via the system server, which
 *   [LockscreenSpoofHook] spoofs directly. See design.md §3.9
 *   "Req 9 AC 5 的优先级实现".
 * - **AC 6** — module isolation from [LockscreenSpoofHook]:
 *     - this module Hooks `android.app.KeyguardManager`, which is
 *       unconditionally present in every app classloader — unlike
 *       `LockPatternUtils` which can be stripped on some OEM forks. So
 *       [install] will succeed for this module even when
 *       [LockscreenSpoofHook.install] fails;
 *     - no mutable global state is shared between the two modules —
 *       `spoofMode` is read directly from the immutable
 *       [ConfigBridge.ConfigPayload] snapshot rather than from
 *       [LockscreenSpoofHook]'s runtime state;
 *     - registration ordering is enforced by `Main.installCategoryHooks`
 *       (Req 9 AC 6 / design.md §1.2.2) — [LockscreenSpoofHook] registers
 *       first, this module second.
 * - **AC 7** — all hook points registered by Tasks 15.2 / 15.3 / 15.4
 *   must be wrapped with [com.tiger.xposed.util.HotSwappableHook] so the
 *   active handler can be atomically swapped when the profile changes
 *   without re-loading the module.
 * - **AC 8** — each `XposedHelpers.findAndHookMethod` call in the
 *   installers must sit in its own `try`/`catch`: class-level
 *   `ClassNotFoundError` on `KeyguardManager` (theoretically impossible
 *   on stock AOSP) emits a diagnostic via [XposedBridge.log] and returns
 *   early; per-method `NoSuchMethodError` / `NoSuchMethodException` is
 *   reported via [com.tiger.xposed.bridge.CrashReportBridge.reportHookException]
 *   while every other method continues to register.
 * - **AC 9** — the `requestDismissKeyguard` trace record is
 *   **tracer-scoped, not skip-scoped**: [installRequestDismissKeyguard]
 *   MUST be called regardless of the value of `skipEnabled`, and the
 *   body MUST guard the `HookTracerBridge.tracePoint` call on
 *   [com.tiger.xposed.Main.hookTracerEnabled] **before** the
 *   `if (!skipEnabled) return` fast-path. This keeps trace behaviour
 *   independent of whether the module is actively spoofing.
 *
 * ## Enable Resolution
 *
 * The single boolean `skipEnabled` drives all three behavioural installers:
 *
 * ```
 * skipEnabled = perApp?.skipLockscreenEnabledOverride ?: config.skipLockscreenEnabled
 * ```
 *
 * Truth table (Req 9 AC 3):
 *
 * | `config.skipLockscreenEnabled` | `perApp?.skipLockscreenEnabledOverride` | `skipEnabled` |
 * |-------------------------------|------------------------------------------|---------------|
 * | any                           | `true`                                   | `true`        |
 * | any                           | `false`                                  | `false`       |
 * | `true`                        | `null` (incl. `perApp == null`)          | `true`        |
 * | `false`                       | `null` (incl. `perApp == null`)          | `false`       |
 *
 * ## Thread Safety
 *
 * [install] is invoked once at `handleLoadPackage` time and never
 * concurrently with itself within a single process. The per-installer
 * handlers registered downstream are stateless and read-only over the
 * captured `ConfigPayload`; no per-invocation mutable state is introduced
 * by this module.
 *
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.skipLockscreenEnabled
 *   Profile-global master switch (Req 9 AC 2).
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.skipLockscreenEnabledOverride
 *   Per-app override of the global switch (Req 9 AC 3).
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.lockscreenSpoofMode
 *   Req 2 spoof mode consulted for AC 5 priority yield.
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.isKeyguardSecureValue
 *   Return value for `isKeyguardSecure` when spoof mode is `"off"`.
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.isDeviceSecureValue
 *   Return value for `isDeviceSecure` when spoof mode is `"off"`.
 * @see LockscreenSpoofHook
 *   Sibling Req 2 module; this module and [LockscreenSpoofHook] are
 *   strictly isolated per Req 9 AC 6.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object SkipLockscreenHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.SkipLockscreen"

    /**
     * FQN of the client-side `KeyguardManager` class that this module hooks
     * (Req 9 AC 1). It is a public SDK class (API 1) and ships on every
     * Android version the module supports — its absence is treated as a
     * platform anomaly and routed through `CrashReportBridge` per the
     * design.md §6.1 "public SDK class missing" variant, rather than being
     * swallowed as a normal adaptation failure.
     */
    private const val TARGET_CLASS = "android.app.KeyguardManager"

    // ========================================================================
    // Entry point
    // ========================================================================

    /**
     * Install the skip-lockscreen hook suite for the loaded package.
     *
     * Resolves the effective `skipEnabled` flag per Req 9 AC 3 using the
     * `override ?: global` pattern, then dispatches to the three private
     * installers:
     *
     * 1. [installRequestDismissKeyguard] — **always** invoked, regardless
     *    of `skipEnabled`. Req 9 AC 9 demands that the trace record for
     *    `requestDismissKeyguard` fires whenever
     *    [com.tiger.xposed.Main.hookTracerEnabled] is `true`, independent
     *    of this module's own enable state. The installer handles the
     *    branch internally: it registers a single hook that traces first
     *    and only short-circuits the void return when `skipEnabled` is
     *    `true`. (Implementation detail owned by Task 15.4.)
     * 2. [installUnconditionalFalseReturns] — invoked **only** when
     *    `skipEnabled` is `true`. Registers the three unconditional-`false`
     *    hooks (`isKeyguardLocked` / `isDeviceLocked` /
     *    `inKeyguardRestrictedInputMode`) per Req 9 AC 1.
     * 3. [installConditionalSecureYielding] — invoked **only** when
     *    `skipEnabled` is `true`. Internally further gates registration on
     *    `perApp.lockscreenSpoofMode == "off"` to honour the Req 2
     *    priority yield (Req 9 AC 5).
     *
     * When `config.skipLockscreenEnabled` is `false` **and** no per-app
     * override opts in (the default configuration), only the tracer-scoped
     * branch of [installRequestDismissKeyguard] runs — and that branch is
     * itself a no-op whenever [com.tiger.xposed.Main.hookTracerEnabled] is
     * also `false`, so the fully-default profile observes zero hook
     * registrations for this module. (The hook point itself is still
     * registered so that enabling HookTracer at runtime picks it up — the
     * overhead when the tracer is off is a single volatile boolean read
     * per `requestDismissKeyguard` invocation, matching the Req 9 AC 9
     * "zero overhead when tracer disabled" intent.)
     *
     * @param lpparam LSPosed loaded-package handle for the current process.
     *   Only [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are read.
     * @param config  active profile payload; the per-app rule is resolved
     *   via [ConfigBridge.ConfigPayload.getPerAppRule].
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val perApp: ConfigBridge.PerAppConfig? = config.getPerAppRule(lpparam.packageName)

        // Req 9 AC 3: override ?: global. A non-null per-app override wins over
        // the Profile-global switch; `null` (including "no per-app rule at all")
        // inherits the global value. Cross-cutting constraint 3 mandates this
        // merge pattern — do not introduce a new one.
        val skipEnabled: Boolean =
            perApp?.skipLockscreenEnabledOverride ?: config.skipLockscreenEnabled

        // Req 9 AC 9: the requestDismissKeyguard trace MUST be installed
        // regardless of `skipEnabled`, because its gating variable is the
        // HookTracer switch, not the skip-lockscreen switch. The installer
        // reads `skipEnabled` internally so it can still short-circuit the
        // void-return spoofing behaviour when the module is disabled.
        installRequestDismissKeyguard(lpparam, config)

        // Req 9 AC 4: when the module is disabled, the behavioural hooks are
        // simply not registered — no state to clear, no cache to invalidate.
        if (!skipEnabled) {
            return
        }

        // Req 9 AC 1 (subset): the three methods whose spoofed return value
        // does not depend on any Req 2 state. Always `false` when the module
        // is active.
        installUnconditionalFalseReturns(lpparam)

        // Req 9 AC 1 (remaining two) + AC 5: isKeyguardSecure / isDeviceSecure
        // yield to Req 2's `lockscreen_spoof_mode` when that mode is not
        // `"off"`. The installer owns that decision — see its KDoc for the
        // truth table.
        installConditionalSecureYielding(lpparam, perApp)
    }

    // ========================================================================
    // Per-method stubs — filled in by Tasks 15.2 / 15.3 / 15.4
    // ========================================================================

    /**
     * Register `HotSwappableHook` wrappers that force three
     * `android.app.KeyguardManager` boolean queries to return `false`
     * unconditionally (Req 9 AC 1, "skipEnabled" branch):
     *
     * - `isKeyguardLocked()` → `false`
     * - `isDeviceLocked()` → `false`
     * - `inKeyguardRestrictedInputMode()` → `false`
     *
     * Each registration lives in its own `try`/`catch` so a single missing
     * overload does not cascade (Req 9 AC 8). Class-level
     * `ClassNotFoundError` on `KeyguardManager` aborts the entire installer
     * silently with a diagnostic — but this is considered pathological
     * (AOSP always ships `KeyguardManager` as a public SDK class).
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] is read.
     */
    private fun installUnconditionalFalseReturns(
        lpparam: XC_LoadPackage.LoadPackageParam,
    ) {
        val pkg = lpparam.packageName

        // Req 9 AC 1 (false-return subset): three KeyguardManager boolean
        // queries that must unconditionally report "device unlocked, no
        // restricted input mode". The enable gate (skipEnabled) has already
        // been evaluated by [install]; by the time execution reaches here,
        // the module has committed to registering this hook set.
        val hookNames: Set<String> = setOf(
            "isKeyguardLocked",
            "isDeviceLocked",
            "inKeyguardRestrictedInputMode",
        )

        // `android.app.KeyguardManager` is a public SDK class present on
        // every Android version we target — its absence is a platform
        // anomaly rather than a version quirk. Defensive-in-depth: route a
        // missing class to `CrashReportBridge` so the anomaly is surfaced
        // rather than swallowed. Task directive + design.md §6.1 "public
        // SDK class missing" variant. Catch both the Xposed-native Error
        // and the plain checked exception to match every LSPosed
        // implementation (same pattern as A11yHideHook.installForTargetApp).
        val cls: Class<*> = try {
            XposedHelpers.findClass(TARGET_CLASS, lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        } catch (e: ClassNotFoundException) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        // Enumerate every declared overload of the target method names.
        // `declaredMethods` (not `methods`) scopes to KeyguardManager itself
        // — inherited members are not hook targets. `inKeyguardRestrictedInputMode`
        // is a single no-arg overload historically, but we enumerate defensively
        // in case an OEM fork adds one.
        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name in hookNames }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "SkipLockscreenHook",
                targetMethod = "declaredMethods:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            log(
                "installUnconditionalFalseReturns: no matching overloads on " +
                    "$TARGET_CLASS for pkg=$pkg names=$hookNames — nothing to hook"
            )
            return
        }

        // Per-overload registration with individual try/catch so one
        // broken overload (signature drift on a particular OEM/API level)
        // does not cascade to the rest (Req 9 AC 8).
        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String =
                        "SkipLockscreen.falseReturn.${method.name}"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Req 9 AC 1: unconditional false — no per-call
                        // predicate, no args inspection. `param.result` is
                        // the only mutation; errors here cannot realistically
                        // occur but are swallowed defensively so a spurious
                        // runtime issue never propagates back to the caller.
                        try {
                            param.result = false
                        } catch (t: Throwable) {
                            XposedBridge.log(
                                "[$TAG] false-return mutation failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                            CrashReportBridge.reportHookException(
                                t,
                                hookClass = "SkipLockscreenHook",
                                targetMethod = targetMethod,
                                targetPackage = pkg,
                            )
                        }
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                // Per-overload signature drift — report and continue with
                // the remaining overloads (Req 9 AC 8 + design.md §6.1).
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                // Any other `hookMethod` failure — isolate and report so
                // one broken overload does not cascade (Req 9 AC 8).
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "installUnconditionalFalseReturns: registered $registered/${overloads.size} " +
                "overload(s) for pkg=$pkg"
        )
    }

    /**
     * Register `HotSwappableHook` wrappers for the two `KeyguardManager`
     * methods whose handling is shared with Req 2's [LockscreenSpoofHook]
     * (Req 9 AC 1 + AC 5):
     *
     * - `isKeyguardSecure()` → [ConfigBridge.PerAppConfig.isKeyguardSecureValue]
     *   (default `true`) **iff** `perApp.lockscreenSpoofMode == "off"`.
     * - `isDeviceSecure()` → [ConfigBridge.PerAppConfig.isDeviceSecureValue]
     *   (default `true`) **iff** `perApp.lockscreenSpoofMode == "off"`.
     *
     * **AC 5 priority yield**: when [perApp] is non-null and
     * [ConfigBridge.PerAppConfig.lockscreenSpoofMode] is any value other
     * than [LockscreenSpoofHook.MODE_OFF], this installer registers
     * **nothing** for these two methods. In that configuration Req 2 owns
     * the lockscreen-secure semantics end-to-end:
     * `LockscreenSpoofHook` spoofs `LockPatternUtils.isSecure` (the
     * implementation to which `KeyguardManager.isKeyguardSecure` delegates
     * through the system server), so leaving `KeyguardManager` unhooked
     * causes the call chain to naturally produce the Req 2 value.
     *
     * When [perApp] is `null` or the mode is `"off"`, both methods ARE
     * registered using the per-app `*SecureValue` field (or its default
     * `true`).
     *
     * Per-method failure classification matches
     * [installUnconditionalFalseReturns]:
     *
     * - `ClassNotFoundError` on `KeyguardManager` → diagnostic + abort.
     * - `NoSuchMethodError` / `NoSuchMethodException` on an individual
     *   method → `CrashReportBridge.reportHookException`, sibling method
     *   continues to register (Req 9 AC 8).
     *
     * Implementation lands in Task 15.3. Empty body for now.
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] is read.
     * @param perApp  per-app rule for the loaded package (may be `null`
     *   when no per-app override is configured); the `lockscreenSpoofMode`
     *   gate is read here, and the `*SecureValue` fields are passed
     *   through to the registered handlers.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun installConditionalSecureYielding(
        lpparam: XC_LoadPackage.LoadPackageParam,
        perApp: ConfigBridge.PerAppConfig?,
    ) {
        val pkg = lpparam.packageName

        // Req 9 AC 5: priority yield to Req 2.
        //
        // When the per-app `lockscreenSpoofMode` is anything other than
        // "off", this installer registers **nothing** — `LockscreenSpoofHook`
        // (Req 2) owns the `isKeyguardSecure` / `isDeviceSecure` semantics
        // end-to-end via its `LockPatternUtils.isSecure` hook, and
        // `KeyguardManager.isKeyguardSecure` naturally delegates into that
        // path through the system server when left unhooked. Registering
        // here would overwrite the Req 2 value. See design.md §3.9.
        //
        // `perApp == null` is treated as mode="off" (the default), so a
        // Target_App without an explicit per-app rule still gets the skip
        // module's spoofed `*SecureValue` returns.
        val spoofMode: String = perApp?.lockscreenSpoofMode ?: LockscreenSpoofHook.MODE_OFF
        if (spoofMode != LockscreenSpoofHook.MODE_OFF) {
            log(
                "installConditionalSecureYielding: yielding to LockscreenSpoofHook " +
                    "for pkg=$pkg (spoofMode=$spoofMode) — not registering isKeyguardSecure / isDeviceSecure"
            )
            return
        }

        // Resolved per-app values, with the Req 9 config defaults
        // (`true` / `true`). Modelled as an immutable map from the target
        // method name to the boolean the hook must return.
        val returnValues: Map<String, Boolean> = mapOf(
            "isKeyguardSecure" to (perApp?.isKeyguardSecureValue ?: true),
            "isDeviceSecure" to (perApp?.isDeviceSecureValue ?: true),
        )

        // See installUnconditionalFalseReturns for the rationale behind
        // catching both the Xposed-native Error and the checked exception.
        val cls: Class<*> = try {
            XposedHelpers.findClass(TARGET_CLASS, lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        } catch (e: ClassNotFoundException) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name in returnValues.keys }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "SkipLockscreenHook",
                targetMethod = "declaredMethods:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            log(
                "installConditionalSecureYielding: no matching overloads on " +
                    "$TARGET_CLASS for pkg=$pkg names=${returnValues.keys} — nothing to hook"
            )
            return
        }

        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            val returnValue = returnValues[method.name] ?: continue
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String =
                        "SkipLockscreen.secureYield.${method.name}"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Resolved per-app `*SecureValue` for this specific
                        // method — no per-call predicate, the spoofMode gate
                        // was already applied at install time (AC 5).
                        try {
                            param.result = returnValue
                        } catch (t: Throwable) {
                            XposedBridge.log(
                                "[$TAG] secure-yield mutation failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                            CrashReportBridge.reportHookException(
                                t,
                                hookClass = "SkipLockscreenHook",
                                targetMethod = targetMethod,
                                targetPackage = pkg,
                            )
                        }
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                // Per-overload signature drift — isolate and continue (Req 9 AC 8).
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "installConditionalSecureYielding: registered $registered/${overloads.size} " +
                "overload(s) for pkg=$pkg (spoofMode=off)"
        )
    }

    /**
     * Register a **single** `HotSwappableHook` on
     * `android.app.KeyguardManager.requestDismissKeyguard(Activity, KeyguardDismissCallback)`
     * whose `beforeHookedMethod` body is required to run in three strictly-
     * ordered phases (Req 9 AC 9 + AC 1):
     *
     * 1. **Trace-first (tracer-scoped).** Guard on
     *    [com.tiger.xposed.Main.hookTracerEnabled] and emit a
     *    `HookTracerBridge.tracePoint("skip_lockscreen_dismiss", ...)` with
     *    the caller `Activity` class name and the package name. This phase
     *    runs **regardless** of the module's `skipEnabled` state — AC 9
     *    explicitly requires tracer behaviour to be independent of the
     *    skip-lockscreen switch.
     * 2. **Short-circuit when disabled.** If `skipEnabled` is `false`,
     *    `return` immediately after the trace phase — the original
     *    `requestDismissKeyguard` is allowed to run normally, so the user
     *    still interacts with the real lockscreen while the trace captures
     *    the call for analysis.
     * 3. **Spoof dismiss when enabled.** Reflectively invoke
     *    `callback.onDismissSucceeded()` on the second argument when it is
     *    non-null (swallow any reflective failure with an
     *    [XposedBridge.log] warning per design.md §3.9 error handling),
     *    then set `param.result = null`. In `beforeHookedMethod`, the
     *    Kotlin property accessor dispatches to
     *    `MethodHookParam.setResult(Object)` which internally flips the
     *    package-private `returnEarly` field, suppressing the original
     *    `requestDismissKeyguard` call without needing direct field access.
     *
     * Because this hook is registered **unconditionally** by [install],
     * the closure captured here must read the live `skipEnabled` value at
     * invocation time — by either (a) recomputing
     * `perApp?.skipLockscreenEnabledOverride ?: config.skipLockscreenEnabled`
     * from a captured [ConfigBridge.ConfigPayload] reference, or (b)
     * capturing a snapshot of the boolean at install time. Task 15.4
     * chooses between (a) and (b) based on how hot-reload semantics are
     * expected to flow through the handler; the skeleton takes no stance.
     *
     * Per-method failure classification:
     *
     * - `ClassNotFoundError` on `KeyguardManager` → diagnostic + no-op.
     * - `NoSuchMethodError` / `NoSuchMethodException` on
     *   `requestDismissKeyguard` → `CrashReportBridge.reportHookException`
     *   (Req 9 AC 8).
     *
     * Implementation lands in Task 15.4. Empty body for now.
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are read. The
     *   package name is folded into the trace payload.
     * @param config  active profile payload. Captured by the installed
     *   handler so `skipEnabled` can be re-resolved at every invocation
     *   per the Req 9 AC 9 "tracer-scoped, not skip-scoped" contract —
     *   registration runs unconditionally, the per-call phase-2 check
     *   is what flips spoofing on and off.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun installRequestDismissKeyguard(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
    ) {
        val pkg = lpparam.packageName

        // Resolve the class once up front. Failure here aborts only this
        // installer (the three unconditional-false hooks, if they ran at
        // all, already ran first and are independent).
        val cls: Class<*> = try {
            XposedHelpers.findClass(TARGET_CLASS, lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        } catch (e: ClassNotFoundException) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SkipLockscreenHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        // Target overload: requestDismissKeyguard(Activity, KeyguardDismissCallback).
        // Historically this is the only overload of requestDismissKeyguard on
        // KeyguardManager (API 26+), but we enumerate by name rather than
        // hard-coding the (Activity, KeyguardDismissCallback) signature so
        // an OEM fork that renames / re-typed the callback parameter still
        // gets its overload registered.
        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name == "requestDismissKeyguard" }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "SkipLockscreenHook",
                targetMethod = "declaredMethods:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            // API 25 and below do not expose requestDismissKeyguard; this is
            // the expected case on pre-O devices, not an error.
            log(
                "installRequestDismissKeyguard: no requestDismissKeyguard overloads on " +
                    "$TARGET_CLASS for pkg=$pkg — platform likely pre-O, skipping"
            )
            return
        }

        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String =
                        "SkipLockscreen.requestDismissKeyguard"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Phase 1 — Trace-first (tracer-scoped, Req 9 AC 9).
                        //
                        // The guard is on `Main.hookTracerEnabled` (not on
                        // the module's `skipEnabled`), so a Target_App with
                        // skip-lockscreen OFF but HookTracer ON still emits
                        // this event. The nested `if` also keeps the map
                        // literal construction off the hot path when the
                        // tracer is disabled (zero-overhead requirement).
                        if (Main.hookTracerEnabled) {
                            try {
                                val activity = param.args?.getOrNull(0)
                                val callerClass = activity?.javaClass?.name ?: "unknown"
                                HookTracerBridge.tracePoint(
                                    "skip_lockscreen_dismiss",
                                    mapOf("caller" to callerClass, "pkg" to pkg),
                                )
                            } catch (t: Throwable) {
                                // Tracing must never affect the hooked call —
                                // swallow any failure with a diagnostic line.
                                XposedBridge.log(
                                    "[$TAG] trace emission failed for $targetMethod: " +
                                        "${t.javaClass.simpleName}: ${t.message}"
                                )
                            }
                        }

                        // Phase 2 — Short-circuit when disabled.
                        //
                        // Re-read `skipEnabled` at every call by resolving
                        // `perApp?.skipLockscreenEnabledOverride ?: config.skipLockscreenEnabled`
                        // against the captured `ConfigPayload`. The payload
                        // itself is effectively immutable — `ConfigBridge`
                        // rebuilds it on every profile change — so this is
                        // a cheap field read, and it means the module can
                        // in principle track future `fetchConfig` refreshes
                        // without re-registering this hook. If `perApp`
                        // resolution itself throws (shouldn't, but be safe),
                        // treat it as "disabled" so we don't spoof a dismiss
                        // on behalf of a Target_App whose config we failed
                        // to read.
                        val skipEnabledNow: Boolean = try {
                            val perAppNow = config.getPerAppRule(pkg)
                            perAppNow?.skipLockscreenEnabledOverride
                                ?: config.skipLockscreenEnabled
                        } catch (t: Throwable) {
                            XposedBridge.log(
                                "[$TAG] WARN: per-app resolution failed for pkg=$pkg, " +
                                    "treating skipEnabled=false: ${t.javaClass.simpleName}: ${t.message}"
                            )
                            false
                        }

                        if (!skipEnabledNow) {
                            // Tracer may have recorded the call above; the
                            // original KeyguardManager.requestDismissKeyguard
                            // now runs unimpeded.
                            return
                        }

                        // Phase 3 — Spoof dismiss when enabled.
                        //
                        // Invoke `callback.onDismissSucceeded()` reflectively
                        // on args[1] if non-null, then short-circuit the
                        // void return. design.md §3.9 error handling: a
                        // reflective failure on the callback is logged at
                        // WARN and the original call is allowed to proceed
                        // (no `returnEarly` on that path).
                        val callback = param.args?.getOrNull(1)
                        if (callback != null) {
                            try {
                                callback.javaClass
                                    .getMethod("onDismissSucceeded")
                                    .invoke(callback)
                            } catch (t: Throwable) {
                                XposedBridge.log(
                                    "[$TAG] WARN: onDismissSucceeded reflection failed for pkg=$pkg, " +
                                        "letting original call proceed: " +
                                        "${t.javaClass.simpleName}: ${t.message}"
                                )
                                // Fall through WITHOUT setting returnEarly —
                                // the real KeyguardManager handles the dismiss
                                // normally so the user at least sees the
                                // real lockscreen UI.
                                return
                            }
                        }

                        // void method — short-circuit by setting result.
                        // `setResult(null)` internally flips the private
                        // `returnEarly` field, so the original system call
                        // is suppressed without us touching the package-
                        // private field directly.
                        param.result = null
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "SkipLockscreenHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "installRequestDismissKeyguard: registered $registered/${overloads.size} " +
                "overload(s) for pkg=$pkg"
        )
    }

    // ========================================================================
    // Reflection helpers
    // ========================================================================

    /**
     * Compact parameter signature for log / `CrashReportBridge` diagnostics,
     * e.g. `"(int)"` for `isDeviceLocked(int)` or `"()"` for `isKeyguardLocked()`.
     * Mirrors the helper used by [A11yHideHook] so crash reports across
     * modules share one format.
     */
    private fun Method.parameterSignature(): String {
        if (parameterTypes.isEmpty()) return "()"
        return parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }
}
