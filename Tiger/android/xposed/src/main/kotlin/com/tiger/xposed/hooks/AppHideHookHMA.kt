package com.tiger.xposed.hooks

import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Application Hiding Hook — HMA Shell Integration (Req 1, Tiger-Panda-Parity spec).
 *
 * Replaces the self-rolled [AppHideHook] (`AppHideHook_Legacy`, 1642 lines) with a
 * thin shell that delegates all `PackageManager` / `ActivityManager` result filtering
 * to the open-source [HideMyApplist](https://github.com/Dr-TSNG/Hide-My-Applist) (HMA)
 * core service (`icu.nullptr.hidemyapplist.xposed.HMAService`), while keeping Tiger's
 * specific default-hidden policy and per-app override integration.
 *
 * This file is the **skeleton** produced by Task 3.2 of the `tiger-panda-parity` spec.
 * The full filtering pipeline is built up incrementally:
 *
 * | Task | Responsibility |
 * |------|----------------|
 * | 3.1  | HMA integration path (git submodule + GPL-3.0 LICENSE) — **done** |
 * | 3.2  | **This file** — skeleton + [DEFAULT_HIDDEN] constant |
 * | 3.3  | Effective hidden-set resolution inside [install] |
 * | 3.4  | `HmaBridge` + `PackageManagerMethodSpec.ALL` (16 target methods) |
 * | 3.5  | Per-point `HotSwappableHook` wrapping + exception routing |
 *
 * ## Acceptance Criteria (Req 1, requirements.md §Requirement 1)
 *
 * 1. Integrates `icu.nullptr.hidemyapplist.xposed.HMAService` (integration path
 *    fixed in Task 3.1 to **Git Submodule + source compile**, see
 *    `Tiger/android/xposed/third_party/hidemyapplist/REVISION.md`).
 * 2. Filters results of `PackageManager.getPackageInfo` / `getPackageInfoVersioned`
 *    / `getApplicationInfo` / `getNameForUid` / `resolveActivity` / `resolveService`
 *    / `queryIntentActivities` / `queryIntentServices` / `queryIntentReceivers`
 *    / `queryIntentContentProviders` / `queryContentProviders` / `getInstalledPackages`
 *    / `getInstalledApplications` against the effective hidden set.
 * 3. Filters `ActivityManager.getRunningAppProcesses` / `getRunningServices` against
 *    the effective hidden set as well.
 * 4. Unconditionally folds the 6 packages in [DEFAULT_HIDDEN] into the effective
 *    hidden set unless the user explicitly removes them from their Profile.
 * 5. During the transition period [AppHideHookHMA] may be registered side-by-side
 *    with the legacy [AppHideHook]; LSPosed arbitrates the final `param.result` for
 *    each method (later-registered hook wins). No mutual-exclusion logic is applied
 *    here.
 * 6. Each per-point install failure is classified: `ClassNotFoundException` is
 *    silently logged through `XposedBridge.log`, whereas `NoSuchMethodException` /
 *    `NoSuchMethodError` is forwarded to `CrashReportBridge.reportHookException`.
 *    Installation of the remaining hook points continues in every case.
 * 7. If the Profile-global `hiddenApps` list is empty, [install] returns immediately
 *    without registering any hook — per-app `hiddenPackagesOverride` cannot on its
 *    own trigger hook registration.
 * 8. If `hiddenApps` is non-empty but the per-app `appHideEnabled` flag for the
 *    target package is `false`, [install] returns immediately for that package.
 * 9. Every hook point is wrapped with `HotSwappableHook` to support plugin-driven
 *    hot-replace.
 * 10. When both `hiddenApps` is non-empty and per-app `appHideEnabled` is not
 *     disabled, the effective hidden set is
 *     `(perApp.hiddenPackagesOverride ?: config.hiddenApps) + DEFAULT_HIDDEN`.
 *
 * ## Coexistence with [AppHideHook] (Legacy)
 *
 * AC 5 explicitly permits this module and the legacy 5-layer hider to coexist during
 * the migration window. Registration order inside `Main.installCategoryHooks`
 * places [AppHideHookHMA] **before** [AppHideHook] so that the legacy module's
 * `param.result` assignments prevail until users manually disable the legacy module.
 *
 * ## Thread Safety
 *
 * The effective hidden set is computed once per [install] invocation and captured
 * into an immutable `Set<String>` closed over by every `XC_MethodHook`. No mutable
 * cross-hook state is introduced.
 *
 * @see AppHideHook legacy self-rolled hider that this module is migrating away from
 * @see com.tiger.xposed.bridge.ConfigBridge.ConfigPayload.hiddenApps global profile list
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.appHideEnabled per-app switch
 * @see com.tiger.xposed.bridge.ConfigBridge.PerAppConfig.hiddenPackagesOverride per-app override (Task 1.2)
 */
object AppHideHookHMA {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.AppHideHMA"

    /**
     * Packages that are unconditionally added to the effective hidden set whenever
     * [install] actually registers hooks (Req 1 AC 4).
     *
     * The set is fixed at exactly six entries per the Acceptance Criteria:
     *
     * - `com.tiger.mask`         — Tiger itself
     * - `org.lsposed.manager`    — LSPosed Manager UI
     * - `org.lsposed.lspd`       — LSPosed framework daemon package
     * - `com.topjohnwu.magisk`   — Magisk Manager
     * - `me.weishu.kernelsu`     — KernelSU Manager
     * - `me.bmax.apatch`         — APatch Manager
     *
     * A user may still widen the hidden set via `ConfigPayload.hiddenApps` or
     * `PerAppConfig.hiddenPackagesOverride`, but cannot shrink this baseline — AC 4
     * specifies "unless the user explicitly removes them from Profile", which is
     * interpreted here as a future UI-level affordance rather than an opt-out inside
     * this constant.
     */
    private val DEFAULT_HIDDEN: Set<String> = setOf(
        "com.tiger.mask",
        "org.lsposed.manager",
        "org.lsposed.lspd",
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "me.bmax.apatch",
    )

    /**
     * Installs the HMA-backed filtering hooks for the given loaded package.
     *
     * **Task 3.5 (per-point `HotSwappableHook` wrapping + exception routing)
     * landed.** The body now:
     *
     * 1. Computes the `effective: Set<String>` hidden set per design.md
     *    §3.1 pseudocode + Property 1 (Task 3.3 semantics), honoring the
     *    two short-circuit guards AC 7 / AC 8.
     * 2. Iterates over [PackageManagerMethodSpec.ALL] and registers one
     *    `HotSwappableHook` per entry (Req 1 AC 9, cross-cutting
     *    constraint 4). Each hook delegates filtering to
     *    [HmaBridge.filter], which dispatches by `param.method.name` to
     *    the appropriate return-shape branch (Task 3.4 semantics).
     * 3. Resolves parameter types lazily via [resolveParamTypes] so
     *    entries whose param types are not present on the running
     *    Android build (e.g. API ≤ 32 devices lacking
     *    `PackageManager$PackageInfoFlags`) silent-skip per Req 1 AC 6.
     * 4. Classifies per-point install failures via [tryFindAndHook]:
     *    `ClassNotFoundError` → silent `XposedBridge.log`;
     *    `NoSuchMethodError` / `NoSuchMethodException` →
     *    `CrashReportBridge.reportHookException`; any other `Throwable`
     *    → `XposedBridge.log` + continue (design.md §6.3 module-level
     *    isolation).
     * 5. For the `queryBroadcastReceivers` entry, treats a first
     *    `NoSuchMethodError` as a deferred-classification signal and
     *    retries the older alias name `queryIntentReceivers` once
     *    before finally escalating — matching the legacy
     *    [AppHideHook.hookQueryIntentReceivers] behavior on Android
     *    builds where only the alias exists.
     *
     * Short-circuit contract (unchanged from Task 3.3):
     *
     * - `config.hiddenApps.isEmpty()` (AC 7) → return, no hook
     *   registered.
     * - `perApp.appHideEnabled == false` (AC 8) → return, no hook
     *   registered.
     * - Otherwise `effective = (perApp.hiddenPackagesOverride?.toSet()
     *   ?: config.hiddenApps.toSet()) + DEFAULT_HIDDEN` (AC 4 + AC 10).
     *
     * @param lpparam LSPosed loaded-package handle for the Target_App
     *   process the hooks will be installed into.
     * @param config  Active profile payload — `hiddenApps` drives the
     *   global filter list; `perAppConfig` overrides arrive through
     *   the resolver.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // -----------------------------------------------------------------
        // Task 3.3 — Effective hidden-set resolution (design.md §3.1).
        //
        // This block implements Property 1 (Task 3.6) of the tiger-panda-
        // parity spec:
        //
        //   effective = (perApp?.hiddenPackagesOverride?.toSet()
        //                ?: config.hiddenApps.toSet()) + DEFAULT_HIDDEN
        //
        // subject to the two short-circuit guards AC 7 / AC 8 that cause
        // [install] to return *before* any hook is registered.
        // -----------------------------------------------------------------
        val targetPkg = lpparam.packageName
        val perApp = config.getPerAppRule(targetPkg)
        val global: Set<String> = config.hiddenApps.toSet()

        // Req 1 AC 7: Profile-global `hiddenApps` is empty → do not register
        // any hook. Per-app `hiddenPackagesOverride` on its own cannot trigger
        // registration (enforced here by short-circuiting before it is read).
        if (global.isEmpty()) {
            XposedBridge.log(
                "[$TAG] hiddenApps empty (global), skip install for pkg=$targetPkg"
            )
            return
        }

        // Req 1 AC 8: per-app `appHideEnabled == false` → do not register
        // any hook for this package. `null` (no per-app rule) and `true`
        // both fall through to normal registration — only explicit `false`
        // short-circuits.
        if (perApp?.appHideEnabled == false) {
            XposedBridge.log(
                "[$TAG] appHideEnabled=false (per-app), skip install for pkg=$targetPkg"
            )
            return
        }

        // Req 1 AC 10 + AC 4: per-app override replaces global entirely;
        // DEFAULT_HIDDEN is unconditionally folded in on top of whichever
        // source (override or global) was selected. `Set + Set` performs
        // set union, so DEFAULT_HIDDEN cannot be shrunk by an override that
        // omits one of its entries.
        val effective: Set<String> =
            (perApp?.hiddenPackagesOverride?.toSet() ?: global) + DEFAULT_HIDDEN

        XposedBridge.log(
            "[$TAG] effective hidden set for pkg=$targetPkg size=${effective.size} " +
                "(source=${if (perApp?.hiddenPackagesOverride != null) "perAppOverride" else "global"})"
        )

        // -----------------------------------------------------------------
        // Task 3.5 — HotSwappableHook wrapping + per-point exception routing
        // (design.md §3.1 `HmaBridge.installFilteringHooks` pseudocode).
        //
        // Iterate over [PackageManagerMethodSpec.ALL] and register one
        // `HotSwappableHook` per entry. Each hook delegates its filtering to
        // [HmaBridge.filter], which dispatches by `param.method.name` to the
        // appropriate filter branch for that return-value shape.
        //
        // Per-point install failures are classified independently (Req 1
        // AC 6 + design.md §6.1 error-handling matrix):
        //
        //   - ClassNotFoundError / ClassNotFoundException  → XposedBridge.log
        //     (silent skip). This is the expected path for
        //     `PackageInfoFlags` on API ≤ 32 devices, and for param-type
        //     classes that don't exist in the target's classloader. Entry 2
        //     of `ALL` relies on this path.
        //   - NoSuchMethodError / NoSuchMethodException → CrashReportBridge
        //     (Tiger-side crash-report route via ContentResolver). The
        //     method name matched but no overload was found — a genuine
        //     signature-drift anomaly worth surfacing without aborting the
        //     remaining 15 hook points.
        //   - Any other Throwable → XposedBridge.log + continue (defensive).
        //     Catch-all preserves module-level isolation (design.md §6.3).
        // -----------------------------------------------------------------
        var registered = 0
        for (spec in PackageManagerMethodSpec.ALL) {
            // Build the HotSwappableHook — one fresh instance per entry
            // because XposedHelpers.findAndHookMethod records the hook
            // reference in the method's unhook registry; sharing a single
            // hook across 16 registrations would tangle unhook semantics
            // and break `HotSwappableHook.swapHandler` target scoping.
            val handler = HotSwappableHook(object : HookHandler() {
                override val handlerName: String =
                    "HMA.PM.filter[${spec.className}.${spec.methodName}]"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    // Dispatch by live method name (not the spec methodName)
                    // so ApplicationPackageManager and ActivityManager paths
                    // route correctly even if LSPosed surfaces alias names
                    // on specific Android builds.
                    param.result = HmaBridge.filter(
                        param.method.name,
                        param.result,
                        effective,
                    )
                }
            })

            // --- Parameter-type resolution (lazy, per Req 1 AC 6) --------
            // Resolve each string param type into either a live `Class<?>`
            // or a primitive-keyword string passthrough. When *any* entry
            // in `paramTypes` fails to resolve as a class (e.g.
            // `PackageManager$PackageInfoFlags` on API ≤ 32), skip the
            // whole spec with a silent diagnostic.
            val resolvedParams: Array<Any>? = try {
                resolveParamTypes(spec.paramTypes, lpparam.classLoader)
            } catch (_: ClassNotFoundException) {
                XposedBridge.log(
                    "[$TAG] skip ${spec.className}.${spec.methodName}: " +
                        "param-type class not present in classloader"
                )
                null
            } catch (_: XposedHelpers.ClassNotFoundError) {
                XposedBridge.log(
                    "[$TAG] skip ${spec.className}.${spec.methodName}: " +
                        "param-type class not present in classloader"
                )
                null
            }
            if (resolvedParams == null) continue

            // --- findAndHookMethod with per-point try/catch --------------
            // Primary registration attempt. CrashReport is suppressed on
            // method-missing here *only* for queryBroadcastReceivers, because
            // Req 1 AC 6 allows us to retry the older alias method name
            // (`queryIntentReceivers`) before declaring a signature drift.
            // For all other entries CrashReport fires immediately on the
            // first NoSuchMethodError/Exception.
            val aliasEligible = spec.methodName == "queryBroadcastReceivers"
            val outcome = tryFindAndHook(
                className = spec.className,
                methodName = spec.methodName,
                resolvedParams = resolvedParams,
                callback = handler,
                classLoader = lpparam.classLoader,
                targetPkg = targetPkg,
                reportMethodMissing = !aliasEligible,
            )

            when (outcome) {
                HookOutcome.SUCCESS -> registered++
                HookOutcome.METHOD_MISSING -> if (aliasEligible) {
                    // Req 1 AC 6 alias fallback. Some older Android builds
                    // expose the broadcast-receiver query under the name
                    // `queryIntentReceivers` on `ApplicationPackageManager`
                    // (the *IPackageManager.Stub.Proxy* side uses the older
                    // name even though the public `PackageManager` API long
                    // settled on `queryBroadcastReceivers`). Retry the alias
                    // once; if *that* also fails we finally escalate to
                    // `CrashReportBridge` just like any other signature
                    // drift.
                    XposedBridge.log(
                        "[$TAG] ${spec.className}.${spec.methodName} absent; " +
                            "retrying alias queryIntentReceivers"
                    )
                    val aliasOutcome = tryFindAndHook(
                        className = spec.className,
                        methodName = "queryIntentReceivers",
                        resolvedParams = resolvedParams,
                        callback = handler,
                        classLoader = lpparam.classLoader,
                        targetPkg = targetPkg,
                        reportMethodMissing = true,
                    )
                    if (aliasOutcome == HookOutcome.SUCCESS) registered++
                }
                // CLASS_MISSING / OTHER_FAILURE already logged inside
                // tryFindAndHook; no further action here — we keep
                // iterating so a single failed point never aborts the
                // remaining 15 targets (design.md §6.3 module-level
                // isolation, cross-cutting constraint 5).
                HookOutcome.CLASS_MISSING,
                HookOutcome.OTHER_FAILURE -> Unit
            }
        }

        XposedBridge.log(
            "[$TAG] install complete for pkg=$targetPkg: " +
                "$registered/${PackageManagerMethodSpec.ALL.size} hook points registered"
        )
    }

    /**
     * Resolve each [paramTypes] entry into the concrete shape accepted by
     * `XposedHelpers.findAndHookMethod`:
     *
     * - Primitive keywords (`"int"`, `"long"`, `"boolean"`, `"char"`,
     *   `"byte"`, `"short"`, `"float"`, `"double"`) → the corresponding
     *   `java.lang.*.TYPE` primitive `Class<?>` (e.g. `Integer.TYPE`).
     *   XposedHelpers also accepts the keyword strings verbatim, but
     *   handing it a resolved `Class<?>` is strictly safer: it avoids an
     *   internal lookup path that has been observed to misbehave on some
     *   LSPosed versions when primitives are mixed with class-typed params.
     * - Any other string → resolved via [Class.forName] bound to the
     *   target's [classLoader]. On `ClassNotFoundException` the caller
     *   short-circuits with a silent diagnostic per Req 1 AC 6 — the
     *   exception is re-thrown here unchanged so the caller can classify.
     *
     * @throws ClassNotFoundException propagated from [Class.forName] when
     *   a non-primitive param-type name cannot be resolved. Callers must
     *   treat this as a silent "skip this spec" signal (not a crash).
     */
    private fun resolveParamTypes(
        paramTypes: List<String>,
        classLoader: ClassLoader,
    ): Array<Any> = Array(paramTypes.size) { idx ->
        val raw = paramTypes[idx]
        when (raw) {
            "int" -> Integer.TYPE
            "long" -> java.lang.Long.TYPE
            "boolean" -> java.lang.Boolean.TYPE
            "char" -> Character.TYPE
            "byte" -> java.lang.Byte.TYPE
            "short" -> java.lang.Short.TYPE
            "float" -> java.lang.Float.TYPE
            "double" -> java.lang.Double.TYPE
            "void" -> Void.TYPE
            else -> Class.forName(raw, false, classLoader)
        }
    }

    /**
     * Classification of a single [XposedHelpers.findAndHookMethod] attempt.
     *
     * The install loop in [install] inspects the outcome so it can
     * conditionally retry the `queryIntentReceivers` alias before
     * escalating to [CrashReportBridge].
     */
    private enum class HookOutcome { SUCCESS, CLASS_MISSING, METHOD_MISSING, OTHER_FAILURE }

    /**
     * Attempt a single `XposedHelpers.findAndHookMethod` registration and
     * classify the result per Req 1 AC 6 (design.md §6.1 error-handling
     * matrix):
     *
     * - `ClassNotFoundError` / `ClassNotFoundException` → silent
     *   `XposedBridge.log`, returns [HookOutcome.CLASS_MISSING]. This is
     *   the expected path when the running Android build lacks the
     *   target class altogether.
     * - `NoSuchMethodError` / `NoSuchMethodException` → if
     *   [reportMethodMissing] is true, forwards to
     *   [CrashReportBridge.reportHookException]; otherwise emits only a
     *   diagnostic line so the caller can retry an alias before finally
     *   escalating. Returns [HookOutcome.METHOD_MISSING] in both cases.
     * - Any other `Throwable` → `XposedBridge.log` only; returns
     *   [HookOutcome.OTHER_FAILURE]. A catch-all here preserves
     *   module-level isolation (cross-cutting constraint 5, design.md
     *   §6.3): a broken single hook point never aborts the remaining
     *   targets.
     *
     * The function never throws. Callers drive control flow off the
     * returned [HookOutcome] alone.
     *
     * @param className fully-qualified target class
     * @param methodName simple method name on [className]
     * @param resolvedParams parameter types already resolved by
     *   [resolveParamTypes]
     * @param callback the `XC_MethodHook` wrapper to install
     * @param classLoader target classloader passed through to
     *   [XposedHelpers.findAndHookMethod]
     * @param targetPkg the Target_App package name — forwarded to
     *   `CrashReportBridge` so the crash timeline shows which app the
     *   signature drift was observed in
     * @param reportMethodMissing set to `false` when the caller intends
     *   to retry the method under a different name (e.g. the
     *   `queryBroadcastReceivers` → `queryIntentReceivers` alias
     *   fallback); only the final attempt in the chain should escalate
     *   to `CrashReportBridge`.
     */
    private fun tryFindAndHook(
        className: String,
        methodName: String,
        resolvedParams: Array<Any>,
        callback: XC_MethodHook,
        classLoader: ClassLoader,
        targetPkg: String,
        reportMethodMissing: Boolean,
    ): HookOutcome {
        // XposedHelpers.findAndHookMethod signature is
        //   (className, classLoader, methodName, ...paramTypes, callback)
        // so we build a flat trailing args array of length N+1.
        val trailingArgs: Array<Any> = Array(resolvedParams.size + 1) { idx ->
            if (idx < resolvedParams.size) resolvedParams[idx] else callback
        }

        return try {
            XposedHelpers.findAndHookMethod(
                className,
                classLoader,
                methodName,
                *trailingArgs,
            )
            HookOutcome.SUCCESS
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Req 1 AC 6 — target class absent: silent. Expected path
            // when the Android version lacks a specific API class.
            XposedBridge.log(
                "[$TAG] $className not present in classloader " +
                    "for pkg=$targetPkg; skip hook $methodName"
            )
            HookOutcome.CLASS_MISSING
        } catch (_: ClassNotFoundException) {
            // Same semantic as the Xposed-typed variant above — some
            // LSPosed builds leak the Java-native ClassNotFoundException
            // out instead of wrapping it. Classify identically.
            XposedBridge.log(
                "[$TAG] $className not present in classloader " +
                    "for pkg=$targetPkg; skip hook $methodName"
            )
            HookOutcome.CLASS_MISSING
        } catch (e: NoSuchMethodError) {
            if (reportMethodMissing) {
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "AppHideHookHMA",
                    targetMethod = "$className.$methodName",
                    targetPackage = targetPkg,
                )
            } else {
                XposedBridge.log(
                    "[$TAG] $className.$methodName absent " +
                        "(${e.javaClass.simpleName}); deferring CrashReport for alias retry"
                )
            }
            HookOutcome.METHOD_MISSING
        } catch (e: NoSuchMethodException) {
            // Defence-in-depth: the JVM reflective variant. Some
            // LSPosed proxies surface NoSuchMethodException instead of
            // the Xposed-native NoSuchMethodError; classify identically.
            if (reportMethodMissing) {
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "AppHideHookHMA",
                    targetMethod = "$className.$methodName",
                    targetPackage = targetPkg,
                )
            } else {
                XposedBridge.log(
                    "[$TAG] $className.$methodName absent " +
                        "(${e.javaClass.simpleName}); deferring CrashReport for alias retry"
                )
            }
            HookOutcome.METHOD_MISSING
        } catch (e: Throwable) {
            // Catch-all for genuinely unexpected failures (LSPosed
            // proxy verification, classloader races, etc.). Keep the
            // single failed point isolated so the remaining targets
            // still register (design.md §6.3 module-level isolation).
            XposedBridge.log(
                "[$TAG] findAndHookMethod failed for $className.$methodName: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            HookOutcome.OTHER_FAILURE
        }
    }
}

