package com.tiger.xposed.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.bridge.SimConfigSnapshot
import com.tiger.xposed.bridge.SimConfigSnapshotFactory
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.lang.reflect.Method

// ============================================================================
// MODULE BOUNDARY — tiger-panda-parity spec §3.10 / Req 10 AC 3 + AC 4
// ----------------------------------------------------------------------------
// This module is a **peer** of `SimMaskHook` (client-side `TelephonyManager` /
// `SubscriptionManager`) and `SubscriptionTripleHook` (system-side
// `com.android.internal.telephony.subscription.*`): all three consume the
// shared read-only [SimConfigSnapshot] built by [SimConfigSnapshotFactory.from].
//
// Scope restriction (design.md §3.10 Cross-Process):
//   - `NtnPhone` / `NtnPhoneBase` live in the `com.android.internal.telephony.ntnphone`
//     package. They are system-internal classes loaded by `system_server` and/or
//     `com.android.phone` only — ordinary Target_App processes never see them.
//   - This module therefore only registers when `pkg ∈ {"android", "com.android.phone"}`.
//
// This module MUST NOT hook `android.telephony.TelephonyManager` or
// `android.telephony.SubscriptionManager` — those are SimMaskHook /
// SubscriptionTripleHook territory respectively.
// ============================================================================

