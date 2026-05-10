package com.tiger.xposed.hooks

import android.content.pm.PackageInfo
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
 * Install-time offset spoofing hook (Req 7, tiger-panda-parity spec, design.md §3.7).
 *
 * Rewrites `PackageInfo.firstInstallTime` / `lastUpdateTime` returned to the
 * Target_App by `android.app.ApplicationPackageManager.getPackageInfo` /
 * `getPackageInfoAsUser` so that `PackageInfo` consumers see either a fixed
 * absolute timestamp (`install_time_mode = "absolute"`) or a signed offset
 * applied to the real timestamps (`install_time_mode = "offset"`). This lets
 * profiles bypass "new install" / "install age" risk rules without touching
 * the on-device `packages.xml`.
 *
 * ## Task split (tiger-panda-parity spec §13)
 *
 * | Task  | Responsibility |
 * |-------|----------------|
 * | 13.1  | skeleton + entry guards + config snapshot (per-install) |
 * | 13.2  | `findClass("android.app.ApplicationPackageManager")` + overload enumeration + `HotSwappableHook` wrapping (includes API 33+ `PackageInfoFlags` variant) |
 * | 13.3  | `applyInstallTime(pi, mode, offsetMs, absoluteMs)` mutation logic (offset clamping, absolute replacement, unknown-mode handling) |
 *
 * ## Acceptance Criteria (Req 7, requirements.md §Requirement 7)
 *
 * 1. Hooks `android.app.ApplicationPackageManager.getPackageInfo(String, int)`
 *    and `getPackageInfo(String, PackageManager.PackageInfoFlags)` (API 33+).
 *    Task 13.2 additionally enumerates all declared overloads of
 *    `getPackageInfo` / `getPackageInfoAsUser` to cover hidden-API variants.
 * 2. [ConfigBridge] exposes four profile-global fields consumed by this
 *    module: `installTimeEnabled`, `installTimeMode` (`"offset"` / `"absolute"`),
 *    `installTimeOffset` (signed seconds), `installTimeAbsolute` (Unix millis).
 * 3. When `installTimeEnabled == true` and `installTimeMode == "offset"`,
 *    Task 13.3 adds `installTimeOffset * 1000L` millis to both
 *    `firstInstallTime` and `lastUpdateTime` (negative offsets make the
 *    install appear older).
 * 4. When `installTimeEnabled == true` and `installTimeMode == "absolute"`,
 *    Task 13.3 replaces `firstInstallTime` with `installTimeAbsolute` and
 *    sets `lastUpdateTime` to `max(installTimeAbsolute, origLastUpdateTime)`.
 * 5. When `installTimeEnabled == false`, this module performs no mutation —
 *    enforced here in [install] by early-return **before** any hook is
 *    registered. This is the skeleton's primary invariant (cross-cutting
 *    constraint 7: new fields are OFF by default).
 * 6. Per-app `installTimeTargetPackages` filter (Task 13.2): non-empty set =
 *    only queries whose returned `PackageInfo.packageName` is in the set
 *    are mutated; empty set = applies to every query. The per-app
 *    `installTimeEnabled` flag (defaults to `true`) is the per-app master
 *    switch and short-circuits installation here when explicitly disabled.
 * 7. Offset results are clamped to `[0, System.currentTimeMillis()]` by
 *    Task 13.3 to keep `PackageInfo` semantically sensible; truncations
 *    are logged via `XposedBridge.log` (design.md §3.7 error handling).
 * 8. Every hook point is wrapped in `HotSwappableHook` to honor the
 *    WASM-plugin hot-replace contract (applied in Task 13.2).
 * 9. Hook install failures are forwarded to
 *    `CrashReportBridge.reportHookException` by Task 13.2 (both
 *    `findClass` CNFE and per-overload `hookMethod` throwables).
 *
 * ## Process Scoping
 *
 * `ApplicationPackageManager` is the client-side default implementation of
 * `PackageManager`, instantiated inside every Target_App process. This
 * module therefore installs into **every Target_App** (no system-process
 * variant); `Main.handleLoadPackage` routes it via the ordinary
 * `installCategoryHooks` path under the new `installTimeEnabled` group
 * (see tasks.md §19.1 wiring). System-process early-exits (`"android"` /
 * `"com.android.systemui"` / `"com.android.phone"`) are handled upstream
 * in `Main.handleLoadPackage` (Task 1.5).
 *
 * ## Ordering Constraint With [AppHideHookHMA] (Req 1)
 *
 * Both modules hook `getPackageInfo` but operate on orthogonal channels —
 * HMA decides whether the package is visible at all (returning `null` or a
 * `NameNotFoundException`), while this module mutates timestamps on
 * **already-visible** `PackageInfo` objects. The `Main.kt` registration
 * order (`AppHideHookHMA` first, `InstallTimeHook` second) combined with
 * the `val pi = param.result as? PackageInfo ?: return` guard in Task 13.2
 * lets this module naturally skip hidden packages without any cross-module
 * coupling.
 *
 * ## Thread Safety
 *
 * The per-install config snapshot (see [install] locals) is immutable and
 * captured by every `XC_MethodHook` registered on its behalf. Profile
 * changes propagate via `HotSwappableHook` atomically swapping the handler
 * instance, so concurrent `getPackageInfo` callers either see the old or
 * the new snapshot — never a torn read.
 *
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.installTimeEnabled profile-global toggle
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.installTimeMode `"offset"` / `"absolute"`
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.installTimeOffset signed seconds offset
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.installTimeAbsolute absolute Unix millis
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.installTimeEnabled per-app master switch
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.installTimeTargetPackages per-app query filter
 * @see AppHideHookHMA coexistence on `getPackageInfo` (see "Ordering Constraint" above)
 */