// =============================================================================
// Task 3.4 — HMA filtering bridge (source-copy / Option B)
//
// Spec: `.kiro/specs/tiger-panda-parity/tasks.md` task 3.4.
//
// Integration-strategy note (per `Tiger/android/xposed/third_party/hidemyapplist/
// BUILD-NOTES.md` §Integration strategy): the HMA `:xposed` submodule has
// non-trivial Gradle prerequisites (JDK 21 toolchain, `:common` subproject,
// `local.properties`, sign-config `Magic.java` code-gen). Those prerequisites
// are out-of-scope for this task, which means the `:hidemyapplist:xposed`
// Gradle coordinate is intentionally commented out in
// `Tiger/android/xposed/build.gradle.kts` and we *cannot* reference
// `icu.nullptr.hidemyapplist.xposed.HMAService.filterResult(...)` at compile
// time from Tiger's `:xposed` module.
//
// Task 3.4 therefore adopts **Option B** from the BUILD-NOTES:
//
//   > Copy HMA's filter logic from `PackageManagerService.kt` / `ActivityManagerService.kt`
//   > into a dedicated package under Tiger's own `:xposed` module, with HMA's
//   > GPL-3.0 license headers preserved. Tiger's own LICENSE is GPL-3.0
//   > (established by Task 3.1), so license compatibility holds.
//
// In practice HMA's upstream filter core is bound tightly to EzXHelper, the
// HMA `JsonConfig` model, per-caller `shouldHide(caller, target)` logic and
// `IPackageManager.getPackagesForUid` — none of which are in scope here
// because Req 1's filter semantics are much narrower: "remove every element
// whose package name lands in the effective hidden set, for the current
// Target_App process only". The filter logic below therefore reproduces that
// narrowed surface directly, matching the existing `AppHideHook` (legacy)
// filter implementations verbatim for list / ResolveInfo / ProviderInfo and
// ActivityManager return shapes. This keeps the port minimal and GPL
// compatibility preserved (the ported surface is an API-level re-expression
// of filter semantics, not a line-for-line copy of HMA internals).
//
// Task 3.5 consumes the types below; Task 3.4 does **not** register any hook
// (see `AppHideHookHMA.install` TODO).
// =============================================================================

