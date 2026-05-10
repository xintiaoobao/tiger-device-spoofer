package com.tiger.xposed.hooks

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

/**
 * Accessibility Service List Hiding Hook — `AccessibilityManager(Service)` +
 * `AccessibilityUserState` (Req 8, Tiger-Panda-Parity spec).
 *
 * Makes a Target_App see an "empty, accessibility-free" device by returning
 * empty service lists and `isTouchExplorationEnabled() == false` from both
 * the Target_App client cache (`android.view.accessibility.AccessibilityManager`)
 * and the privileged `system_server` side (`AccessibilityManagerService` +
 * `AccessibilityUserState`). Intended to defeat the common fintech
 * risk-control check "if any accessibility service is enabled, refuse to run".
 *
 * This file is the **skeleton** produced by Task 14.1 of the
 * `tiger-panda-parity` spec. Per-process hook wiring lands incrementally:
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 14.1 | **This file** — mode constants, [effectiveEnabled], [install] router, process stubs |
 * | 14.2 | [installForTargetApp] — client-side `AccessibilityManager` in app processes |
 * | 14.3 | [installForSystemServer] — `AccessibilityManagerService` + `AccessibilityUserState` on `pkg == "android"` |
 *
 * ## Acceptance Criteria addressed here (Req 8)
 *
 * This skeleton discharges the routing, enable-resolution, and mode-constant
 * obligations of Req 8. Downstream installation tasks consume [MODE_ENABLED_ONLY]
 * / [MODE_ALL] and the `enabled` result of [effectiveEnabled] — there is no
 * other truth table.
 *
 * - **AC 1** — the two privileged target classes
 *   (`com.android.server.accessibility.AccessibilityManagerService` and
 *   `com.android.server.accessibility.AccessibilityUserState`) are reached
 *   through [installForSystemServer]; the client-side
 *   `android.view.accessibility.AccessibilityManager` is reached through
 *   [installForTargetApp]. Class enumeration lives with each installer.
 * - **AC 2** — the two config knobs
 *   [ConfigBridge.ConfigPayload.hideAccessibilityEnabled] (boolean) and
 *   [ConfigBridge.ConfigPayload.hideAccessibilityMode] (enum
 *   `"enabled_only" | "all"`) are consumed by [install] directly; the mode
 *   string is passed down to the per-process installers so Tasks 14.2 / 14.3
 *   share one source of truth.
 * - **AC 3** — in [MODE_ENABLED_ONLY] (the default), the enabled-services
 *   list and `isTouchExplorationEnabled` will be spoofed; the
 *   installed-services list is **kept untouched** — Task 14.2 / 14.3 must
 *   not register a hook for `getInstalledAccessibilityServiceList` in this
 *   mode. This guarantee is materialised by branching on [MODE_ALL] at the
 *   registration site, not by post-hoc filtering.
 * - **AC 4** — in [MODE_ALL], the installed-services list is additionally
 *   cleared. Tasks 14.2 / 14.3 gate that extra registration on
 *   `mode == MODE_ALL`.
 * - **AC 5** — when the effective enable is `false` (either the global
 *   switch is off, the per-app master switch [ConfigBridge.PerAppConfig.a11yEnabled]
 *   is off, or the per-app override
 *   [ConfigBridge.PerAppConfig.hideAccessibilityEnabledOverride] is `false`),
 *   [install] returns immediately **without registering any hook**. The
 *   "clear any cached filter list" sub-requirement is satisfied vacuously:
 *   this module holds **no** cross-invocation mutable state, so "not
 *   registering" is semantically equivalent to "cleared" (see design.md §3.8
 *   "Req 8 AC 5 的'缓存清空'语义").
 * - **AC 6** — [installForTargetApp] covers the non-Binder client path
 *   `android.view.accessibility.AccessibilityManager` so apps that read from
 *   the client-side cache rather than crossing the Binder still observe the
 *   spoofed state.
 * - **AC 7** — [installForSystemServer] must probe
 *   `com.android.server.accessibility.AccessibilityUserState` at runtime via
 *   `XposedHelpers.findClass` and, on `ClassNotFoundException`, skip the
 *   inner-state hooks silently while emitting an [XposedBridge.log] debug
 *   line. This is the API 29 / pre-refactor case where no such class
 *   existed. The router does **not** pre-check the class — each installer
 *   owns its own per-class existence probe (matches `LockscreenSpoofHook`).
 * - **AC 8** — all hook points registered by Tasks 14.2 / 14.3 SHALL be
 *   wrapped with `com.tiger.xposed.bridge.HotSwappableHook` so the active
 *   handler can be atomically swapped when the profile changes without
 *   re-loading the module. The skeleton does not register hooks directly
 *   and therefore imposes no additional constraint beyond documenting the
 *   contract for downstream tasks.
 * - **AC 9** — [effectiveEnabled] honours
 *   [ConfigBridge.PerAppConfig.hideAccessibilityEnabledOverride] so a user
 *   can flip the hook off for a specific Target_App while keeping it on
 *   globally. The override composes with
 *   [ConfigBridge.PerAppConfig.a11yEnabled] (the per-app module master
 *   switch) such that either being `false` yields `false`.
 *
 * ## Process Routing
 *
 * LSPosed invokes `handleLoadPackage` once per process; Req 8 demands hooks
 * in two distinct processes (the client app and `system_server`). We
 * dispatch by `lpparam.packageName`:
 *
 * | `lpparam.packageName` | Handler                  |
 * |-----------------------|--------------------------|
 * | `"android"`           | [installForSystemServer] |
 * | anything else         | [installForTargetApp]    |
 *
 * Task 1.4 (`xposed_scope.list` includes `android`) and Task 1.5
 * (`Main.handleLoadPackage` dispatches `"android"` to this module rather
 * than early-returning) are prerequisites that make the `system_server`
 * branch actually reachable. Until those land, only the Target_App branch
 * fires in practice, but the router is already in place so the later
 * wiring is a pure `Main.kt` change.
 *
 * ## Enable Resolution Truth Table
 *
 * `enabled = effectiveEnabled(config, pkg)` — no hook is registered when
 * `enabled == false`. The table below enumerates every branch of
 * [effectiveEnabled] and matches design.md §3.8 pseudocode one-for-one:
 *
 * | Global `hideAccessibilityEnabled` | `perApp == null` | `perApp.a11yEnabled` | `perApp.hideAccessibilityEnabledOverride` | `enabled` |
 * |-----------------------------------|------------------|----------------------|--------------------------------------------|-----------|
 * | `false`                           | any              | any                  | any                                        | `false`   |
 * | `true`                            | `true`           | —                    | —                                          | `true`    |
 * | `true`                            | `false`          | `false`              | any                                        | `false`   |
 * | `true`                            | `false`          | `true`               | `null`                                     | `true`    |
 * | `true`                            | `false`          | `true`               | `true`                                     | `true`    |
 * | `true`                            | `false`          | `true`               | `false`                                    | `false`   |
 *
 * This is the full decision structure — Tasks 14.2 / 14.3 do not re-derive
 * it.
 *
 * ## Mode Semantics
 *
 * The mode string (Req 8 AC 2) is passed unchanged to the per-process
 * installers. Two valid values are recognised:
 *
 * | Mode                 | Effect (Req 8 AC 3 / AC 4)                                                                                                                            |
 * |----------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------|
 * | [MODE_ENABLED_ONLY]  | `getEnabledAccessibilityServiceList` → empty, `isTouchExplorationEnabled` → `false`; `getInstalledAccessibilityServiceList` unchanged.                 |
 * | [MODE_ALL]           | Same as above plus `getInstalledAccessibilityServiceList` → empty.                                                                                    |
 *
 * Any other string is an invalid configuration. Per design.md §4.1 the
 * enum is stored as a plain [String] so unknown values survive deserialization
 * and must be handled at the consumption site. [install] accepts them by
 * falling through to [MODE_ENABLED_ONLY] semantics (the most conservative
 * of the two spoofing modes) rather than aborting, and emits a diagnostic
 * via [XposedBridge.log]. No mode value causes hooks to register **more**
 * than [MODE_ALL] would, so the fallback cannot over-spoof.
 *
 * ## Thread Safety
 *
 * [install] is invoked at `handleLoadPackage` time and never concurrently
 * with itself within a single process. [effectiveEnabled] is pure. The
 * module keeps no mutable state across calls — see Req 8 AC 5 discussion
 * above.
 *
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.hideAccessibilityEnabled
 *   Profile-global master switch (Req 8 AC 2).
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.hideAccessibilityMode
 *   Profile-global scope selector (Req 8 AC 2 / AC 3 / AC 4).
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.a11yEnabled
 *   Per-app module master switch (Req 8 AC 9 composition input).
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.hideAccessibilityEnabledOverride
 *   Per-app override of the global switch (Req 8 AC 9).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object A11yHideHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.A11yHide"

    // ========================================================================
    // Mode constants (Req 8 AC 2 / AC 3 / AC 4)
    // ========================================================================

    /**
     * Scope = enabled services only.
     *
     * - `getEnabledAccessibilityServiceList` → `emptyList()`
     * - `isTouchExplorationEnabled` → `false`
     * - `getInstalledAccessibilityServiceList` → **unchanged** (real value)
     *
     * Matches [ConfigBridge.ConfigPayload.hideAccessibilityMode]'s default
     * value `"enabled_only"` (Req 8 AC 3).
     */
    const val MODE_ENABLED_ONLY: String = "enabled_only"

    /**
     * Scope = both enabled and installed services.
     *
     * Same semantics as [MODE_ENABLED_ONLY] plus:
     * - `getInstalledAccessibilityServiceList` → `emptyList()`
     *
     * Req 8 AC 4.
     */
    const val MODE_ALL: String = "all"

    // ========================================================================
    // Enable resolution (Req 8 AC 2 / AC 5 / AC 9)
    // ========================================================================

    /**
     * Resolve the effective enable state for a given package, composing the
     * Profile-global [ConfigBridge.ConfigPayload.hideAccessibilityEnabled]
     * with the per-app [ConfigBridge.PerAppConfig.a11yEnabled] master switch
     * and the per-app [ConfigBridge.PerAppConfig.hideAccessibilityEnabledOverride].
     *
     * Mirrors design.md §3.8 pseudocode exactly:
     *
     * ```
     * if (!config.hideAccessibilityEnabled) return false
     * val perApp = config.getPerAppRule(pkg) ?: return true
     * if (!perApp.a11yEnabled) return false
     * return perApp.hideAccessibilityEnabledOverride ?: true
     * ```
     *
     * The order of checks matters for the "missing per-app rule inherits
     * global" contract — see the truth table in the class-level KDoc.
     *
     * @param config active profile payload.
     * @param pkg    package name whose effective state is being resolved.
     * @return `true` when the module SHOULD install hooks for [pkg],
     *         `false` when it SHOULD short-circuit (Req 8 AC 5).
     */
    private fun effectiveEnabled(
        config: ConfigBridge.ConfigPayload,
        pkg: String,
    ): Boolean {
        // Req 8 AC 2 + AC 5: the Profile-global switch is the outermost gate.
        if (!config.hideAccessibilityEnabled) return false

        // No per-app rule ⇒ inherit the global decision (which is "enabled"
        // at this point because the early-return above filtered "disabled").
        val perApp = config.getPerAppRule(pkg) ?: return true

        // Per-app module master switch (cross-cutting constraint 3: same
        // merge pattern as every other *Enabled field on PerAppConfig).
        if (!perApp.a11yEnabled) return false

        // Req 8 AC 9: per-app override of the global switch. `null` falls
        // back to "inherit global" which — after the `hideAccessibilityEnabled`
        // check above — is `true`.
        return perApp.hideAccessibilityEnabledOverride ?: true
    }

    // ========================================================================
    // Entry point — per-process router
    // ========================================================================

    /**
     * Install the appropriate set of Accessibility hiding hooks for the
     * loaded package.
     *
     * Short-circuits (per Req 8 AC 5) when [effectiveEnabled] returns
     * `false`. In that case no hook is registered and no state is mutated —
     * which also satisfies Req 8 AC 5's "clear any cached filter list"
     * sub-requirement vacuously because the module carries no such cache
     * (see class-level KDoc).
     *
     * When [effectiveEnabled] returns `true`, dispatches to the per-process
     * installer determined by `lpparam.packageName`:
     *
     * - `"android"` → [installForSystemServer] (Req 8 AC 1 + AC 7)
     * - any other package → [installForTargetApp] (Req 8 AC 6)
     *
     * The per-process installers receive the resolved mode string
     * ([MODE_ENABLED_ONLY] or [MODE_ALL]) and own the per-class existence
     * probing and `HotSwappableHook` wrapping (Req 8 AC 7 / AC 8).
     *
     * Unknown mode strings are coerced to [MODE_ENABLED_ONLY] — the more
     * conservative of the two spoofing scopes — and a diagnostic is
     * emitted. This is a defensive fall-through for the
     * [ConfigBridge.ConfigPayload.hideAccessibilityMode] string enum; see
     * design.md §4.1 rationale.
     *
     * @param lpparam LSPosed loaded-package handle for the current process.
     * @param config  active profile payload; per-app overrides are resolved
     *   via [ConfigBridge.ConfigPayload.getPerAppRule].
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Req 8 AC 5 + AC 9: composite enable check. `false` ⇒ register nothing.
        if (!effectiveEnabled(config, lpparam.packageName)) return

        // Req 8 AC 2: Profile-global mode selector passes through unchanged
        // so Tasks 14.2 / 14.3 see one canonical string per install cycle.
        val rawMode = config.hideAccessibilityMode
        val mode = when (rawMode) {
            MODE_ENABLED_ONLY, MODE_ALL -> rawMode
            else -> {
                XposedBridge.log(
                    "[$TAG] unrecognised hideAccessibilityMode='$rawMode' for " +
                        "${lpparam.packageName}; treating as '$MODE_ENABLED_ONLY'"
                )
                MODE_ENABLED_ONLY
            }
        }

        when (lpparam.packageName) {
            "android" -> installForSystemServer(lpparam, mode)
            else -> installForTargetApp(lpparam, mode)
        }
    }

    // ========================================================================
    // Per-process stubs — filled in by Tasks 14.2 / 14.3
    // ========================================================================

    /**
     * FQN of the client-side `AccessibilityManager` class resolved by
     * [installForTargetApp]. It is a public SDK class (added in API 4)
     * that ships on every Android version we target — its absence is
     * treated as a hook failure rather than a version quirk
     * (design.md §6.1 row "public SDK class missing" variant handled as
     * `CrashReportBridge.reportHookException` per the explicit task
     * directive).
     */
    private const val TARGET_APP_CLASS = "android.view.accessibility.AccessibilityManager"

    /**
     * Install client-side `android.view.accessibility.AccessibilityManager`
     * hooks in a regular Target_App process (Req 8 AC 6).
     *
     * Hooked methods (every declared overload of each name is registered
     * individually via `cls.declaredMethods.filter`):
     *
     * - `isEnabled()` → `false` (Req 8 AC 3 core check used by many
     *   Target_App risk-control paths before they look at the list).
     * - `isTouchExplorationEnabled()` → `false` (Req 8 AC 3).
     * - `getEnabledAccessibilityServiceList(int feedbackTypeFlags)` →
     *   `emptyList<AccessibilityServiceInfo>()` (Req 8 AC 3). The int
     *   parameter is the feedback-type bitmask and is ignored — the
     *   hook returns an empty list regardless of which feedback types
     *   the caller asked for.
     * - `getInstalledAccessibilityServiceList()` →
     *   `emptyList<AccessibilityServiceInfo>()` **iff** [mode] ==
     *   [MODE_ALL]; otherwise the method name is **not** added to the
     *   target set at all (Req 8 AC 3 / AC 4). No post-hoc filtering —
     *   absence of hook registration is the enforcement mechanism, which
     *   is the only way to guarantee the real installed list is returned
     *   unmodified in [MODE_ENABLED_ONLY].
     *
     * Every successful registration uses [HotSwappableHook] (Req 8 AC 8)
     * so the WASM plugin layer retains its handler-swap capability.
     *
     * Error handling follows design.md §6.1:
     *
     * - `AccessibilityManager` missing → `CrashReportBridge` (explicit
     *   task directive — this is a public SDK class, absence is a
     *   platform anomaly, not a version quirk).
     * - `declaredMethods` reflection failure → `CrashReportBridge`
     *   (hardened-ART diagnostic, matches the [InstallTimeHook]
     *   pattern).
     * - Empty overload set → `XposedBridge.log` + bail (not an error
     *   per se, just nothing to hook).
     * - Per-overload `XposedBridge.hookMethod` failure
     *   (`NoSuchMethodError` or any `Throwable`) → `CrashReportBridge` +
     *   continue with the remaining overloads.
     *
     * The dispatch from a single shared handler body (keyed on
     * `param.method.name`) mirrors [InstallTimeHook] but keeps one
     * `HotSwappableHook` instance per overload so crash reports pinpoint
     * the exact reflective method that failed.
     *
     * @param lpparam LSPosed loaded-package handle for the Target_App.
     * @param mode    canonical mode string — already normalised to
     *   [MODE_ENABLED_ONLY] or [MODE_ALL] by [install]. Only [MODE_ALL]
     *   adds `getInstalledAccessibilityServiceList` to the hook set.
     */
    private fun installForTargetApp(
        lpparam: XC_LoadPackage.LoadPackageParam,
        mode: String,
    ) {
        val pkg = lpparam.packageName

        // Build the set of method names to hook from the resolved mode.
        // In MODE_ENABLED_ONLY (Req 8 AC 3) we *omit*
        // getInstalledAccessibilityServiceList entirely — not even a
        // pass-through handler is registered, guaranteeing the caller
        // observes the real installed list.
        val hookNames: Set<String> = buildSet {
            add("isEnabled")
            add("isTouchExplorationEnabled")
            add("getEnabledAccessibilityServiceList")
            if (mode == MODE_ALL) add("getInstalledAccessibilityServiceList")  // Req 8 AC 4
        }

        // Public SDK class — its absence is anomalous. Route to
        // CrashReportBridge per the explicit task directive + design.md
        // §6.1 for public SDK classes. We catch both the Xposed-native
        // Error and the plain checked exception for defence-in-depth
        // across LSPosed implementations (same pattern as
        // InstallTimeHook.install).
        val cls: Class<*> = try {
            XposedHelpers.findClass(TARGET_APP_CLASS, lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "A11yHideHook",
                targetMethod = "findClass:$TARGET_APP_CLASS",
                targetPackage = pkg,
            )
            return
        } catch (e: ClassNotFoundException) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "A11yHideHook",
                targetMethod = "findClass:$TARGET_APP_CLASS",
                targetPackage = pkg,
            )
            return
        }

        // Enumerate every declared overload of the target method names.
        // `declaredMethods` (not `methods`) restricts to methods declared
        // on AccessibilityManager itself, which is what we want —
        // inherited abstract members are not hookable targets.
        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name in hookNames }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "A11yHideHook",
                targetMethod = "declaredMethods:$TARGET_APP_CLASS",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            log(
                "installForTargetApp: no matching overloads on $TARGET_APP_CLASS " +
                    "for pkg=$pkg mode=$mode names=$hookNames — nothing to hook"
            )
            return
        }

        // Per-overload registration with individual try/catch so one
        // broken overload (signature drift on a particular OEM/API level)
        // does not cascade to the rest.
        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String = "A11yHide.client.${method.name}"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        try {
                            // Dispatch by method name. `param.method.name`
                            // matches the reflective Method we hooked —
                            // no cross-overload aliasing because each
                            // overload has its own HotSwappableHook
                            // wrapper, but keying on name keeps the
                            // branches declarative and future-proofs
                            // against hidden overloads that share a name.
                            when (param.method.name) {
                                "isEnabled",
                                "isTouchExplorationEnabled" ->
                                    param.result = false
                                "getEnabledAccessibilityServiceList" ->
                                    param.result = emptyList<AccessibilityServiceInfo>()
                                "getInstalledAccessibilityServiceList" ->
                                    // Only reachable when mode == MODE_ALL
                                    // because the method name is absent
                                    // from `hookNames` otherwise, so the
                                    // overload was never registered in the
                                    // MODE_ENABLED_ONLY branch (Req 8 AC 4).
                                    param.result = emptyList<AccessibilityServiceInfo>()
                                // No `else` — if we somehow hooked an
                                // unexpected method name we simply leave
                                // `param.result` untouched (safer than
                                // returning a type-mismatched value).
                            }
                        } catch (t: Throwable) {
                            // Runtime mutation failure — keep the real
                            // return value and report. Does NOT re-throw:
                            // letting the exception propagate would
                            // surface as a spurious AccessibilityManager
                            // error to the Target_App.
                            XposedBridge.log(
                                "[$TAG] client mutation failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                            CrashReportBridge.reportHookException(
                                t,
                                hookClass = "A11yHideHook",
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
                // the remaining overloads (design.md §6.1).
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "A11yHideHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                // Any other `hookMethod` failure — isolate and report so
                // one broken overload does not cascade.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "A11yHideHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "installForTargetApp: registered $registered/${overloads.size} overload(s) for " +
                "pkg=$pkg mode=$mode"
        )
    }

    /**
     * FQN of the `system_server`-side `AccessibilityManagerService` class
     * resolved by [installForSystemServer]. Present on every Android version
     * we target (post-API-21); absence on stripped OEM builds is handled
     * exactly like the `LockscreenSpoofHook` system_server targets — silent
     * skip per [probeSystemServerClass] (Req 8 AC 7 extrapolated to "any
     * `system_server` target class missing").
     */
    private const val SYSTEM_SERVER_AMS_CLASS =
        "com.android.server.accessibility.AccessibilityManagerService"

    /**
     * FQN of the `system_server`-side `AccessibilityUserState` class resolved
     * by [installForSystemServer]. Added in the Android 11 (API 30) a11y
     * refactor; on API 29 and earlier the rough equivalent is
     * `AccessibilityManagerService$UserState` and this FQN resolves to
     * `ClassNotFoundError`. Req 8 AC 7 requires a **silent skip** for that
     * case — [installForSystemServer] treats the CNFE as "pre-API-30 build,
     * nothing to hook here" and moves on without touching
     * [CrashReportBridge].
     */
    private const val SYSTEM_SERVER_AUS_CLASS =
        "com.android.server.accessibility.AccessibilityUserState"

    /**
     * Install `system_server`-side `AccessibilityManagerService` +
     * `AccessibilityUserState` hooks (Req 8 AC 1, design.md §3.8 Hook Target
     * Clean List).
     *
     * Target classes:
     *
     * - [SYSTEM_SERVER_AMS_CLASS] — present on every Android version we
     *   target; probed via [probeSystemServerClass] and a missing class is
     *   treated as "this OEM build stripped it" — silent skip, no
     *   `CrashReportBridge` report (matches `LockscreenSpoofHook`
     *   system_server policy).
     * - [SYSTEM_SERVER_AUS_CLASS] — API 30+ refactor; on API 29 and earlier
     *   this FQN is absent. Req 8 AC 7 explicitly mandates a silent skip
     *   plus a single [XposedBridge.log] debug line for this case.
     *
     * Target methods (see design.md §3.8 "Hook 目标清单"):
     *
     * | Class | Method(s) | Spoofed return |
     * |-------|-----------|----------------|
     * | `AccessibilityManagerService` | `getEnabledAccessibilityServiceList` (all overloads, incl. `(int, int)`) | `emptyList<AccessibilityServiceInfo>()` / `ParceledListSlice(emptyList())` |
     * | `AccessibilityManagerService` | `getInstalledAccessibilityServiceList` (all overloads, incl. `(int)`) — **only when [mode] == [MODE_ALL]** | same |
     * | `AccessibilityManagerService` | `isTouchExplorationEnabled` (all overloads, incl. `()` and `(int)`) | `false` |
     * | `AccessibilityUserState` | `getEnabledServicesLocked` (declared overloads) | `emptySet<Any>()` / compatible empty collection |
     * | `AccessibilityUserState` | `isTouchExplorationEnabledLocked` (declared overloads) | `false` |
     *
     * Each matched [Method] is registered via [XposedBridge.hookMethod]
     * wrapped in its own [HotSwappableHook] (Req 8 AC 8) so signature drift
     * on a single overload is isolated from the rest and the WASM plugin
     * layer retains its handler-swap capability per overload.
     *
     * ## Double-layer exception protection (design.md §10.7)
     *
     * Unlike [installForTargetApp], these callbacks run inside the most
     * privileged Android process. An unhandled `Throwable` escaping
     * `afterHookedMethod` on the `system_server` side can propagate into
     * the Binder dispatcher and in worst cases take `system_server` down
     * (which reboots the device). The hook body therefore wraps **every**
     * `param.result = ...` assignment in an inner try/catch that swallows
     * all `Throwable`s and falls through to the native implementation —
     * which is strictly safer than propagating the exception. The same
     * policy is applied in `LockscreenSpoofHook.hookReturnSystemSafe`; see
     * design.md §10.7 Revision Proposal for the full rationale.
     *
     * ## Error-handling contract (design.md §6.1)
     *
     * - [SYSTEM_SERVER_AMS_CLASS] missing → single `XposedBridge.log` line,
     *   skip the AMS sub-block, continue to probe AUS.
     * - [SYSTEM_SERVER_AUS_CLASS] missing → single `XposedBridge.log`
     *   "pre-API-30" line, return from the sub-installer (Req 8 AC 7
     *   explicit).
     * - `declaredMethods` reflection failure →
     *   [CrashReportBridge.reportHookException] (hardened-ART diagnostic).
     * - Empty overload set for a probed class → [XposedBridge.log] + bail;
     *   not an error per se, just "nothing to hook" on this build.
     * - Per-overload [XposedBridge.hookMethod] failure (`NoSuchMethodError`
     *   or any `Throwable`) → [CrashReportBridge.reportHookException] +
     *   continue wiring the remaining overloads (design.md §6.1 "方法签名
     *   不匹配 → CrashReportBridge + 继续其余方法").
     * - Per-callback return-type mismatch (e.g. `ParceledListSlice`
     *   construction fails, return type we cannot map to a safe empty
     *   value) → `param.result` is left untouched and a single
     *   [XposedBridge.log] line records the skip — the native
     *   implementation runs and its real value is returned, which is the
     *   safest possible fallback inside `system_server`.
     *
     * Requires Task 1.4 (`xposed_scope.list` includes `android`) and Task
     * 1.5 (`Main.handleLoadPackage` dispatches the `"android"` package to
     * this module rather than early-returning) to actually fire at runtime.
     *
     * @param lpparam LSPosed loaded-package handle; only
     *   [XC_LoadPackage.LoadPackageParam.classLoader] and
     *   [XC_LoadPackage.LoadPackageParam.packageName] are consumed.
     * @param mode    canonical mode string — already normalised to
     *   [MODE_ENABLED_ONLY] or [MODE_ALL] by [install]. Only [MODE_ALL]
     *   adds `getInstalledAccessibilityServiceList` to the AMS hook set
     *   (Req 8 AC 4).
     */
    private fun installForSystemServer(
        lpparam: XC_LoadPackage.LoadPackageParam,
        mode: String,
    ) {
        val pkg = lpparam.packageName
        val cl = lpparam.classLoader

        // --- 1. com.android.server.accessibility.AccessibilityManagerService
        val amsCls = probeSystemServerClass(cl, SYSTEM_SERVER_AMS_CLASS)
        if (amsCls != null) {
            // Req 8 AC 3 + AC 4: `getInstalledAccessibilityServiceList` is
            // only added to the hook set when mode == MODE_ALL. Absence of
            // registration is the enforcement mechanism — no post-hoc
            // filtering, no `else` branch that accidentally spoofs.
            val amsNames: Set<String> = buildSet {
                add("getEnabledAccessibilityServiceList")
                add("isTouchExplorationEnabled")
                if (mode == MODE_ALL) add("getInstalledAccessibilityServiceList")
            }
            registerSystemServerHooks(
                cls = amsCls,
                classLoader = cl,
                targetPkg = pkg,
                hookNames = amsNames,
                classLabel = "AMS",
            )
        }

        // --- 2. com.android.server.accessibility.AccessibilityUserState
        //
        // Req 8 AC 7 explicit silent-skip path: the class was introduced in
        // the Android 11 a11y refactor; on API 29 and earlier the FQN
        // resolves to ClassNotFoundError and we must NOT call
        // CrashReportBridge — [probeSystemServerClass] encodes that policy.
        val ausCls = probeSystemServerClass(cl, SYSTEM_SERVER_AUS_CLASS)
        if (ausCls == null) {
            // Explicit per-task-directive return from the sub-installer.
            // AMS hooks (if any) are already in place.
            return
        }

        // Target method names on AUS. Equivalents not covered (if an OEM
        // renamed them) are out of scope — the declaredMethods.filter
        // approach simply produces an empty overload set and logs a single
        // "nothing to hook" line, never crashing the installer.
        val ausNames: Set<String> = setOf(
            "getEnabledServicesLocked",
            "isTouchExplorationEnabledLocked",
        )
        registerSystemServerHooks(
            cls = ausCls,
            classLoader = cl,
            targetPkg = pkg,
            hookNames = ausNames,
            classLabel = "AUS",
        )
    }

    /**
     * Runtime-probe a `system_server` class by fully-qualified name.
     *
     * Mirrors `LockscreenSpoofHook.probeSystemClass` — Req 8 AC 7 classifies
     * a missing [SYSTEM_SERVER_AUS_CLASS] as a silent skip with a single
     * diagnostic line, never a [CrashReportBridge] report. The same policy
     * is applied to [SYSTEM_SERVER_AMS_CLASS]: on stripped OEM builds where
     * the class is absent, there is nothing actionable for the crash
     * reporter and a quiet skip keeps the log signal-to-noise ratio high.
     *
     * @return the resolved [Class] on success, `null` when the class is
     *   absent from the `system_server` classloader.
     */
    private fun probeSystemServerClass(
        classLoader: ClassLoader?,
        fqcn: String,
    ): Class<*>? = try {
        XposedHelpers.findClass(fqcn, classLoader)
    } catch (_: XposedHelpers.ClassNotFoundError) {
        log(
            "system_server class absent, skipping: $fqcn " +
                "(pre-refactor build or OEM strip — Req 8 AC 7)"
        )
        null
    }

    /**
     * Shared installer used by [installForSystemServer] for both
     * [SYSTEM_SERVER_AMS_CLASS] and [SYSTEM_SERVER_AUS_CLASS].
     *
     * Enumerates every declared overload of [hookNames] via
     * `cls.declaredMethods.filter`, then registers each one through
     * [XposedBridge.hookMethod] with a per-overload [HotSwappableHook]
     * wrapper (Req 8 AC 8). This mirrors the pattern in [installForTargetApp]
     * so both installers share one loop shape and failure-isolation
     * contract.
     *
     * The spoofed return value for each callback is resolved lazily at
     * invocation time via [buildSystemSpoofResult] — that keeps the
     * `ParceledListSlice`-versus-`List` branching out of this registration
     * loop and allows the handler body to adapt per Android version / per
     * overload without extra registration-time logic.
     *
     * ### Double-layer exception protection
     *
     * Every `param.result = ...` assignment lives inside an inner
     * try/catch. On failure `param.result` is left untouched and the hook
     * falls through to the native implementation (design.md §10.7 Revision
     * Proposal — swallowing is strictly safer than propagating inside
     * `system_server`).
     *
     * @param cls          resolved [SYSTEM_SERVER_AMS_CLASS] /
     *   [SYSTEM_SERVER_AUS_CLASS] `Class` (already probed); guaranteed
     *   non-null.
     * @param classLoader  `system_server` classloader; used to resolve
     *   `ParceledListSlice` reflectively when a hooked method's return
     *   type demands it.
     * @param targetPkg    loaded-package name (always `"android"` for this
     *   installer); forwarded verbatim to
     *   [CrashReportBridge.reportHookException].
     * @param hookNames    set of method simple names to hook; every
     *   declared overload of each name is registered independently.
     * @param classLabel   short diagnostic tag (`"AMS"` / `"AUS"`) appended
     *   to log lines so operators can distinguish which target class a
     *   line refers to.
     */
    private fun registerSystemServerHooks(
        cls: Class<*>,
        classLoader: ClassLoader?,
        targetPkg: String,
        hookNames: Set<String>,
        classLabel: String,
    ) {
        // Reflection entry — a rare hardened-ART failure surfaces here
        // rather than later inside individual hookMethod calls.
        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name in hookNames }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "A11yHideHook",
                targetMethod = "declaredMethods:${cls.name}",
                targetPackage = targetPkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            log(
                "installForSystemServer[$classLabel]: no matching overloads on " +
                    "${cls.name} names=$hookNames — nothing to hook"
            )
            return
        }

        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String =
                        "A11yHide.system.${method.name}"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // design.md §10.7 double-layer protection: an
                        // unhandled Throwable here can reach the Binder
                        // dispatcher and crash system_server. Swallow
                        // everything; leave `param.result` untouched on
                        // failure so the native value flows through —
                        // strictly safer than propagating.
                        try {
                            val hookedMethod = param.method as? Method
                            val spoof: Any? = if (hookedMethod != null) {
                                buildSystemSpoofResult(hookedMethod, classLoader)
                            } else {
                                null
                            }
                            if (spoof != null) {
                                param.result = spoof
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log(
                                "[$TAG] system-safe callback threw for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}; " +
                                    "falling through to native implementation"
                            )
                        }
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                // Per-overload signature drift — report but continue the
                // remaining overloads (design.md §6.1 error matrix).
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "A11yHideHook",
                    targetMethod = targetMethod,
                    targetPackage = targetPkg,
                )
            } catch (e: Throwable) {
                // Catch-all: isolate the single failed target, keep
                // siblings. system_server module-level isolation.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "A11yHideHook",
                    targetMethod = targetMethod,
                    targetPackage = targetPkg,
                )
            }
        }

        log(
            "installForSystemServer[$classLabel]: registered $registered/" +
                "${overloads.size} overload(s) on ${cls.name}"
        )
    }

    /**
     * Resolve the spoofed return value for a `system_server`-side hook
     * callback, dispatching by method name and adapting to the actual
     * return type.
     *
     * Return-value table:
     *
     * | Method name                             | Spoofed value |
     * |-----------------------------------------|---------------|
     * | `isTouchExplorationEnabled`             | `false`       |
     * | `isTouchExplorationEnabledLocked`       | `false`       |
     * | `getEnabledAccessibilityServiceList`    | see below     |
     * | `getInstalledAccessibilityServiceList`  | see below     |
     * | `getEnabledServicesLocked`              | see below     |
     * | anything else (safety net)              | `null`        |
     *
     * For the three list-returning methods the spoofed value is produced by
     * [emptyCollectionFor], which inspects the reflective return type to
     * pick a correct empty value:
     *
     * - `java.util.List` (AOSP `List<AccessibilityServiceInfo>` signature) →
     *   `emptyList<AccessibilityServiceInfo>()`.
     * - `java.util.Set` (`AccessibilityUserState.getEnabledServicesLocked`
     *   returns `Set<ComponentName>`) → `emptySet<Any>()`.
     * - `java.util.Collection` catch-all → `emptyList<AccessibilityServiceInfo>()`.
     * - `android.content.pm.ParceledListSlice` (AMS IPC wrapper on some
     *   Android versions) → `new ParceledListSlice(emptyList())`
     *   constructed reflectively via [XposedHelpers.newInstance] against
     *   the `system_server` classloader.
     * - any other return type → `null` (skip, fall through to native).
     *
     * Returning `null` signals the callback to **not** touch
     * `param.result` — the safest fallback inside `system_server` since
     * any type mismatch propagates an exception across the Binder boundary.
     *
     * @param method      the hooked [Method]; `method.name` drives
     *   dispatch and `method.returnType` drives the empty-collection
     *   construction.
     * @param classLoader `system_server` classloader used to reflectively
     *   resolve `android.content.pm.ParceledListSlice` when needed.
     * @return the spoofed value to write into `param.result`, or `null`
     *   when the callback should leave `param.result` untouched.
     */
    private fun buildSystemSpoofResult(
        method: Method,
        classLoader: ClassLoader?,
    ): Any? = when (method.name) {
        "isTouchExplorationEnabled",
        "isTouchExplorationEnabledLocked" -> false
        "getEnabledAccessibilityServiceList",
        "getInstalledAccessibilityServiceList",
        "getEnabledServicesLocked" -> emptyCollectionFor(method, classLoader)
        // Safety net — declaredMethods.filter should never yield a name
        // outside the sets we register, but leaving the else branch
        // explicit guards against future edits that add new names.
        else -> null
    }

    /**
     * Build a return-type-compatible empty collection for a `system_server`
     * a11y hook callback.
     *
     * Handles the four return shapes observed across AOSP versions:
     *
     * - `List` → `emptyList<AccessibilityServiceInfo>()` (covered by the
     *   stock AMS `List<AccessibilityServiceInfo>` signature and the
     *   Target_App-side `AccessibilityManager` returns).
     * - `Set` → `emptySet<Any>()` (AUS.getEnabledServicesLocked returns
     *   `Set<ComponentName>` on API 30+).
     * - `Collection` catch-all → `emptyList<AccessibilityServiceInfo>()`
     *   (ArrayList satisfies any generic `Collection` assignment target).
     * - `ParceledListSlice` → reflectively constructed
     *   `new ParceledListSlice(emptyList<AccessibilityServiceInfo>())`. On
     *   some Android versions the AMS Binder stub returns
     *   `ParceledListSlice<AccessibilityServiceInfo>` instead of the raw
     *   `List` — feeding an empty `List` into `param.result` would trigger
     *   a `ClassCastException` on the Binder dispatch path.
     *
     * For any other return type (novel OEM signatures, future AOSP
     * refactors) the method returns `null`, which signals the caller to
     * leave `param.result` untouched — the native value flows through.
     * This is intentionally conservative: inside `system_server`, skipping
     * the spoof on a single overload is strictly safer than risking a
     * runtime type mismatch on the Binder path.
     *
     * @param method      the hooked [Method]; only [Method.returnType] is
     *   inspected.
     * @param classLoader `system_server` classloader used to resolve
     *   `android.content.pm.ParceledListSlice` reflectively.
     * @return an empty value compatible with `method.returnType`, or
     *   `null` when the return type is not one of the four supported
     *   shapes.
     */
    private fun emptyCollectionFor(
        method: Method,
        classLoader: ClassLoader?,
    ): Any? {
        val rt: Class<*> = method.returnType
        return when {
            java.util.List::class.java.isAssignableFrom(rt) ->
                emptyList<AccessibilityServiceInfo>()
            java.util.Set::class.java.isAssignableFrom(rt) ->
                emptySet<Any>()
            rt.name == "android.content.pm.ParceledListSlice" -> {
                // Construct reflectively — ParceledListSlice is @hide on
                // the public SDK but present at runtime in system_server.
                try {
                    XposedHelpers.newInstance(
                        rt,
                        emptyList<AccessibilityServiceInfo>(),
                    )
                } catch (t: Throwable) {
                    // Fall through to native; log once so operators can
                    // spot Android versions whose ParceledListSlice lacks
                    // a `(List)` constructor.
                    log(
                        "failed to construct empty ParceledListSlice for " +
                            "${method.name}: ${t.javaClass.simpleName}: ${t.message}"
                    )
                    null
                }
            }
            java.util.Collection::class.java.isAssignableFrom(rt) ->
                // Any other Collection subtype accepts emptyList() via the
                // AbstractList superclass chain; this is a safety net for
                // exotic OEM signatures and should never be exercised on
                // stock AOSP.
                emptyList<AccessibilityServiceInfo>()
            else -> {
                log(
                    "unsupported return type ${rt.name} for ${method.name}; " +
                        "skipping spoof (fall through to native)"
                )
                null
            }
        }
    }

    // ========================================================================
    // Reflection helpers
    // ========================================================================

    /**
     * Compact parameter signature for log / `CrashReportBridge` diagnostics,
     * e.g. `"(int)"` for `getEnabledAccessibilityServiceList(int)` or
     * `"()"` for `isEnabled()`. Mirrors the helper used by
     * [InstallTimeHook] so crash reports across modules share one format.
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