object InstallTimeHook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.InstallTime"

    /**
     * Fully-qualified name of the class hosting `getPackageInfo` /
     * `getPackageInfoAsUser` on every Android version we target.
     *
     * `android.app.ApplicationPackageManager` is the client-side default
     * `PackageManager` implementation; it wraps the `IPackageManager` AIDL
     * proxy and is the single point every in-process caller hits before the
     * Binder call leaves the Target_App. Hooking here covers the entire
     * Java / Kotlin client surface without having to chase individual
     * overloads on `PackageManagerService` across the system_server process.
     */
    private const val TARGET_CLASS = "android.app.ApplicationPackageManager"

    /**
     * Names of the `ApplicationPackageManager` methods we want to hook —
     * every declared overload of each name is registered individually by
     * [install] (Req 7 AC 1).
     *
     * - `getPackageInfo` — public API; covers both the legacy
     *   `(String, int)` overload and the API 33+
     *   `(String, PackageManager.PackageInfoFlags)` overload without a
     *   separate class lookup.
     * - `getPackageInfoAsUser` — hidden API used by system / multi-user
     *   code paths; covered here so cross-user queries do not leak the
     *   real install timestamps.
     */
    private val HOOK_METHOD_NAMES: Set<String> = setOf(
        "getPackageInfo",
        "getPackageInfoAsUser",
    )

    /**
     * Install the install-time spoofing hooks for the given loaded package.
     *
     * Execution flow:
     *
     * 1. **Profile-global switch (Req 7 AC 5).** If
     *    `config.installTimeEnabled == false`, return immediately without
     *    looking up per-app state or registering any hook. This is the
     *    most common path (default for every new Profile is OFF) and
     *    keeps the common case allocation-free.
     * 2. **Per-app master switch (Req 7 AC 6 scope gate).** If
     *    `perApp?.installTimeEnabled == false`, return immediately.
     *    A `null` per-app rule (no override for this package) and an
     *    explicit `true` both fall through to snapshot construction.
     * 3. **Snapshot the profile fields (Req 7 AC 2/3/4/6).** Capture
     *    `mode` / `offsetMs` / `absoluteMs` / `targetSet` into local
     *    vals so every hook callback registered below closes over an
     *    immutable view. `targetSet` is a `Set` (not `List`) so the
     *    `pi.packageName in targetSet` lookup is O(1).
     * 4. **Class resolution (Task 13.2, Req 7 AC 9).** Resolve
     *    [TARGET_CLASS] via `XposedHelpers.findClass`. On
     *    `ClassNotFoundError` / `ClassNotFoundException` route to
     *    `CrashReportBridge.reportHookException` and abort — this class
     *    is guaranteed to exist on every supported Android version, so
     *    absence is treated as a hook failure (not a silent skip).
     * 5. **Overload enumeration (Task 13.2, Req 7 AC 1).** Use
     *    `cls.declaredMethods.filter { it.name in HOOK_METHOD_NAMES }` to
     *    enumerate every declared overload — this covers the legacy
     *    `(String, int)` path, the API 33+
     *    `(String, PackageManager.PackageInfoFlags)` path, and every
     *    `getPackageInfoAsUser` hidden-API variant without hard-coding
     *    any signature.
     * 6. **Per-overload registration (Task 13.2, Req 7 AC 8/9).** Each
     *    overload is wrapped in a fresh [HotSwappableHook] and registered
     *    via `XposedBridge.hookMethod(method, hook)`. Per-overload
     *    failures (`NoSuchMethodError` or generic `Throwable`) route to
     *    `CrashReportBridge.reportHookException` and the remaining
     *    overloads continue.
     * 7. **Runtime mutation (Task 13.3, Req 7 AC 3/4/6/7).** The handler's
     *    `afterHookedMethod` casts `param.result` to [PackageInfo] (bailing
     *    on `null` to cooperate with `AppHideHookHMA`), applies the
     *    `targetSet` package filter on `pi.packageName`, then delegates
     *    to [applyInstallTime] for the actual field rewrite.
     *
     * `installTimeOffset` is stored in the Profile as **seconds** (signed,
     * can be negative) and multiplied by `1000L` here so every downstream
     * comparison / mutation works in milliseconds consistent with
     * `PackageInfo.firstInstallTime` / `lastUpdateTime`.
     *
     * @param lpparam LSPosed loaded-package handle for the Target_App
     *   process whose `ApplicationPackageManager` we intend to hook.
     * @param config Active profile payload; drives every decision made by
     *   this module — both the install-time profile fields and the
     *   per-app rule for `lpparam.packageName`.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val pkg = lpparam.packageName

        // Guard 1: profile-global switch (Req 7 AC 5).
        // Default value is `false`, so every untouched Profile returns here.
        if (!config.installTimeEnabled) return

        // Guard 2: per-app master switch (Req 7 AC 6 scope gate).
        // `null` (no per-app rule) and `true` fall through; only an explicit
        // `false` short-circuits installation for this package.
        val perApp = config.getPerAppRule(pkg)
        if (perApp?.installTimeEnabled == false) {
            log("install: installTimeEnabled=false (per-app), skip for pkg=$pkg")
            return
        }

        // Snapshot the fields consumed by the hook callbacks below.
        //
        // `targetSet` implements Req 7 AC 6's "empty = apply to all queries,
        // non-empty = restrict to listed packages" semantics: the per-call
        // check is simply `if (targetSet.isNotEmpty() && pi.packageName !in
        // targetSet) return`. A `Set` keeps that lookup O(1) in the hook
        // fast path.
        val targetSet: Set<String> = perApp?.installTimeTargetPackages?.toSet() ?: emptySet()
        val mode: String = config.installTimeMode
        // Seconds → millis conversion (Req 7 AC 3). Signed `Long` preserves
        // negative offsets used to make installs appear older.
        val offsetMs: Long = config.installTimeOffset * 1000L
        // Already in millis in the config contract (Req 7 AC 2 — `installTimeAbsolute`
        // is documented as "Unix milliseconds timestamp"). No conversion needed.
        val absoluteMs: Long = config.installTimeAbsolute

        // ------------------------------------------------------------------
        // Task 13.2 — resolve ApplicationPackageManager and enumerate
        // `getPackageInfo` / `getPackageInfoAsUser` overloads.
        //
        // Unlike the SubscriptionTriple / LocationServiceDual modules,
        // `android.app.ApplicationPackageManager` ships on every Android
        // version we target — its absence would be a serious platform
        // anomaly rather than a version quirk. We therefore escalate a
        // missing class to `CrashReportBridge` (Req 7 AC 9) rather than
        // the silent `XposedBridge.log` path used by per-version probes.
        // ------------------------------------------------------------------
        val cls: Class<*> = try {
            XposedHelpers.findClass(TARGET_CLASS, lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "InstallTimeHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        } catch (e: ClassNotFoundException) {
            // Defence-in-depth: some LSPosed builds surface the plain
            // checked exception rather than the Xposed-native Error.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "InstallTimeHook",
                targetMethod = "findClass:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        // Enumerate every declared overload of `getPackageInfo` and
        // `getPackageInfoAsUser` (Req 7 AC 1). `declaredMethods` returns
        // only methods declared on `ApplicationPackageManager` itself, not
        // its superclasses — which is exactly what we want: inherited
        // `PackageManager` abstract methods are not hookable targets and
        // the concrete overrides live here.
        val overloads: List<Method> = try {
            cls.declaredMethods.filter { it.name in HOOK_METHOD_NAMES }
        } catch (t: Throwable) {
            // Reflection failures on platform classes are rare but not
            // impossible under hardened ART; surface via CrashReportBridge
            // so we can diagnose rather than silently losing coverage.
            CrashReportBridge.reportHookException(
                t,
                hookClass = "InstallTimeHook",
                targetMethod = "declaredMethods:$TARGET_CLASS",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            // Extremely unlikely — `ApplicationPackageManager` without a
            // `getPackageInfo` overload is not a real Android
            // configuration. Log for visibility and bail.
            log(
                "install: no getPackageInfo/getPackageInfoAsUser overloads on $TARGET_CLASS " +
                    "for pkg=$pkg — nothing to hook"
            )
            return
        }

        // Register one HotSwappableHook per overload (Req 7 AC 8). Each
        // overload gets its own handler instance so the reflective method
        // identity in `targetMethod` is accurate in crash reports — the
        // handler bodies are otherwise identical and could theoretically
        // share a handler, but per-overload handlers keep diagnostics
        // pinpointable.
        var registered = 0
        for (method in overloads) {
            val targetMethod = "${cls.name}.${method.name}${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String = "InstallTime.${method.name}"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        try {
                            // Bail on null result — cooperates with
                            // AppHideHookHMA: hidden packages already
                            // returned null (or throw NameNotFoundException
                            // before reaching us), so nothing to mutate.
                            val pi = param.result as? PackageInfo ?: return

                            // Req 7 AC 6 — per-app target filter. The
                            // comparison uses `pi.packageName` (the queried
                            // package reflected in the real return value)
                            // rather than `param.args[0]` so that queries
                            // routed through overloads whose first arg is
                            // not a String (future-proofing) still filter
                            // correctly.
                            if (targetSet.isNotEmpty() && pi.packageName !in targetSet) return

                            applyInstallTime(pi, mode, offsetMs, absoluteMs)
                        } catch (t: Throwable) {
                            // Runtime mutation failure — keep the real
                            // return value (safer than a half-mutated one)
                            // and report. Does NOT re-throw: letting the
                            // exception propagate would surface to the
                            // Target_App as a spurious PackageManager
                            // error, which is worse than silently losing
                            // the spoof for this one query.
                            XposedBridge.log(
                                "[$TAG] mutation failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                            CrashReportBridge.reportHookException(
                                t,
                                hookClass = "InstallTimeHook",
                                targetMethod = targetMethod,
                                targetPackage = pkg,
                            )
                        }
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                // Req 7 AC 9 — per-overload signature mismatch: report and
                // continue with the remaining overloads.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "InstallTimeHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                // Req 7 AC 9 + cross-cutting 5 — isolate `hookMethod`
                // failures so one broken overload does not cascade through
                // the module.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "InstallTimeHook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "install: registered $registered/${overloads.size} overload(s) for pkg=$pkg " +
                "mode=$mode offsetSec=${config.installTimeOffset} absoluteMs=$absoluteMs " +
                "targetCount=${targetSet.size}"
        )
    }

    // ========================================================================
    // Task 13.3 — PackageInfo mutation
    // ========================================================================

    /**
     * Rewrite [pi]'s `firstInstallTime` / `lastUpdateTime` per the active
     * [mode] (Req 7 AC 3/4/7).
     *
     * Mutations are in-place: the same [PackageInfo] returned by
     * `ApplicationPackageManager` to the Target_App is patched before the
     * caller observes it. This matches `AppHideHookHMA`'s in-place
     * filtering pattern (design.md §3.1) and avoids allocating a copy that
     * most consumers would discard.
     *
     * Mode semantics:
     *
     * - **`"offset"`** — add [offsetMs] to both timestamps and clamp the
     *   result to `[0, System.currentTimeMillis()]` via [clampTime].
     *   Negative offsets age the install backwards; positive offsets age
     *   it forwards but are capped by "now" so the `PackageInfo` never
     *   claims a future install date.
     * - **`"absolute"`** — set `firstInstallTime` to [absoluteMs] verbatim
     *   and `lastUpdateTime` to `max(absoluteMs, origLast)` so an install
     *   that was updated after the spoofed install date keeps its real
     *   (later) update time — required by Req 7 AC 4.
     * - **Unknown** — log once via `XposedBridge.log` and do nothing
     *   (treated as "disabled" per design.md §3.7 error table).
     *
     * @param pi live [PackageInfo] returned from the hooked method — its
     *   `firstInstallTime` / `lastUpdateTime` fields are mutated in place.
     * @param mode `"offset"`, `"absolute"`, or anything else (treated as
     *   disabled).
     * @param offsetMs signed millisecond offset applied in `"offset"` mode
     *   (callers convert seconds → millis upstream in [install]).
     * @param absoluteMs absolute Unix-millis timestamp used in `"absolute"`
     *   mode.
     */
    private fun applyInstallTime(pi: PackageInfo, mode: String, offsetMs: Long, absoluteMs: Long) {
        val now = System.currentTimeMillis()
        val origFirst = pi.firstInstallTime
        val origLast = pi.lastUpdateTime
        when (mode) {
            "offset" -> {
                // Req 7 AC 3: add offsetMs to both timestamps.
                // Req 7 AC 7: clamp to [0, now] and log on truncation.
                pi.firstInstallTime = clampTime(origFirst + offsetMs, now)
                pi.lastUpdateTime = clampTime(origLast + offsetMs, now)
            }
            "absolute" -> {
                // Req 7 AC 4: replace firstInstallTime with absoluteMs;
                // lastUpdateTime = max(absoluteMs, origLast) preserves a
                // real-world update that post-dates the spoofed install.
                pi.firstInstallTime = absoluteMs
                pi.lastUpdateTime = maxOf(absoluteMs, origLast)
            }
            else -> {
                // Unknown mode — design.md §3.7 error table: log + skip
                // (treated as if the module were disabled for this call).
                XposedBridge.log("[$TAG] unknown installTimeMode='$mode'; skipping mutation")
            }
        }
    }

    /**
     * Clamp [candidate] to the closed interval `[0, now]` per Req 7 AC 7.
     *
     * `PackageInfo.firstInstallTime` / `lastUpdateTime` are both declared
     * as Unix milliseconds and callers routinely compare them to
     * `System.currentTimeMillis()`; a negative value or a future timestamp
     * would immediately blow up "install age" computations downstream.
     * Offset-mode additions can easily produce either — e.g. a very large
     * negative `offsetMs` on a freshly-installed app underflows to a
     * negative timestamp, and a positive offset always overshoots "now"
     * for the first few `offsetMs` milliseconds after install.
     *
     * Truncations are logged at `XposedBridge.log` level (not
     * `CrashReportBridge`) — they are expected outcomes of aggressive
     * offsets, not hook failures.
     *
     * @param candidate raw candidate timestamp (may be negative or exceed [now]).
     * @param now the clamp ceiling — pass `System.currentTimeMillis()` at
     *   the call site so both `firstInstallTime` and `lastUpdateTime`
     *   clamp against the same instant within a single
     *   [applyInstallTime] invocation.
     * @return the clamped timestamp, guaranteed to be in `[0, now]`.
     */
    private fun clampTime(candidate: Long, now: Long): Long {
        return when {
            candidate < 0L -> {
                XposedBridge.log(
                    "[$TAG] install-time underflow (${candidate}ms), clamping to 0"
                )
                0L
            }
            candidate > now -> {
                XposedBridge.log(
                    "[$TAG] install-time overflow (${candidate}ms > now ${now}ms), clamping to now"
                )
                now
            }
            else -> candidate
        }
    }

    // ========================================================================
    // Reflection helpers
    // ========================================================================

    /**
     * Compact parameter signature for log / `CrashReportBridge` diagnostics,
     * e.g. `"(String,int)"` for `getPackageInfo(String, int)` or
     * `"(String,PackageInfoFlags)"` for the API 33+ overload. The full JNI
     * descriptor is overkill for a human-readable hook name; this mirrors
     * the helper used by [SubscriptionTripleHook].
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