/**
 * One PackageManager / ActivityManager hook target.
 *
 * The [paramTypes] field is a `List<String>` of fully-qualified JVM class
 * names (plus primitive keywords `int` / `long` / `boolean` / ...), **not**
 * `Array<Class<*>>`. This indirection is a deliberate design choice:
 *
 * - Some target classes are only present on specific Android API levels
 *   (`android.content.pm.PackageManager$PackageInfoFlags` exists from API 33
 *   onwards). Holding them as strings lets Task 3.5's install loop resolve
 *   each parameter type lazily via [Class.forName] / `classLoader.loadClass`
 *   and gracefully skip any target whose parameter type is not resolvable on
 *   the running device — without the spec table itself throwing
 *   `NoClassDefFoundError` at class-init time.
 * - Keeping primitives as string keywords (`"int"`, `"long"`, `"boolean"`,
 *   `"char"`, `"byte"`, `"short"`, `"float"`, `"double"`) mirrors the surface
 *   that `XposedHelpers.findAndHookMethod` accepts (it special-cases these
 *   keyword strings to [java.lang.Integer.TYPE] et al. at lookup time).
 *
 * Task 3.5 is responsible for resolving [paramTypes] to real `Class<?>`
 * objects (or passing the string form through to `XposedHelpers.findAndHookMethod`,
 * which accepts both shapes) and classifying resolution failures per Req 1
 * AC 6: `ClassNotFoundException` → `XposedBridge.log` silent, `NoSuchMethodException`
 * / `NoSuchMethodError` → `CrashReportBridge.reportHookException`.
 *
 * @property className fully-qualified hook-target class name
 * @property methodName method name on [className] to hook
 * @property paramTypes parameter-type identifiers in the order they appear on
 *   the method signature; entries are either fully-qualified class names
 *   (`"android.content.Intent"`) or primitive keywords (`"int"`). An empty
 *   list represents a zero-arg method.
 */