/**
 * NtnPhone satellite phone hook (Req 10, tiger-panda-parity spec §3.10).
 *
 * Covers the Android 15-introduced satellite telephony stack classes
 * `com.android.internal.telephony.ntnphone.NtnPhone` and `NtnPhoneBase`,
 * ensuring that `getImei(...)` / `getDeviceId(...)` called via the NTN path
 * return the same spoofed values as Target_App's conventional
 * `TelephonyManager` / `SubscriptionManager` queries (Req 10 AC 4 shared
 * data source).
 *
 * ## Task split (tiger-panda-parity spec §18)
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 18.1 | Skeleton: `object NtnPhoneHook`, `install()` entry guards, per-install snapshot capture |
 * | 18.2 | AC 8-compliant class probing (no method check when all missing), `XposedBridge.log` on empty |
 * | 18.3 | Hook `{getImei, getDeviceId}` overloads with snapshot captured in closure (same-snapshot guarantee, `HotSwappableHook` wrapped) |
 * | 18.4 | `extractSlot(args: Array<Any?>): Int?` helper for per-slot IMEI selection |
 *
 * ## Acceptance Criteria (Req 10, requirements.md §Requirement 10)
 *
 * 1. Runtime probes both classes in [TARGET_CLASSES] —
 *    `com.android.internal.telephony.ntnphone.NtnPhone` and `...NtnPhoneBase`.
 *    (Implementation deferred to Task 18.2.)
 * 2. Hooks are registered for `getImei` and `getDeviceId` including every
 *    reflective overload (e.g. `getImei(int)`, `getDeviceId(int)`); overloads
 *    whose signature does **not** resolve at `hookMethod` time are skipped with
 *    a [com.tiger.xposed.bridge.CrashReportBridge.reportHookException] report
 *    rather than crashing install. (Task 18.3.)
 * 3. Return values are sourced from the per-install [SimConfigSnapshot] built
 *    here in [install]; `getImei` and `getDeviceId` handlers close over the
 *    same immutable snapshot instance (same `snapshotVersion`) so a
 *    `getImei(0)` / `getDeviceId(0)` sequence cannot observe two different
 *    snapshots. (This skeleton establishes the single-`from()` call;
 *    Task 18.3 wires the closures.)
 * 4. Data source is exactly [SimConfigSnapshotFactory] — this module does
 *    **not** read `config.sim` or `config.device` directly, guaranteeing
 *    alignment with `SimMaskHook` and `SubscriptionTripleHook`.
 * 5. Multi-slot profiles: per-slot IMEI resolution via
 *    [SimConfigSnapshot.deviceImeiForSlot] (slot 0 → `device.imei`,
 *    slot 1 → `device.imei2`). (Task 18.3 + 18.4.)
 * 6. When **both** target classes are absent (Android ≤ 14), the module
 *    writes a single debug line via [XposedBridge.log] and aborts silently —
 *    **no** `CrashReportBridge` report, **no** method signature probing
 *    (see AC 8). (Task 18.2.)
 * 7. When a class is present but a specific overload's signature does not
 *    match at `XposedBridge.hookMethod` time, the per-overload failure is
 *    forwarded to `CrashReportBridge.reportHookException`; sibling overloads
 *    and the other method continue to install. Overall module status is
 *    "success with exceptions" — single-method failure does not fail the
 *    module. (Task 18.3.)
 * 8. When **both** classes are absent, NO method signature probing runs —
 *    AC 7's per-overload error path only applies when at least one class is
 *    present. (Task 18.2.)
 * 9. Every hook point is wrapped in
 *    [com.tiger.xposed.util.HotSwappableHook] to preserve the WASM-plugin
 *    hot-replace contract (same as every other Tiger hook module). (Task 18.3.)
 * 10. When `perApp.simEnabled == false`, [install] returns before probing
 *     any class or building a snapshot — honoring the shared `simEnabled`
 *     switch with [SimMaskHook] and [SubscriptionTripleHook]. (Enforced here.)
 * 11. Mounted in `Main.installCategoryHooks` under the `simEnabled` group,
 *     after `SimMaskHook` and `SubscriptionTripleHook` (wiring owned by
 *     Task 19 — `Main.handleLoadPackage`).
 *
 * ## Same-snapshot guarantee (AC 3 / AC 4)
 *
 * Per [SimConfigSnapshot] KDoc: one snapshot is produced per `install()`
 * invocation via `SimConfigSnapshotFactory.from(config, pkg)` (the
 * [snapshotVersion][SimConfigSnapshot.snapshotVersion] counter monotonically
 * increases). Every `XC_MethodHook` registered below captures **that single
 * instance** by Kotlin closure; there is no re-read path. Config hot-swap is
 * handled at the handler level by `HotSwappableHook`, which replaces the
 * whole handler (and therefore its captured snapshot) atomically — a
 * `getImei` / `getDeviceId` call chain cannot observe a mid-flight snapshot
 * swap.
 *
 * ## Cross-process scope
 *
 * `NtnPhone` / `NtnPhoneBase` are system-internal classes not exposed to
 * Target_App ClassLoaders. This module therefore only registers in
 * [ALLOWED_PROCESSES] = `{android, com.android.phone}` (see design.md §3.10
 * Cross-Process). Target_App's `getImei` / `getDeviceId` flows through
 * `TelephonyManager` / `SubscriptionManager` are covered by `SimMaskHook`
 * (client-side) and `SubscriptionTripleHook` (system-side internal backend).
 *
 * ## Error handling matrix (design.md §3.10)
 *
 * | Failure | Handling |
 * |---------|----------|
 * | Both `NtnPhone` classes absent (Android ≤14) | `XposedBridge.log` debug + silent skip, NO CrashReport (AC 6) |
 * | One class present, overload signature mismatch | `CrashReportBridge.reportHookException` + continue siblings (AC 7) |
 * | Both classes absent → attempted signature probing | **Forbidden** by AC 8 |
 * | `snapshot.deviceImeiForSlot(slot) == ""` | `XposedBridge.log` warning + pass-through real value (do NOT spoof empty) |
 *
 * @see com.tiger.xposed.bridge.SimConfigSnapshot shared read-only data contract
 * @see com.tiger.xposed.bridge.SimConfigSnapshotFactory factory used to produce the per-install snapshot
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.simEnabled shared per-app SIM switch
 * @see SimMaskHook client-side `TelephonyManager` / `SubscriptionManager` counterpart
 * @see SubscriptionTripleHook system-side `SubscriptionController` / `SubscriptionManagerService` counterpart
 */
object NtnPhoneHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.NtnPhone"

    /**
     * System process names this module is willing to register into.
     *
     * `android` hosts `system_server`; `com.android.phone` is the telephony
     * process where, on some OEM ROMs, `NtnPhone` instances live. Any other
     * package is short-circuited in [install] (non-system Target_App processes
     * cannot load the `com.android.internal.telephony.ntnphone.*` classes
     * anyway).
     */
    private val ALLOWED_PROCESSES: Set<String> = setOf("android", "com.android.phone")

    /**
     * Runtime-probed class fully-qualified names (Req 10 AC 1).
     *
     * Order is cosmetic — AC 1 requires probing both, AC 6 fires only when
     * **both** are absent, AC 8 forbids any method-level work in that case.
     * The concrete probing is implemented by Task 18.2.
     */
    internal val TARGET_CLASSES: List<String> = listOf(
        "com.android.internal.telephony.ntnphone.NtnPhone",
        "com.android.internal.telephony.ntnphone.NtnPhoneBase",
    )

    /**
     * Method names hooked on every successfully-probed class from
     * [TARGET_CLASSES] (Req 10 AC 2). Every reflective overload resolved from
     * `cls.declaredMethods.filter { it.name in TARGET_METHODS }` is hooked
     * individually — so e.g. both `getImei()` and `getImei(int)` receive
     * their own `HotSwappableHook` when present. Implementation landed by
     * Task 18.3.
     */
    internal val TARGET_METHODS: Set<String> = setOf("getImei", "getDeviceId")

    /**
     * Install the NtnPhone satellite-phone hooks for the given loaded package.
     *
     * **Skeleton scope (Task 18.1)**: this implementation handles only the
     * entry-path guards and the per-install [SimConfigSnapshot] capture —
     * the "same snapshot" anchor that Tasks 18.2/18.3/18.4 build on top of.
     *
     * Execution flow (full form, implemented across 18.1 → 18.4):
     *
     * 1. **[Task 18.1 — done]** Filter by [ALLOWED_PROCESSES]; other packages
     *    return immediately.
     * 2. **[Task 18.1 — done]** Honor per-app `simEnabled == false` (Req 10
     *    AC 10). `null` (no per-app rule) and `true` both fall through.
     * 3. **[Task 18.1 — done]** Build a single [SimConfigSnapshot] via
     *    [SimConfigSnapshotFactory.from] (Req 10 AC 3 / AC 4 — shared with
     *    `SimMaskHook` / `SubscriptionTripleHook` by construction: same
     *    factory, same version counter).
     * 4. **[Task 18.2]** Probe every entry in [TARGET_CLASSES]. When **both**
     *    are missing: `XposedBridge.log` + return, NO `CrashReportBridge`,
     *    NO method-signature probing (Req 10 AC 6 / AC 8).
     * 5. **[Task 18.3]** For every found class, enumerate every overload of
     *    every name in [TARGET_METHODS] via `cls.declaredMethods.filter` and
     *    register one `HotSwappableHook`-wrapped `XposedBridge.hookMethod`
     *    per overload. The `snapshot` built in step 3 is captured by closure
     *    — this is the same-snapshot guarantee's implementation (AC 3).
     *    Per-overload failure routes through
     *    `CrashReportBridge.reportHookException` (AC 7).
     * 6. **[Task 18.4]** `extractSlot(args)` helper picks the first `Int`
     *    from `param.args` (handles both no-arg and `(int slot)` overloads),
     *    falling back to [SimConfigSnapshot.primarySlot] when absent.
     *
     * @param lpparam LSPosed loaded-package handle for the process hosting
     *   the NtnPhone backend (expected `android` or `com.android.phone`;
     *   other packages are filtered out).
     * @param config Active profile payload; its `sim` / `device.imei` /
     *   `device.imei2` arrays and `perAppRules[lpparam.packageName]` drive
     *   snapshot construction.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val pkg = lpparam.packageName

        // Process scope guard (design.md §3.10 Cross-Process):
        // NtnPhone / NtnPhoneBase only load in system_server / com.android.phone;
        // calling install() in any other package is wasted work.
        if (pkg !in ALLOWED_PROCESSES) {
            return
        }

        // Req 10 AC 10: shared `simEnabled` switch with SimMaskHook /
        // SubscriptionTripleHook. `null` (no per-app rule) and `true` both
        // fall through; only an explicit `false` short-circuits installation.
        // The guard runs **before** any class probing or snapshot building,
        // so a disabled app pays zero reflection cost.
        val perApp = config.getPerAppRule(pkg)
        if (perApp?.simEnabled == false) {
            XposedBridge.log(
                "[$TAG] simEnabled=false (per-app), skip install for pkg=$pkg"
            )
            return
        }

        // Req 10 AC 3 / AC 4 anchor — "same snapshot" guarantee.
        //
        // Build ONE SimConfigSnapshot per install() invocation; Tasks 18.2 /
        // 18.3 will close over this exact instance in every registered
        // `XC_MethodHook`. Two method-hook callbacks dispatched in the same
        // invocation chain therefore read the identical immutable
        // `slots` / `imeiBySlot` maps — a `getImei(0)` / `getDeviceId(0)`
        // pair cannot observe two different snapshots.
        //
        // `snapshotVersion` is monotonically assigned by the factory and is
        // useful for log correlation (and for the "same snapshot" property
        // test in Task 18.6).
        val snapshot: SimConfigSnapshot = SimConfigSnapshotFactory.from(config, pkg)

        XposedBridge.log(
            "[$TAG] install prepared for pkg=$pkg " +
                "(snapshotVersion=${snapshot.snapshotVersion} slots=${snapshot.slots.keys} " +
                "primarySlot=${snapshot.primarySlot} imeiSlots=${snapshot.imeiBySlot.keys})"
        )

        // ------------------------------------------------------------------
        // Task 18.2 — AC 8-compliant class probing over [TARGET_CLASSES].
        //
        // Req 10 AC 1 requires probing both `NtnPhone` and `NtnPhoneBase`.
        // Per-class absence is the normal path on Android ≤14 (the classes
        // were introduced in Android 15) and on OEM ROMs that strip the
        // satellite stack — design.md §3.10 classifies class-missing as
        // silent (NO `CrashReportBridge` report). Only when **both** are
        // absent do we escalate to the AC 6 warning-then-abort path.
        //
        // AC 8 is the hard constraint: when `foundClasses.isEmpty()`, this
        // method MUST return **before** any method-signature work — the
        // AC 7 per-overload error path (with `CrashReportBridge`) only
        // applies when at least one class is present. Walking
        // `cls.declaredMethods` on an empty map would do nothing, but
        // preserving the early return here makes AC 8 structurally true
        // (a reviewer can verify "no method probing when all missing" by
        // seeing the `return` statement, rather than by tracing over an
        // empty for-loop).
        //
        // `linkedMapOf` preserves [TARGET_CLASSES] declaration order so the
        // downstream Task-18.3 hook registration iterates `NtnPhone` before
        // `NtnPhoneBase` (cosmetic — AC 1 does not mandate any order; this
        // mirrors SubscriptionTripleHook's `LinkedHashMap` choice).
        // ------------------------------------------------------------------
        val foundClasses: MutableMap<String, Class<*>> = linkedMapOf()
        for (fqn in TARGET_CLASSES) {
            val cls: Class<*> = try {
                XposedHelpers.findClass(fqn, lpparam.classLoader)
            } catch (_: XposedHelpers.ClassNotFoundError) {
                // Per-class absence is normal on Android ≤14 / stripped OEM
                // ROMs. design.md §3.10 + Req 10 AC 6: silent — NO
                // CrashReportBridge report for class-missing. Escalation to
                // the AC 6 warning fires only when the whole loop yields an
                // empty map (handled below).
                XposedBridge.log("[$TAG] class $fqn not present, continuing probe")
                continue
            } catch (_: ClassNotFoundException) {
                // Defence-in-depth: some LSPosed builds surface the plain
                // checked exception rather than the Xposed-native Error.
                // Same handling as ClassNotFoundError above — mirrors
                // SubscriptionTripleHook's dual-catch pattern.
                XposedBridge.log("[$TAG] class $fqn not present (CNFE), continuing probe")
                continue
            }
            foundClasses[fqn] = cls
        }

        // Req 10 AC 6 + AC 8: both classes absent → single warning log and
        // abort the module install. NO `CrashReportBridge` report (class
        // absence is expected on Android ≤14 and is NOT an installation
        // failure per design.md §3.10 error-handling matrix). NO downstream
        // method-signature probing — the hard AC 8 constraint. This early
        // return is what makes AC 7's per-overload error path "only applies
        // when at least one class is present" structurally true: Task 18.3's
        // hook registration code is unreachable with an empty map.
        if (foundClasses.isEmpty()) {
            XposedBridge.log(
                "[$TAG] no NtnPhone class present for pkg=$pkg " +
                    "(Android ≤14 or stripped OEM ROM), skip module " +
                    "(snapshotVersion=${snapshot.snapshotVersion})"
            )
            return
        }

        XposedBridge.log(
            "[$TAG] probed NtnPhone stack for pkg=$pkg — " +
                "${foundClasses.size}/${TARGET_CLASSES.size} present " +
                "(${foundClasses.keys.joinToString(", ") { it.substringAfterLast('.') }}) " +
                "slots=${snapshot.slots.keys} primarySlot=${snapshot.primarySlot} " +
                "imeiSlots=${snapshot.imeiBySlot.keys} " +
                "snapshotVersion=${snapshot.snapshotVersion}"
        )

        // ------------------------------------------------------------------
        // Task 18.3 — per-class, per-method, per-overload hook registration.
        //
        // Req 10 AC 2: every reflective overload resolved from
        // `cls.declaredMethods.filter { it.name in TARGET_METHODS }` is hooked
        // individually so both `getImei()` and `getImei(int)` (when present)
        // receive their own `HotSwappableHook`. Signature mismatches are
        // skipped rather than re-attempted with a guessed shape.
        //
        // Req 10 AC 3 / AC 4 same-snapshot guarantee: every registered handler
        // closes over the single [snapshot] built above. Two callbacks
        // dispatched in the same invocation chain therefore read the exact
        // same immutable `imeiBySlot` map — a `getImei(0)` / `getDeviceId(0)`
        // pair on the same NtnPhone instance cannot observe two different
        // snapshots.
        //
        // Req 10 AC 9: every hook point is wrapped in [HotSwappableHook] for
        // WASM-plugin hot-reload parity with the rest of Tiger's hook modules.
        //
        // Req 10 AC 7: per-overload `NoSuchMethodError` / `Throwable` at the
        // `XposedBridge.hookMethod` call routes through
        // `CrashReportBridge.reportHookException` and the loop continues —
        // sibling overloads, the other method, and the remaining class all
        // still install. Runtime failure inside the handler body is caught
        // there (same strategy) and leaves `param.result` untouched so the
        // real NtnPhone value passes through unchanged.
        // ------------------------------------------------------------------
        for ((fqn, cls) in foundClasses) {
            for (methodName in TARGET_METHODS) {
                val overloads: List<Method> = try {
                    cls.declaredMethods.filter { it.name == methodName }
                } catch (t: Throwable) {
                    // Reflection on private system classes can occasionally
                    // trip ART internals; skip this (class, methodName) pair
                    // but do NOT CrashReport — this is an enumeration failure,
                    // not a signature mismatch at `hookMethod` time.
                    XposedBridge.log(
                        "[$TAG] failed to enumerate $fqn.$methodName overloads: ${t.message}"
                    )
                    continue
                }
                if (overloads.isEmpty()) {
                    // Method name absent on this class — normal when e.g.
                    // `NtnPhoneBase` only declares one of the two names.
                    // NOT a CrashReport: the AC 7 escalation covers
                    // `hookMethod()` failures on a resolved Method, not the
                    // "method name not declared" path.
                    continue
                }
                for (method in overloads) {
                    registerOverloadHook(
                        pkg = pkg,
                        fqn = fqn,
                        cls = cls,
                        method = method,
                        methodName = methodName,
                        snapshot = snapshot,
                    )
                }
            }
        }
    }

    // ========================================================================
    // Task 18.3 — per-overload hook registration
    // ========================================================================

    /**
     * Register a single overload with a [HotSwappableHook] wrapper (Req 10 AC 9).
     *
     * The handler's `afterHookedMethod` closes over [snapshot] — this is the
     * implementation of Req 10 AC 3's "same snapshot" guarantee: every
     * registered handler reads the identical `SimConfigSnapshot` instance,
     * so a `getImei(slot)` / `getDeviceId(slot)` sequence cannot observe
     * two different snapshots.
     *
     * Error routing (Req 10 AC 7 + cross-cutting constraints 4/5):
     *
     * - `NoSuchMethodError` from [XposedBridge.hookMethod] — signature
     *   mismatch at the Xposed level; forwarded to
     *   [CrashReportBridge.reportHookException]; sibling overloads /
     *   other method / the remaining class continue to install.
     * - Any other `Throwable` from `hookMethod` — identical handling per
     *   AC 7's "individual failure is forwarded" wording.
     * - Runtime failure inside the handler body (anything thrown while
     *   computing the spoofed value) is caught in-handler, routed to
     *   `CrashReportBridge`, and leaves `param.result` untouched — the
     *   real NtnPhone value passes through, which is the safer fallback
     *   than an exception propagating into system_server.
     *
     * Empty-IMEI pass-through (design.md §3.10 error-handling matrix):
     * when `snapshot.deviceImeiForSlot(slot).isEmpty()` (no IMEI configured
     * for that slot and no primary-slot fallback), log a warning and leave
     * `param.result` untouched rather than clobbering the real value with
     * an empty string — which would defeat the spoof and also differ from
     * Android's null-as-no-value convention for telephony APIs.
     */
    private fun registerOverloadHook(
        pkg: String,
        fqn: String,
        cls: Class<*>,
        method: Method,
        methodName: String,
        snapshot: SimConfigSnapshot,
    ) {
        val targetMethod = "${fqn}.${methodName}${method.parameterSignature()}"
        try {
            val hook = HotSwappableHook(object : HookHandler() {
                override val handlerName: String = "NtnPhone.${cls.simpleName}.$methodName"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    try {
                        // Req 10 AC 5 per-slot IMEI resolution.
                        //
                        // [extractSlot] (Task 18.4) picks the first `Int`
                        // from `param.args` — covers both the no-arg
                        // `getImei()` / `getDeviceId()` overloads (returns
                        // `null` → fall back to `snapshot.primarySlot`) and
                        // the `getImei(int)` / `getDeviceId(int)` slot-arg
                        // overloads (returns the declared slot).
                        val slot: Int =
                            extractSlot(param.args) ?: snapshot.primarySlot

                        // Req 10 AC 4 shared data source — never read
                        // `config.sim` / `config.device` directly here.
                        val imei: String = snapshot.deviceImeiForSlot(slot)

                        if (imei.isEmpty()) {
                            // design.md §3.10 error-handling matrix:
                            // empty-IMEI → pass through the real value.
                            // Assigning "" would shadow the real IMEI with
                            // an empty string, which is worse than a
                            // best-effort pass-through (callers that
                            // check `imei.isNullOrEmpty()` would then
                            // treat the SIM as missing).
                            XposedBridge.log(
                                "[$TAG] empty IMEI for slot=$slot pkg=$pkg " +
                                    "($targetMethod), passthrough " +
                                    "(snapshotVersion=${snapshot.snapshotVersion})"
                            )
                            return
                        }

                        param.result = imei
                    } catch (t: Throwable) {
                        // Runtime spoof failure inside the handler — keep
                        // the real return value (safer than a half-built
                        // spoof), log locally, and forward to the bridge.
                        XposedBridge.log(
                            "[$TAG] handler failed for $targetMethod: " +
                                "${t.javaClass.simpleName}: ${t.message}"
                        )
                        CrashReportBridge.reportHookException(
                            t,
                            hookClass = "NtnPhoneHook",
                            targetMethod = targetMethod,
                            targetPackage = pkg,
                        )
                    }
                }
            })
            XposedBridge.hookMethod(method, hook)
        } catch (e: NoSuchMethodError) {
            // Req 10 AC 7 — per-overload signature mismatch at `hookMethod`
            // time: report and continue with the remaining overloads /
            // methods / classes. Do NOT rethrow to install().
            CrashReportBridge.reportHookException(
                e,
                hookClass = "NtnPhoneHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        } catch (e: Throwable) {
            // Req 10 AC 7 + cross-cutting constraint 5 — isolate any other
            // `hookMethod()` failure so one broken overload does not
            // cascade through the module. Mirrors SubscriptionTripleHook's
            // dual-catch pattern.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "NtnPhoneHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        }
    }

    /**
     * Extract the slot index from a hooked method's argument array (Task 18.4,
     * Req 10 AC 5).
     *
     * Picks the **first** element that `is Int` and returns it as-is.
     * Designed for the two NtnPhone overload shapes covered by Req 10 AC 2:
     *
     * | Overload                | `args`          | Return |
     * |-------------------------|-----------------|--------|
     * | `getImei()`             | `[]`            | `null` |
     * | `getDeviceId()`         | `[]`            | `null` |
     * | `getImei(int slot)`     | `[slot]`        | `slot` |
     * | `getDeviceId(int slot)` | `[slot]`        | `slot` |
     *
     * A `null` return signals "no slot argument provided"; the caller is
     * responsible for substituting [SimConfigSnapshot.primarySlot]. This
     * split keeps the helper pure and the closure over `snapshot` explicit
     * at the call site.
     *
     * Note: Kotlin's `Int` auto-unboxes reflective `java.lang.Integer`
     * arguments delivered by `XC_MethodHook.MethodHookParam.args`, so the
     * `is Int` check matches both primitive-int and boxed-int overloads
     * without needing a separate `Integer` branch.
     */
    private fun extractSlot(args: Array<Any?>): Int? =
        args.firstOrNull { it is Int } as? Int

    /**
     * Compact parameter signature for log / [CrashReportBridge] diagnostics,
     * e.g. `"()"` for `getImei()` or `"(int)"` for `getImei(int)`. Matches
     * [SubscriptionTripleHook]'s helper of the same name so cross-module
     * diagnostic output stays consistent.
     */
    private fun Method.parameterSignature(): String {
        if (parameterTypes.isEmpty()) return "()"
        return parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }
    }
}
