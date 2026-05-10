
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
import java.lang.reflect.Field
import java.lang.reflect.Method

// ============================================================================
// MODULE BOUNDARY ASSERTION — tiger-panda-parity spec Task 6.4 (Req 3 AC 9)
// ----------------------------------------------------------------------------
// This module MUST NOT hook `android.telephony.SubscriptionManager` — the
// client-side `SubscriptionManager` proxy is the sole responsibility of the
// existing `SimMaskHook`. This module owns only the internal system-side
// backends (`com.android.internal.telephony.*` classes enumerated in
// [SubscriptionTripleHook.TARGET_CLASSES]).
//
// Forbidden patterns (enforced via grep in CI / review):
//   - findClass("android.telephony.SubscriptionManager" ...
//   - findAndHookMethod(... "android.telephony.SubscriptionManager" ...
//
// Allowed exception: `android.telephony.SubscriptionInfo` — a DATA class
// (not the manager proxy) used to FABRICATE return values for
// `getActiveSubscriptionInfoList()` on the internal backends. See
// `buildSubscriptionInfo` below.
//
// If you are adding a new hook point here, verify your target class FQN
// starts with `com.android.internal.telephony.` (system-side) and NOT with
// `android.telephony.SubscriptionManager` (client-side). When in doubt,
// route the hook through SimMaskHook instead.
// ============================================================================