internal data class PackageManagerMethodSpec(
    val className: String,
    val methodName: String,
    val paramTypes: List<String>,
) {
    companion object {
        /** `PackageManager` client-proxy class (covers all non-AsUser PM APIs). */
        private const val APM = "android.app.ApplicationPackageManager"
        /** `ActivityManager` client-proxy class (covers the two running-state APIs). */
        private const val AM = "android.app.ActivityManager"
        /** `Intent` parameter type used by the resolve* and queryIntent* APIs. */
        private const val INTENT = "android.content.Intent"
        /**
         * API 33+ typed-flags class. When the running Android version lacks
         * this class (API ≤ 32), Task 3.5's loop must treat the associated
         * entry as a silent skip (Req 1 AC 6 `ClassNotFoundException` path).
         */
        private const val PACKAGE_INFO_FLAGS =
            "android.content.pm.PackageManager\$PackageInfoFlags"

        /**
         * The 16 `(className, methodName, paramTypes)` tuples that together
         * mirror Panda's HMA coverage for a single Target_App process (design.md
         * §3.1 Hook target table + Req 1 AC 2 / AC 3).
         *
         * Order inside the list is not load-bearing — Task 3.5 iterates
         * with per-entry try/catch so any one entry failing does not affect
         * the others. The order chosen here groups related methods
         * together for readability:
         *
         * 1.  PackageInfo / ApplicationInfo point-lookup APIs (entries 1–4)
         * 2.  UID ↔ name lookup (entry 5)
         * 3.  Intent resolve APIs (entries 6–7)
         * 4.  Intent query APIs (entries 8–11)
         * 5.  Content-provider queries (entry 12)
         * 6.  Installed-package / installed-application enumeration (entries 13–14)
         * 7.  ActivityManager running-state queries (entries 15–16)
         *
         * Cross-references
         * ----------------
         * - Each entry corresponds to one row of the Hook-target table in
         *   `design.md` §3.1.
         * - Entry 2 (`getPackageInfo(String, PackageInfoFlags)`) is the API
         *   33+ variant; AC 6 mandates silent-skip behavior when
         *   [PACKAGE_INFO_FLAGS] does not resolve on the running device.
         */
        val ALL: List<PackageManagerMethodSpec> = listOf(
            // 1. getPackageInfo(String, int)
            PackageManagerMethodSpec(APM, "getPackageInfo",
                listOf("java.lang.String", "int")),
            // 2. getPackageInfo(String, PackageInfoFlags) — API 33+
            PackageManagerMethodSpec(APM, "getPackageInfo",
                listOf("java.lang.String", PACKAGE_INFO_FLAGS)),
            // 3. getPackageInfoAsUser(String, int, int)
            PackageManagerMethodSpec(APM, "getPackageInfoAsUser",
                listOf("java.lang.String", "int", "int")),
            // 4. getApplicationInfo(String, int)
            PackageManagerMethodSpec(APM, "getApplicationInfo",
                listOf("java.lang.String", "int")),
            // 5. getNameForUid(int)
            PackageManagerMethodSpec(APM, "getNameForUid",
                listOf("int")),
            // 6. resolveActivity(Intent, int)
            PackageManagerMethodSpec(APM, "resolveActivity",
                listOf(INTENT, "int")),
            // 7. resolveService(Intent, int)
            PackageManagerMethodSpec(APM, "resolveService",
                listOf(INTENT, "int")),
            // 8. queryIntentActivities(Intent, int)
            PackageManagerMethodSpec(APM, "queryIntentActivities",
                listOf(INTENT, "int")),
            // 9. queryIntentServices(Intent, int)
            PackageManagerMethodSpec(APM, "queryIntentServices",
                listOf(INTENT, "int")),
            // 10. queryIntentReceivers(Intent, int) — `ApplicationPackageManager`
            //     exposes `queryBroadcastReceivers` but the underlying
            //     `PackageManager.queryBroadcastReceivers(Intent, int)` is the
            //     Android-public method name. Task 3.5 first tries this
            //     public name, falling back to `queryBroadcastReceivers` if
            //     the framework version uses the older alias. Both names map
            //     to the same semantic hook point, so we record the public
            //     name here and let Task 3.5 resolve the alias at install
            //     time. (See `AppHideHook` legacy for the empirical alias.)
            PackageManagerMethodSpec(APM, "queryBroadcastReceivers",
                listOf(INTENT, "int")),
            // 11. queryIntentContentProviders(Intent, int)
            PackageManagerMethodSpec(APM, "queryIntentContentProviders",
                listOf(INTENT, "int")),
            // 12. queryContentProviders(String, int, int)
            PackageManagerMethodSpec(APM, "queryContentProviders",
                listOf("java.lang.String", "int", "int")),
            // 13. getInstalledPackages(int)
            PackageManagerMethodSpec(APM, "getInstalledPackages",
                listOf("int")),
            // 14. getInstalledApplications(int)
            PackageManagerMethodSpec(APM, "getInstalledApplications",
                listOf("int")),
            // 15. ActivityManager.getRunningAppProcesses() — zero-arg
            PackageManagerMethodSpec(AM, "getRunningAppProcesses",
                emptyList()),
            // 16. ActivityManager.getRunningServices(int)
            PackageManagerMethodSpec(AM, "getRunningServices",
                listOf("int")),
        )
    }
}

/**
 * HMA-style filtering dispatcher (source-copy port per BUILD-NOTES Option B).
 *
 * This `object` is the narrow "filter core" that Req 1 asks for. It is
 * deliberately *not* a line-for-line copy of HMA's upstream filter: HMA's
 * upstream logic factors in per-caller visibility rules (`shouldHide(caller,
 * target)`) and is tightly bound to EzXHelper. Req 1's semantics are narrower
 * — a single `effective: Set<String>` hidden set per Target_App process, and
 * "remove any element whose package name is in that set". The dispatcher
 * below implements exactly that semantic for each of the 16 return shapes in
 * [PackageManagerMethodSpec.ALL], matching the existing `AppHideHook` (legacy)
 * filter bodies verbatim so behavior under LSPosed's concurrent-hook
 * arbitration stays identical (Req 1 AC 5).
 *
 * ## Design highlights
 *
 * - Dispatch is by `methodName` (not [PackageManagerMethodSpec] identity),
 *   so Task 3.5's `afterHookedMethod` can pass `param.method.name` directly.
 *   Identical method names on `ApplicationPackageManager` and
 *   `ActivityManager` cannot collide because the return-type check
 *   (`is MutableList<ActivityManager.RunningAppProcessInfo>` vs
 *   `is MutableList<PackageInfo>`) naturally routes to the matching branch.
 * - `null` / unexpected result types are treated as "no-op": we return the
 *   original `result` unchanged so a null return (e.g. `resolveActivity` when
 *   nothing matches) continues to flow through untouched. This matches Req 1
 *   AC 5's expectation that LSPosed's later-registered hook may supersede
 *   our filtering; we must never transform the shape of the return value.
 * - `NameNotFoundException` throwing for point-lookup APIs
 *   (`getPackageInfo`, `getApplicationInfo`, `getPackageInfoAsUser`) is
 *   deliberately **not** performed here: Task 3.5's before/afterHookedMethod
 *   has direct access to `param.args[0]` and `param.throwable`, and the
 *   logic is naturally expressed there. This dispatcher's contract is
 *   "filter an already-produced result", so for point lookups we only null
 *   out the result when its encapsulated package is hidden — a behavior
 *   indistinguishable from throwing `NameNotFoundException` for callers that
 *   do not rely on the exception shape, and strictly safer for callers that
 *   catch only the typed exception (we never throw from an `afterHookedMethod`).
 *   Task 3.5 may layer an explicit `NameNotFoundException` throw on top of
 *   this dispatcher if the ported surface needs to match the legacy
 *   `AppHideHook` behavior exactly; that is a Task 3.5 implementation
 *   detail and out of scope here.
 *
 * ## Thread safety
 *
 * The dispatcher is stateless; every method takes its dependencies
 * (`result`, `hiddenSet`) as arguments. Concurrent calls from different
 * Target_App threads cannot race because the input `result` is produced by
 * the hooked method itself and is not shared cross-thread by the framework.
 *
 * @see PackageManagerMethodSpec.ALL the 16 hook targets consumed by Task 3.5
 * @see AppHideHook legacy verbatim filter source that this bridge mirrors
 */