/**
 * SubscriptionManager three-layer compatibility Hook (Req 3, tiger-panda-parity spec).
 *
 * Covers the system-side `SubscriptionManager` backend that — depending on the
 * Android version / OEM ROM — is implemented by one of three classes:
 *
 * - `com.android.internal.telephony.subscription.SubscriptionManagerService` (Android 13+)
 * - `com.android.internal.telephony.ISubscriptionManagerServiceWrapper`    (Android 14+ AIDL wrapper)
 * - `com.android.internal.telephony.SubscriptionController`                 (Android 11–12)
 *
 * All three classes live inside the `system_server` process and — on some OEM
 * ROMs — also inside `com.android.phone`. Non-system Target_App processes never
 * load these internal classes, so this hook deliberately **only** registers
 * when running in one of those two system processes; every other package name
 * is a no-op.
 *
 * ## Task split (tiger-panda-parity spec §6)
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 6.1  | skeleton + [TARGET_CLASSES] / [HOOK_METHODS] constants + entry guards |
 * | 6.2  | Unconditional three-layer class probing + `XposedHelpers.findClass` orchestration |
 * | 6.3  | Hook the 11 methods on every found layer (overload-aware, `HotSwappableHook` wrapped) |
 * | 6.4  | Module-boundary assertion (no client-side `android.telephony.SubscriptionManager` hook) |
 *
 * ## Acceptance Criteria (Req 3, requirements.md §Requirement 3)
 *
 * 1. Runtime probes the three classes in the order defined by [TARGET_CLASSES]
 *    (latest backend first, oldest last).
 * 2. Probing is **unconditional** — all three lookups run on every device,
 *    even on versions where only one class is expected to exist.
 * 3. For every class that is present, hooks are registered for all 11 method
 *    names listed in [HOOK_METHODS]; upper-layer coverage does **not** short
 *    circuit lower layers. Every reflective overload (`cls.declaredMethods.filter`)
 *    is hooked individually.
 * 4. Return values are sourced from the per-package [SimConfigSnapshot] built
 *    in [install] so the hook stays in lock-step with the existing
 *    `SimMaskHook` / forthcoming `NtnPhoneHook` views of the SIM state.
 * 5. Dual-SIM profiles yield distinct `SubscriptionInfo` / `subId` /
 *    `phoneId` / `slotIndex` values per slot.
 * 6. When **all three** classes are absent, the hook logs a warning via
 *    `XposedBridge.log` and skips installation — no `CrashReportBridge`
 *    report is emitted for that case.
 * 7. If a class is present but a specific method signature does not match
 *    (or `XposedBridge.hookMethod` throws), the individual failure is
 *    forwarded to `CrashReportBridge.reportHookException` while the
 *    remaining overloads and methods on that class continue to install.
 * 8. Every hook point is wrapped in `HotSwappableHook` to preserve the
 *    WASM-plugin hot-replace contract.
 * 9. This module **never** hooks the client-side
 *    `android.telephony.SubscriptionManager` proxy — that surface is owned
 *    by the existing `SimMaskHook` (enforced by construction: every
 *    `findClass` call in this file targets `com.android.internal.telephony.*`
 *    only; the `getSubscriptionInfo` fabrication uses
 *    `android.telephony.SubscriptionInfo`, which is a DATA class, **not**
 *    the `SubscriptionManager` proxy).
 * 10. When per-app `simEnabled == false` this module returns before probing
 *     any class (honoring the shared `simEnabled` switch with `SimMaskHook`
 *     and `NtnPhoneHook`).
 *
 * ## Return-value mapping (Task 6.3)
 *
 * | Method                                  | Spoofed value                                           |
 * |-----------------------------------------|---------------------------------------------------------|
 * | `getActiveSubscriptionInfoList()`       | `List<SubscriptionInfo>` — one entry per [SimConfigSnapshot.slots] |
 * | `getActiveSubInfoCount()`               | `snapshot.slots.size`                                   |
 * | `getDefaultDataSubId()`                 | `primarySlot + 1`                                       |
 * | `getDefaultVoiceSubId()`                | `primarySlot + 1`                                       |
 * | `getDefaultSmsSubId()`                  | `primarySlot + 1`                                       |
 * | `getSubId(slotIndex)`                   | `IntArray { slotIndex + 1 }`                            |
 * | `getSlotIndex(subId)`                   | `subId - 1` if in slots, else 0                         |
 * | `getPhoneId(subId)`                     | `subId - 1` if in slots, else 0                         |
 * | `isActiveSubId(subId)`                  | `(subId - 1) in slots.keys`                             |
 * | `getSimStateForSlotIndex(slotIndex)`    | `slots[slotIndex]?.simState ?: 5 (READY)`               |
 * | `getSimCountryIso(subId)`               | `slots[subId - 1]?.countryIso ?: ""`                    |
 *
 * The `subId = slotIndex + 1` mapping matches Android's default AOSP convention
 * (`SubscriptionManager.DEFAULT_SUBSCRIPTION_ID = -1`; real subIds are 1, 2, ...)
 * and also matches what [SimMaskHook] emits via `android.telephony.SubscriptionInfo.mId`
 * (populated from `config.slot`, then the real Android layer returns `mId + 1`).
 * [ConfigBridge.SimMaskConfig] does not carry an explicit `subId` field, so we
 * derive it deterministically from `slot` — the same derivation is used both
 * in [computeReturnValue] and in the inverse lookup helpers.
 *
 * ## Thread Safety
 *
 * One [SimConfigSnapshot] instance is built per [install] invocation and
 * closed over by every `XC_MethodHook` registered on its behalf. The
 * snapshot is immutable, so per-hook reads are safe; subsequent profile
 * changes are propagated by `HotSwappableHook` swapping the whole handler
 * atomically.
 *
 * @see com.tiger.xposed.bridge.SimConfigSnapshot shared read-only data contract
 * @see com.tiger.xposed.bridge.SimConfigSnapshotFactory factory used to produce the per-install snapshot
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.simEnabled shared per-app SIM switch
 * @see SimMaskHook client-side counterpart that owns `android.telephony.SubscriptionManager`
 */
object SubscriptionTripleHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.SubTriple"

    /**
     * System process names this module is willing to register into.
     *
     * `android` is the `system_server` process host; `com.android.phone` is the
     * telephony process that hosts `SubscriptionManager*` on some OEM ROMs.
     */
    private val ALLOWED_PROCESSES: Set<String> = setOf("android", "com.android.phone")

    /**
     * Runtime-probed class fully-qualified names, **in the order mandated by
     * Req 3 AC 1**: newest backend first (`SubscriptionManagerService`), AIDL
     * wrapper second (`ISubscriptionManagerServiceWrapper`), legacy backend
     * last (`SubscriptionController`).
     *
     * Req 3 AC 2 requires that all three be attempted unconditionally — the
     * ordering above is purely for diagnostic clarity (the earlier-tried
     * classes are the more-likely hits on modern Android versions).
     */
    internal val TARGET_CLASSES: List<String> = listOf(
        "com.android.internal.telephony.subscription.SubscriptionManagerService",
        "com.android.internal.telephony.ISubscriptionManagerServiceWrapper",
        "com.android.internal.telephony.SubscriptionController",
    )

    /**
     * Method names that are hooked on every successfully-probed class from
     * [TARGET_CLASSES] (Req 3 AC 3). Exactly 11 entries, mirroring the Panda
     * reference implementation documented in `design.md` §3.3.
     *
     * Every reflective overload resolved from `cls.declaredMethods.filter { it.name == name }`
     * is hooked individually — so e.g. both `getSubId()` and `getSubId(int)`
     * receive their own `HotSwappableHook` (Req 3 AC 3).
     */
    internal val HOOK_METHODS: List<String> = listOf(
        "getActiveSubscriptionInfoList",
        "getActiveSubInfoCount",
        "getDefaultDataSubId",
        "getDefaultVoiceSubId",
        "getDefaultSmsSubId",
        "getSubId",
        "getSlotIndex",
        "getPhoneId",
        "isActiveSubId",
        "getSimStateForSlotIndex",
        "getSimCountryIso",
    )

    /**
     * Install the three-layer SubscriptionManager hooks for the given loaded
     * package. See class-level KDoc for the full Acceptance Criteria matrix.
     *
     * Execution flow:
     *
     * 1. Filter by [ALLOWED_PROCESSES]; other packages return immediately.
     * 2. Honor per-app `simEnabled == false` (Req 3 AC 10).
     * 3. Build a single [SimConfigSnapshot] via [SimConfigSnapshotFactory.from]
     *    (shared with `SimMaskHook`/`NtnPhoneHook` by construction — same
     *    factory, same version counter).
     * 4. **Task 6.2** — unconditionally probe every entry in [TARGET_CLASSES].
     *    `ClassNotFoundException` (wrapped in `XposedHelpers.ClassNotFoundError`)
     *    is per-class silent; only when **all three** are absent do we emit a
     *    single warning and abort (Req 3 AC 6). No `CrashReportBridge` report
     *    for that path.
     * 5. **Task 6.3** — for every found class, enumerate every overload of
     *    every name in [HOOK_METHODS] via `cls.declaredMethods.filter` and
     *    register one `HotSwappableHook`-wrapped `XposedBridge.hookMethod`
     *    per overload. Per-overload `NoSuchMethodError` / generic `Throwable`
     *    routes through `CrashReportBridge.reportHookException` while the
     *    remaining overloads continue (Req 3 AC 7).
     *
     * @param lpparam LSPosed loaded-package handle for the process hosting
     *   the SubscriptionManager backend (expected `android` or
     *   `com.android.phone`).
     * @param config Active profile payload; its `sim` array and
     *   `perAppRules[lpparam.packageName]` drive snapshot construction.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val pkg = lpparam.packageName

        // Process scope guard: only install into system_server / com.android.phone.
        // Other packages (notably Target_Apps) do not load the internal
        // com.android.internal.telephony.* classes, so hooking there is pointless.
        if (pkg !in ALLOWED_PROCESSES) {
            return
        }

        // Req 3 AC 10: shared `simEnabled` switch with SimMaskHook / NtnPhoneHook.
        // `null` (no per-app rule) and `true` both fall through; only an
        // explicit `false` short-circuits installation for this package.
        val perApp = config.getPerAppRule(pkg)
        if (perApp?.simEnabled == false) {
            XposedBridge.log(
                "[$TAG] simEnabled=false (per-app), skip install for pkg=$pkg"
            )
            return
        }

        // Build the per-install SimConfigSnapshot once; every hook registered
        // below closes over this immutable instance (Req 10 AC 3 "same snapshot"
        // guarantee, shared across Req 3 / Req 10 modules).
        val snapshot: SimConfigSnapshot = SimConfigSnapshotFactory.from(config, pkg)
        if (snapshot.slots.isEmpty()) {
            XposedBridge.log(
                "[$TAG] SimConfigSnapshot has no slots, skip install for pkg=$pkg " +
                    "(snapshotVersion=${snapshot.snapshotVersion})"
            )
            return
        }

        // ------------------------------------------------------------------
        // Task 6.2 — unconditional three-layer class probing.
        //
        // Req 3 AC 2 requires every entry in TARGET_CLASSES be probed on
        // every device, regardless of SDK level. A single-class hit is the
        // typical case: Android 11-12 ships SubscriptionController, Android
        // 13+ ships SubscriptionManagerService, Android 14+ additionally
        // exposes the AIDL wrapper. OEM forks occasionally retain legacy
        // classes on newer ROMs or backport new ones to older ones — gating
        // the probe on Build.VERSION.SDK_INT would silently miss those.
        //
        // `LinkedHashMap` preserves TARGET_CLASSES declaration order so the
        // downstream Task-6.3 registration iterates newest-first.
        // ------------------------------------------------------------------
        val foundClasses: MutableMap<String, Class<*>> = LinkedHashMap()
        for (fqn in TARGET_CLASSES) {
            val cls: Class<*> = try {
                XposedHelpers.findClass(fqn, lpparam.classLoader)
            } catch (_: XposedHelpers.ClassNotFoundError) {
                // Per-class absence is the normal path on any given Android
                // version — design.md §6.1 classifies class-missing as silent.
                // Req 3 AC 6 escalates only when *all three* are missing.
                XposedBridge.log("[$TAG] class $fqn not present, continuing probe")
                continue
            } catch (_: ClassNotFoundException) {
                // Defence-in-depth: some LSPosed builds surface the plain
                // checked exception rather than the Xposed-native Error.
                XposedBridge.log("[$TAG] class $fqn not present (CNFE), continuing probe")
                continue
            }
            foundClasses[fqn] = cls
        }

        // Req 3 AC 6: all-three-missing → single warning + abort, NO
        // CrashReportBridge report. This path is extremely unlikely on stock
        // AOSP (at least one backend is always present on Android 11-15) but
        // logging keeps OEM-fork outliers discoverable.
        if (foundClasses.isEmpty()) {
            XposedBridge.log(
                "[$TAG] all 3 SubscriptionManager backends missing for pkg=$pkg, " +
                    "skip module (snapshotVersion=${snapshot.snapshotVersion})"
            )
            return
        }

        XposedBridge.log(
            "[$TAG] probed backends for pkg=$pkg — " +
                "${foundClasses.size}/${TARGET_CLASSES.size} present " +
                "(${foundClasses.keys.joinToString(", ") { it.substringAfterLast('.') }}) " +
                "slots=${snapshot.slots.keys} primarySlot=${snapshot.primarySlot} " +
                "snapshotVersion=${snapshot.snapshotVersion}"
        )

        // Resolve `android.telephony.SubscriptionInfo` once; used by
        // getActiveSubscriptionInfoList to fabricate per-slot instances.
        // Absence is non-fatal — the affected method falls back to leaving
        // param.result untouched (see computeReturnValue).
        val subInfoClass: Class<*>? = try {
            XposedHelpers.findClass("android.telephony.SubscriptionInfo", lpparam.classLoader)
        } catch (_: XposedHelpers.ClassNotFoundError) {
            XposedBridge.log(
                "[$TAG] android.telephony.SubscriptionInfo not resolvable; " +
                    "getActiveSubscriptionInfoList will pass through real values"
            )
            null
        } catch (_: ClassNotFoundException) {
            null
        }

        // ------------------------------------------------------------------
        // Task 6.3 — per-class, per-method, per-overload hook registration.
        // ------------------------------------------------------------------
        for ((fqn, cls) in foundClasses) {
            for (methodName in HOOK_METHODS) {
                val overloads: List<Method> = try {
                    cls.declaredMethods.filter { it.name == methodName }
                } catch (t: Throwable) {
                    // Reflection on private system classes can occasionally
                    // trip ART internals; skip this (class, methodName) pair
                    // but do NOT CrashReport — this is an enumeration failure,
                    // not a signature mismatch.
                    XposedBridge.log(
                        "[$TAG] failed to enumerate $fqn.$methodName overloads: ${t.message}"
                    )
                    continue
                }
                if (overloads.isEmpty()) {
                    // Every legitimate backend exposes all 11 methods in some
                    // form; a missing method name is an Android-version quirk
                    // worth a diagnostic but **not** a CrashReport (the
                    // acceptance criteria escalate only when hookMethod() itself
                    // fails on a resolved overload).
                    continue
                }
                for (method in overloads) {
                    registerOverloadHook(
                        pkg = pkg,
                        cls = cls,
                        fqn = fqn,
                        method = method,
                        methodName = methodName,
                        snapshot = snapshot,
                        subInfoClass = subInfoClass,
                    )
                }
            }
        }
    }

    // ========================================================================
    // Task 6.3 — hook registration
    // ========================================================================

    /**
     * Register a single overload with a `HotSwappableHook` wrapper (Req 3 AC 8).
     *
     * The hook computes its return value in `afterHookedMethod` from the
     * closed-over [snapshot] and the live `param.args` / `param.result`.
     *
     * Error routing (Req 3 AC 7 + cross-cutting constraint 4/5):
     *
     * - `NoSuchMethodError` from `XposedBridge.hookMethod` — signature match
     *   failed at the Xposed level; forwarded to
     *   [CrashReportBridge.reportHookException]; sibling overloads continue.
     * - Any other `Throwable` from `hookMethod` — treated identically to the
     *   above per Req 3 AC 7 "individual failure is forwarded".
     * - Runtime failure inside the handler (e.g. `SubscriptionInfo`
     *   construction throws) is caught in the handler body and routes to
     *   `CrashReportBridge.reportHookException` while leaving `param.result`
     *   untouched — the real system value passes through unchanged, which
     *   is the safer fallback than a half-built spoofed value.
     */
    private fun registerOverloadHook(
        pkg: String,
        cls: Class<*>,
        fqn: String,
        method: Method,
        methodName: String,
        snapshot: SimConfigSnapshot,
        subInfoClass: Class<*>?,
    ) {
        val targetMethod = "${fqn}.${methodName}${method.parameterSignature()}"
        try {
            val hook = HotSwappableHook(object : HookHandler() {
                override val handlerName: String = "SubTriple.${cls.simpleName}.$methodName"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    try {
                        val spoofed = computeReturnValue(methodName, param, snapshot, subInfoClass)
                        if (spoofed != SKIP_RESULT) {
                            param.result = spoofed
                        }
                    } catch (t: Throwable) {
                        // Runtime spoof failure — keep the real return value
                        // (safer than half-fabricated spoof) and report.
                        XposedBridge.log(
                            "[$TAG] spoof failed for $targetMethod: ${t.javaClass.simpleName}: ${t.message}"
                        )
                        CrashReportBridge.reportHookException(
                            t,
                            hookClass = "SubscriptionTripleHook",
                            targetMethod = targetMethod,
                            targetPackage = pkg,
                        )
                    }
                }
            })
            XposedBridge.hookMethod(method, hook)
        } catch (e: NoSuchMethodError) {
            // Req 3 AC 7 — per-overload signature mismatch: report and continue
            // with the remaining overloads / methods / classes.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SubscriptionTripleHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        } catch (e: Throwable) {
            // Req 3 AC 7 + cross-cutting 5 — isolate hookMethod() failures
            // so one broken overload does not cascade through the module.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "SubscriptionTripleHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        }
    }

    /**
     * Sentinel returned by [computeReturnValue] when the method is known to
     * us but runtime conditions (e.g. missing `SubscriptionInfo` class) make
     * spoofing impossible. The caller then leaves `param.result` untouched,
     * which passes the real system value through unchanged — the safest
     * fallback for a system-service method (Req 3 AC 7 "runtime construction
     * failure → leave param.result unchanged").
     *
     * We use a singleton `Any()` instead of `null` because `null` is a valid
     * spoofed value for some return types (e.g. a method returning `String?`).
     */
    private val SKIP_RESULT: Any = Any()

    /**
     * Compute the spoofed return value for [methodName] from the closed-over
     * [snapshot] and the live `param.args`.
     *
     * Returns [SKIP_RESULT] to indicate "no spoof, pass through real result".
     * Any other value (including `null`) is assigned verbatim to
     * `param.result`.
     *
     * See the class-level "Return-value mapping" table for the exact per-method
     * contract. Methods not in [HOOK_METHODS] fall through to [SKIP_RESULT];
     * this is defensive — in practice the caller only invokes this function
     * with `methodName ∈ HOOK_METHODS`.
     */
    private fun computeReturnValue(
        methodName: String,
        param: XC_MethodHook.MethodHookParam,
        snapshot: SimConfigSnapshot,
        subInfoClass: Class<*>?,
    ): Any? {
        return when (methodName) {
            "getActiveSubscriptionInfoList" -> {
                // Req 3 AC 5 (per-slot distinctness): one SubscriptionInfo
                // per slot in declaration order (slot 0 then slot 1 ...).
                val list = buildSubscriptionInfoList(snapshot, subInfoClass)
                list ?: SKIP_RESULT
            }
            "getActiveSubInfoCount" -> snapshot.slots.size
            "getDefaultDataSubId",
            "getDefaultVoiceSubId",
            "getDefaultSmsSubId" -> defaultSubId(snapshot)
            "getSubId" -> {
                // Overloads: getSubId() / getSubId(int slotIndex)
                val slotIndex = (param.args.getOrNull(0) as? Int) ?: snapshot.primarySlot
                intArrayOf(subIdForSlot(slotIndex))
            }
            "getSlotIndex" -> {
                val subId = (param.args.getOrNull(0) as? Int) ?: return 0
                slotForSubId(snapshot, subId) ?: 0
            }
            "getPhoneId" -> {
                val subId = (param.args.getOrNull(0) as? Int) ?: return 0
                slotForSubId(snapshot, subId) ?: 0
            }
            "isActiveSubId" -> {
                val subId = (param.args.getOrNull(0) as? Int) ?: return false
                slotForSubId(snapshot, subId) != null
            }
            "getSimStateForSlotIndex" -> {
                val slotIndex = (param.args.getOrNull(0) as? Int) ?: snapshot.primarySlot
                // 5 == SIM_STATE_READY — sane default for an unknown slot
                // that is still requested (matches the SimMaskConfig default).
                snapshot.forSlot(slotIndex)?.simState ?: 5
            }
            "getSimCountryIso" -> {
                // Overloads: getSimCountryIso() / getSimCountryIso(int subId)
                val subIdArg = param.args.getOrNull(0) as? Int
                val slotIndex = if (subIdArg != null) {
                    slotForSubId(snapshot, subIdArg) ?: snapshot.primarySlot
                } else {
                    snapshot.primarySlot
                }
                snapshot.forSlot(slotIndex)?.countryIso ?: ""
            }
            else -> SKIP_RESULT
        }
    }

    // ========================================================================
    // Snapshot ↔ subId derivation helpers
    //
    // [ConfigBridge.SimMaskConfig] does not carry an explicit subId field;
    // we derive it as `slotIndex + 1` to match AOSP's default convention
    // (`SubscriptionManager.INVALID_SUBSCRIPTION_ID = -1`; real subIds start
    // at 1). This is the same derivation that [SimMaskHook] implicitly
    // emits via `android.telephony.SubscriptionInfo.mId` (populated from
    // `config.slot`).
    // ========================================================================

    /** Derive a subId from a slot index; always `slotIndex + 1`. */
    private fun subIdForSlot(slotIndex: Int): Int = slotIndex + 1

    /** Default subId == subId for [SimConfigSnapshot.primarySlot]. */
    private fun defaultSubId(snapshot: SimConfigSnapshot): Int = subIdForSlot(snapshot.primarySlot)

    /**
     * Reverse lookup: given a subId, return the matching slot index (the
     * `snapshot.slots` key whose derived subId equals [subId]), or `null`
     * when no slot matches. Callers default to `0` / `false` / primarySlot
     * as appropriate for the calling method.
     */
    private fun slotForSubId(snapshot: SimConfigSnapshot, subId: Int): Int? {
        val candidate = subId - 1
        return if (candidate in snapshot.slots.keys) candidate else null
    }

    // ========================================================================
    // SubscriptionInfo reflection construction
    //
    // System-layer `SubscriptionManager` backends return `List<SubscriptionInfo>`
    // directly (not `android.telephony.SubscriptionManager`'s proxy view). We
    // fabricate one per slot using the same strategy as `SimMaskHook`:
    //
    // 1. API 33+ path — `android.telephony.SubscriptionInfo$Builder` (public,
    //    stable, preferred).
    // 2. Fallback — pick the widest declared constructor on `SubscriptionInfo`,
    //    pass defaults, then use reflection to patch the interesting fields
    //    (`mId`, `mSimSlotIndex`, `mCarrierName`, `mIccId`, `mCountryIso`,
    //    `mNumber`, `mMcc*` / `mMnc*`).
    //
    // These helpers are deliberately module-local rather than reusing
    // SimMaskHook's private methods — design.md §3.1 module-level isolation
    // requires each hook module to own its data-fabrication path so a
    // client-side hook refactor cannot break the system-side hook.
    // ========================================================================

    private fun buildSubscriptionInfoList(
        snapshot: SimConfigSnapshot,
        subInfoClass: Class<*>?,
    ): List<Any>? {
        if (subInfoClass == null) return null
        val list = mutableListOf<Any>()
        // Iterate slots in key order (slot 0 then slot 1 ...) so dual-SIM
        // callers see a deterministic ordering — matches Android's own
        // "slot-order" contract for getActiveSubscriptionInfoList().
        for (slot in snapshot.slots.keys.sorted()) {
            val simConfig = snapshot.slots[slot] ?: continue
            val info = buildSubscriptionInfo(subInfoClass, simConfig) ?: continue
            list.add(info)
        }
        return if (list.isEmpty()) null else list
    }

    private fun buildSubscriptionInfo(
        subInfoClass: Class<*>,
        config: ConfigBridge.SimMaskConfig,
    ): Any? {
        return try {
            val builderClass: Class<*>? = try {
                // Prefer SubscriptionInfo's OWN classloader so we do not
                // accidentally resolve an unrelated Builder from the system
                // loader when running in a non-system process.
                Class.forName(
                    "android.telephony.SubscriptionInfo\$Builder",
                    true,
                    subInfoClass.classLoader,
                )
            } catch (_: ClassNotFoundException) {
                null
            }
            val built = if (builderClass != null) buildViaBuilder(builderClass, config) else null
            built ?: buildViaReflection(subInfoClass, config)
        } catch (t: Throwable) {
            XposedBridge.log(
                "[$TAG] buildSubscriptionInfo failed for slot ${config.slot}: ${t.message}"
            )
            null
        }
    }

    private fun buildViaBuilder(builderClass: Class<*>, config: ConfigBridge.SimMaskConfig): Any? {
        return try {
            val builder = builderClass.getDeclaredConstructor().apply {
                isAccessible = true
            }.newInstance()
            trySetBuilderInt(builder, "setId", subIdForSlot(config.slot))
            trySetBuilderInt(builder, "setSimSlotIndex", config.slot)
            if (config.operatorName.isNotEmpty()) {
                trySetBuilderStr(builder, "setCarrierName", config.operatorName)
                trySetBuilderStr(builder, "setDisplayName", config.operatorName)
            }
            if (config.operatorCode.length >= 5) {
                trySetBuilderStr(builder, "setMcc", config.operatorCode.substring(0, 3))
                trySetBuilderStr(builder, "setMnc", config.operatorCode.substring(3))
            }
            if (config.simSerial.isNotEmpty()) {
                trySetBuilderStr(builder, "setIccId", config.simSerial)
            }
            if (config.countryIso.isNotEmpty()) {
                trySetBuilderStr(builder, "setCountryIso", config.countryIso)
            }
            if (config.line1Number.isNotEmpty()) {
                trySetBuilderStr(builder, "setNumber", config.line1Number)
            }
            builderClass.getMethod("build").invoke(builder)
        } catch (t: Throwable) {
            XposedBridge.log("[$TAG] buildViaBuilder failed: ${t.message}")
            null
        }
    }

    private fun buildViaReflection(subInfoClass: Class<*>, config: ConfigBridge.SimMaskConfig): Any? {
        return try {
            val constructor = subInfoClass.declaredConstructors
                .maxByOrNull { it.parameterCount } ?: return null
            constructor.isAccessible = true
            val args: Array<Any?> = constructor.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> 0
                    type == Long::class.javaPrimitiveType -> 0L
                    type == Boolean::class.javaPrimitiveType -> false
                    type == Float::class.javaPrimitiveType -> 0f
                    type == Double::class.javaPrimitiveType -> 0.0
                    type == String::class.java -> ""
                    type == CharSequence::class.java -> "" as CharSequence
                    type.isArray -> java.lang.reflect.Array.newInstance(type.componentType!!, 0)
                    else -> null
                }
            }.toTypedArray()
            val instance = constructor.newInstance(*args)
            // Patch the fields we care about. Field names vary slightly across
            // Android versions but the historical AOSP names below are stable
            // enough to be worth trying unconditionally; setFieldSafe swallows
            // misses.
            setFieldSafe(instance, "mId", subIdForSlot(config.slot))
            setFieldSafe(instance, "mSimSlotIndex", config.slot)
            if (config.operatorName.isNotEmpty()) {
                setFieldSafe(instance, "mCarrierName", config.operatorName)
                setFieldSafe(instance, "mDisplayName", config.operatorName)
            }
            if (config.simSerial.isNotEmpty()) {
                setFieldSafe(instance, "mIccId", config.simSerial)
            }
            if (config.countryIso.isNotEmpty()) {
                setFieldSafe(instance, "mCountryIso", config.countryIso)
            }
            if (config.line1Number.isNotEmpty()) {
                setFieldSafe(instance, "mNumber", config.line1Number)
            }
            if (config.operatorCode.length >= 5) {
                val mcc = config.operatorCode.substring(0, 3)
                val mnc = config.operatorCode.substring(3)
                setFieldSafe(instance, "mMcc", mcc.toIntOrNull() ?: 0)
                setFieldSafe(instance, "mMnc", mnc.toIntOrNull() ?: 0)
                setFieldSafe(instance, "mMccString", mcc)
                setFieldSafe(instance, "mMncString", mnc)
            }
            instance
        } catch (t: Throwable) {
            XposedBridge.log("[$TAG] buildViaReflection failed: ${t.message}")
            null
        }
    }

    // ========================================================================
    // Reflection micro-helpers (module-local; mirror SimMaskHook's style)
    // ========================================================================

    private fun trySetBuilderInt(builder: Any, methodName: String, value: Int) {
        try {
            builder.javaClass.getMethod(methodName, Int::class.javaPrimitiveType)
                .invoke(builder, value)
        } catch (_: Throwable) {
            // Builder setter absent on this Android version — silent skip,
            // the default built by the no-arg constructor is good enough.
        }
    }

    private fun trySetBuilderStr(builder: Any, methodName: String, value: String) {
        try {
            builder.javaClass.getMethod(methodName, String::class.java).invoke(builder, value)
        } catch (_: Throwable) {
            try {
                builder.javaClass.getMethod(methodName, CharSequence::class.java)
                    .invoke(builder, value as CharSequence)
            } catch (_: Throwable) {
                // Neither overload present — silent skip.
            }
        }
    }

    private fun setFieldSafe(obj: Any, fieldName: String, value: Any) {
        try {
            val field = findFieldInHierarchy(obj.javaClass, fieldName) ?: return
            field.isAccessible = true
            field.set(obj, value)
        } catch (_: Throwable) {
            // Field missing / final / type-mismatched — silent skip to keep
            // the "best-effort spoof" semantics. A partially populated
            // SubscriptionInfo is still better than a real system value.
        }
    }

    private fun findFieldInHierarchy(clazz: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(fieldName)
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    /**
     * Compact parameter signature for log / CrashReport diagnostics, e.g.
     * `"(int)"` for `getSubId(int)` or `"()"` for the no-arg overload.
     * The full JNI descriptor is overkill for a human-readable hook name.
     */
    private fun Method.parameterSignature(): String {
        if (parameterTypes.isEmpty()) return "()"
        return parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }
    }
}