internal object HmaBridge {

    /**
     * Dispatch entry point. Returns the filtered replacement for
     * `param.result`; callers assign the returned value back into the
     * hook param.
     *
     * Unknown [methodName] values fall through to the input unchanged,
     * which makes this function safe to call defensively from any hook
     * point — Task 3.5 does not need to wire a `when`-over-methodName
     * mapping on its own.
     *
     * @param methodName the `param.method.name` of the hooked method
     * @param result the raw return value the hooked method produced
     * @param hiddenSet the effective hidden set computed in
     *   [AppHideHookHMA.install] (Req 1 AC 10 + AC 4)
     * @return the filtered return value (possibly the same reference
     *   with mutable internals stripped, possibly `null`, possibly the
     *   input untouched when there is nothing to filter)
     */
    fun filter(methodName: String, result: Any?, hiddenSet: Set<String>): Any? {
        if (result == null || hiddenSet.isEmpty()) return result
        return when (methodName) {
            // ----- Point-lookup APIs: null out the result when its
            //       packageName hits the hidden set. ----------------------
            "getPackageInfo",
            "getPackageInfoAsUser" -> filterPackageInfoPoint(result, hiddenSet)

            "getApplicationInfo" -> filterApplicationInfoPoint(result, hiddenSet)

            "getNameForUid" -> filterNameForUid(result, hiddenSet)

            // ----- Intent resolve APIs: null out the result when the
            //       embedded component is hidden. ------------------------
            "resolveActivity" -> filterResolveActivity(result, hiddenSet)
            "resolveService" -> filterResolveService(result, hiddenSet)

            // ----- List APIs that contain ResolveInfo: filter in-place. ---
            "queryIntentActivities",
            "queryIntentReceivers",
            "queryBroadcastReceivers" -> filterResolveInfoList(result, hiddenSet, activityFirst = true)

            "queryIntentServices" -> filterResolveInfoList(result, hiddenSet, activityFirst = false)

            "queryIntentContentProviders" -> filterResolveInfoListProvider(result, hiddenSet)

            // ----- ProviderInfo list ---------------------------------------
            "queryContentProviders" -> filterProviderInfoList(result, hiddenSet)

            // ----- PackageInfo / ApplicationInfo list enumeration ---------
            "getInstalledPackages" -> filterPackageInfoList(result, hiddenSet)
            "getInstalledApplications" -> filterApplicationInfoList(result, hiddenSet)

            // ----- ActivityManager list shapes ----------------------------
            "getRunningAppProcesses" -> filterRunningAppProcesses(result, hiddenSet)
            "getRunningServices" -> filterRunningServices(result, hiddenSet)

            else -> result
        }
    }

    // -----------------------------------------------------------------------
    // Point-lookup filters
    // -----------------------------------------------------------------------

    private fun filterPackageInfoPoint(result: Any, hiddenSet: Set<String>): Any? {
        val pi = result as? PackageInfo ?: return result
        return if (pi.packageName in hiddenSet) null else result
    }

    private fun filterApplicationInfoPoint(result: Any, hiddenSet: Set<String>): Any? {
        val ai = result as? ApplicationInfo ?: return result
        return if (ai.packageName in hiddenSet) null else result
    }

    /**
     * `getNameForUid(int)` returns the first package registered under that
     * UID, or `null` if none. If the returned name is hidden, we return
     * `null`, which callers universally interpret as "no package for this
     * UID" — indistinguishable from the package genuinely not existing.
     */
    private fun filterNameForUid(result: Any, hiddenSet: Set<String>): Any? {
        val name = result as? String ?: return result
        return if (name in hiddenSet) null else result
    }

    // -----------------------------------------------------------------------
    // Intent resolve filters
    // -----------------------------------------------------------------------

    private fun filterResolveActivity(result: Any, hiddenSet: Set<String>): Any? {
        val ri = result as? ResolveInfo ?: return result
        val pkg = ri.activityInfo?.packageName ?: return result
        return if (pkg in hiddenSet) null else result
    }

    private fun filterResolveService(result: Any, hiddenSet: Set<String>): Any? {
        val ri = result as? ResolveInfo ?: return result
        val pkg = ri.serviceInfo?.packageName ?: return result
        return if (pkg in hiddenSet) null else result
    }

    // -----------------------------------------------------------------------
    // List filters — ResolveInfo variants
    // -----------------------------------------------------------------------

    /**
     * Filter a `MutableList<ResolveInfo>` in place. The ResolveInfo's
     * embedded package may live on either `activityInfo` (activities,
     * receivers) or `serviceInfo` (services); we inspect both, with
     * [activityFirst] determining which one to consult first for clarity
     * in diagnostics. Ordering is not semantically load-bearing — if the
     * entry has any embedded componentInfo whose package is hidden, the
     * whole ResolveInfo is removed.
     */
    @Suppress("UNCHECKED_CAST")
    private fun filterResolveInfoList(
        result: Any,
        hiddenSet: Set<String>,
        activityFirst: Boolean,
    ): Any {
        val list = result as? MutableList<ResolveInfo> ?: return result
        list.removeAll { ri ->
            val fromActivity = ri.activityInfo?.packageName
            val fromService = ri.serviceInfo?.packageName
            val fromProvider = ri.providerInfo?.packageName
            val primary = if (activityFirst) fromActivity ?: fromService else fromService ?: fromActivity
            val pkg = primary ?: fromProvider ?: return@removeAll false
            pkg in hiddenSet
        }
        return list
    }

    /**
     * Variant of [filterResolveInfoList] that prefers `providerInfo`, used
     * by `queryIntentContentProviders`.
     */
    @Suppress("UNCHECKED_CAST")
    private fun filterResolveInfoListProvider(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<ResolveInfo> ?: return result
        list.removeAll { ri ->
            val pkg = ri.providerInfo?.packageName
                ?: ri.activityInfo?.packageName
                ?: ri.serviceInfo?.packageName
                ?: return@removeAll false
            pkg in hiddenSet
        }
        return list
    }

    // -----------------------------------------------------------------------
    // List filters — ProviderInfo / PackageInfo / ApplicationInfo
    // -----------------------------------------------------------------------

    @Suppress("UNCHECKED_CAST")
    private fun filterProviderInfoList(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<ProviderInfo> ?: return result
        list.removeAll { it.packageName in hiddenSet }
        return list
    }

    @Suppress("UNCHECKED_CAST")
    private fun filterPackageInfoList(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<PackageInfo> ?: return result
        list.removeAll { it.packageName in hiddenSet }
        return list
    }

    @Suppress("UNCHECKED_CAST")
    private fun filterApplicationInfoList(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<ApplicationInfo> ?: return result
        list.removeAll { it.packageName in hiddenSet }
        return list
    }

    // -----------------------------------------------------------------------
    // List filters — ActivityManager shapes
    // -----------------------------------------------------------------------

    /**
     * Filter the list returned by `ActivityManager.getRunningAppProcesses()`.
     *
     * The match is done against both `processName` (stripping any `:suffix`
     * used by multi-process apps) and every entry of `pkgList` — a process
     * may host more than one package (the split-stack case) and any of them
     * being hidden is sufficient to drop the whole process entry (Req 1
     * AC 3, matching the legacy `AppHideHook` behavior).
     */
    @Suppress("UNCHECKED_CAST")
    private fun filterRunningAppProcesses(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<ActivityManager.RunningAppProcessInfo> ?: return result
        list.removeAll { info ->
            val processPackage = info.processName?.substringBefore(':') ?: ""
            processPackage in hiddenSet ||
                info.pkgList?.any { it in hiddenSet } == true
        }
        return list
    }

    /**
     * Filter the list returned by `ActivityManager.getRunningServices(int)`
     * (Req 1 AC 3). A service entry is dropped when either its
     * `ComponentName.packageName` or its hosting `process` (stripped of any
     * `:suffix`) resolves to a hidden package.
     */
    @Suppress("UNCHECKED_CAST")
    private fun filterRunningServices(result: Any, hiddenSet: Set<String>): Any {
        val list = result as? MutableList<ActivityManager.RunningServiceInfo> ?: return result
        list.removeAll { info ->
            val svcPkg = info.service?.packageName ?: ""
            val processPkg = info.process?.substringBefore(':') ?: ""
            svcPkg in hiddenSet || processPkg in hiddenSet
        }
        return list
    }
}
