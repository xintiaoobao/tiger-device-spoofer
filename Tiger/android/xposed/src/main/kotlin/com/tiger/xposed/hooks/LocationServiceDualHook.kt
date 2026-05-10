// =============================================================================
// MODULE BOUNDARY ASSERTION (Tiger-Panda-Parity Req 4 AC 9)
// =============================================================================
// This module MUST NOT Hook `android.location.LocationManager` or any
// `GnssStatus.Callback` / related client-side GNSS APIs. Those surfaces are
// the exclusive territory of `LocationMaskHook` (the Target_App-process
// client-side counterpart).
//
// This file's responsibility is strictly confined to the `system_server`
// process (`pkg == "android"`) and to service classes under
// `com.android.server.LocationManagerService` / `com.android.server.location.
// LocationManagerService` (+ their inner classes). Any future edit that adds
// `findClass("android.location.LocationManager")` /
// `XposedHelpers.findAndHookMethod(LocationManager.class, ...)` / references
// to `GnssStatus` / `GnssStatus.Callback` in *code* (not comments) violates
// the non-overlap invariant and will double-hook with LocationMaskHook —
// reject such changes at review time.
//
// ALLOWED: the `LocationManager.GPS_PROVIDER` / `NETWORK_PROVIDER` /
// `PASSIVE_PROVIDER` constant strings are fine — we only consume the
// constant values (plain `String`s) to populate return values and build
// `Location(provider)` objects; we do not hook the `LocationManager` class.
// =============================================================================
package com.tiger.xposed.hooks

import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.LocationMaskConfig
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Method

/**
 * LocationManagerService dual-namespace spoofing — server-side counterpart of
 * [LocationMaskHook] (Tiger-Panda-Parity Requirement 4, design.md §3.4).
 *
 * ## Scope
 *
 * Unlike [LocationMaskHook], which hooks client-side `android.location.*` APIs
 * inside every Target_App process, this module runs **only inside the
 * `system_server` process** (`pkg == "android"`) and targets the two possible
 * namespaces of `LocationManagerService`:
 *
 * | Namespace | Class                                                      | Android version |
 * |-----------|------------------------------------------------------------|-----------------|
 * | v1        | `com.android.server.LocationManagerService`                | ≤ 10            |
 * | v2        | `com.android.server.location.LocationManagerService`       | ≥ 11            |
 *
 * Per Req 4 AC 2, both namespaces are probed unconditionally at install time —
 * we do **not** gate the probe on `Build.VERSION.SDK_INT` so that OEMs that
 * retain the legacy class on newer ROMs (or backport the new one to older
 * ones) are still covered. A missing namespace is silently skipped; only if
 * **both** are missing do we emit a warning and abort (Req 4 AC 6).
 *
 * ## Non-overlap with [LocationMaskHook]
 *
 * Per Req 4 AC 9, this module covers system_server service classes only; it
 * MUST NOT register hooks on client-side `LocationManager` / `GnssStatus` etc.
 * The Target_App-side early return (`lpparam.packageName != "android"`)
 * enforces this invariant at the install-entry level.
 *
 * ## Status
 *
 * This file implements Tasks 7.1 (skeleton), 7.2 (dual-namespace probing)
 * and 7.3 (per-method / per-overload main-class hooks). The inner-class
 * `$Receiver.onLocationChanged` parameter-replacement (Req 4 AC 5) and the
 * v2-only `$LocationProviderManager` coverage (design.md §3.4) are the
 * concern of Tasks 7.4 / 7.5 and are not wired up here yet.
 */
object LocationServiceDualHook {

    private const val TAG = "Tiger.LocServiceDual"

    /**
     * Fully-qualified class names of the two `LocationManagerService`
     * namespaces Tiger supports. Order is historical (v1 → v2); probing
     * order in Task 7.2 is required to be unconditional per Req 4 AC 2,
     * so iteration order here is non-semantic.
     */
    val NAMESPACES: List<String> = listOf(
        "com.android.server.LocationManagerService",           // v1 — Android ≤ 10
        "com.android.server.location.LocationManagerService"   // v2 — Android ≥ 11
    )

    /**
     * The 9 service methods Task 7 registers on every present namespace
     * (Req 4 AC 3). Overload resolution is deferred to Task 7.3 — the
     * strings here are method names only.
     *
     * Inner-class targets (`$Receiver.onLocationChanged`, v2-only
     * `$LocationProviderManager.*`) are handled by separate helpers and
     * are **not** listed here.
     */
    val METHODS: List<String> = listOf(
        "getLastKnownLocation",
        "getLastLocation",
        "getCurrentLocation",
        "getBestProvider",
        "getProvider",
        "getProviders",
        "isProviderEnabled",
        "isProviderEnabledForUser",
        "getLocations"
    )

    /**
     * Install entry point invoked from [com.tiger.xposed.Main.installSystemServerHooks].
     *
     * Guards (in evaluation order):
     * 1. Process scope — only run inside `system_server` (`pkg == "android"`);
     *    Target_App processes already hit [LocationMaskHook] on the client
     *    side and MUST NOT double-hook (Req 4 AC 9).
     * 2. Per-app category gate — `perApp?.locationEnabled != false` mirrors
     *    the identical gate applied to [LocationMaskHook] in `Main.kt`
     *    (Req 4 AC 10). The `perApp` lookup uses `"android"` as the package
     *    key, matching the behavior of every other hook module when
     *    consulting per-app overrides from system processes.
     * 3. Configured-location check — replicate the
     *    "`latitude == 0.0 && longitude == 0.0` means unconfigured" gate
     *    from [LocationMaskHook.install], so that Profiles without any
     *    location spoofing parameters do not pay the cost of installing
     *    system_server hooks (see `LocationMaskHook.kt` install entry).
     *
     * When any guard fails, the method returns without registering hooks.
     * When all guards pass, Task 7.2 onward will take over (see TODO).
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Guard 1: system_server-only (Req 4 AC 9 non-overlap with LocationMaskHook)
        if (lpparam.packageName != "android") return

        // Guard 2: per-app category gate (Req 4 AC 10)
        val perApp = config.getPerAppRule(lpparam.packageName)
        if (perApp?.locationEnabled == false) {
            log("install: locationEnabled=false for ${lpparam.packageName}, skipping")
            return
        }

        // Guard 3: location configured — replicate LocationMaskHook's
        // lat/lng-both-zero means unconfigured convention
        val locationConfig = config.location
        if (locationConfig.latitude == 0.0 && locationConfig.longitude == 0.0) {
            log("install: No location config for ${lpparam.packageName}, skipping")
            return
        }

        // Task 7.2 (Req 4 AC 2): unconditional dual-namespace probing. We
        // iterate [NAMESPACES] in declaration order (v1 → v2) and call
        // `XposedHelpers.findClass` for every entry regardless of
        // `Build.VERSION.SDK_INT`; OEM forks sometimes retain the legacy class
        // on newer ROMs or backport the new one to older ones, so gating the
        // probe on SDK level would silently miss those devices.
        //
        // Each `ClassNotFoundError` is swallowed per-namespace — a missing
        // namespace is expected on most devices (one of the two is always
        // absent on stock AOSP) and does **not** constitute a hook failure by
        // the classification in design.md §6.1 / Req 4 AC 6-7. Per-method
        // signature mismatches that *do* warrant CrashReportBridge reports are
        // the concern of Task 7.3, not of class-level probing. `LinkedHashMap`
        // preserves the v1 → v2 iteration order so downstream method
        // registration sees the legacy namespace first, matching the ordering
        // contract called out in design.md §3.4.
        val foundClasses: MutableMap<String, Class<*>> = LinkedHashMap()
        for (namespace in NAMESPACES) {
            val cls: Class<*> = try {
                XposedHelpers.findClass(namespace, lpparam.classLoader)
            } catch (_: XposedHelpers.ClassNotFoundError) {
                // AC 6 restricts the warning + module-skip to the *both
                // missing* case; a single missing namespace is the normal path
                // on any given Android version and only deserves a debug line.
                log("install: namespace $namespace not present, continuing")
                continue
            }
            foundClasses[namespace] = cls
        }

        // Req 4 AC 6: only when *both* namespaces are missing do we emit a
        // warning and abort. This path is not expected on Android 10-15 stock
        // builds — if we ever hit it we want the log line to show up in
        // `logcat -s Xposed` so the user can file a bug. Deliberately no
        // `CrashReportBridge.reportHookException` call here: the acceptance
        // criteria treat "no LocationManagerService class at all" as a
        // class-level absence (silent skip territory) rather than a hook
        // registration failure, consistent with the design.md §6.1 rule
        // "class missing → silent, method signature mismatch → report".
        if (foundClasses.isEmpty()) {
            XposedBridge.log(
                "[$TAG] both LocationManagerService namespaces missing, skip module"
            )
            return
        }

        // Task 7.3 (Req 4 AC 3, 4, 7, 8) — iterate every discovered namespace
        // and register a HotSwappableHook on every overload of every method in
        // [METHODS]. Per design.md §3.4 and the task spec:
        //
        //   - Overload enumeration uses `cls.declaredMethods.filter { name }`
        //     (same pattern as SubscriptionTripleHook.registerOverloadHook) so
        //     that inherited-only methods on stub parents are *not* re-hooked
        //     here; LocationManagerService implementations declare these
        //     methods directly in v1 and v2.
        //   - Each `XposedBridge.hookMethod` is wrapped in its own try/catch.
        //     `NoSuchMethodError` and any other `Throwable` during registration
        //     route to `CrashReportBridge.reportHookException` (Req 4 AC 7)
        //     and continue with the next overload — one bad signature must
        //     not abort sibling methods or the other namespace.
        //   - Inside the handler, `buildFakeLocation` failures likewise route
        //     to CrashReportBridge and leave `param.result` unchanged so the
        //     real system value passes through (safer than a half-built
        //     Location, mirroring SubscriptionTripleHook's SKIP_RESULT
        //     convention).
        //   - `getCurrentLocation` is the only `void`-returning method; it is
        //     handled in `beforeHookedMethod` with `returnEarly = true` so the
        //     supplied Consumer<Location> fires with the fake Location and
        //     the original implementation never runs.
        //
        // Per-app category gating and "configured location" gating were
        // already applied above (guards 2 and 3), so every registration below
        // is authorized to run.
        val pkg = lpparam.packageName
        for ((fqn, cls) in foundClasses) {
            for (methodName in METHODS) {
                registerMethodHooks(pkg, fqn, cls, methodName, locationConfig)
            }

            // Task 7.4 (Req 4 AC 5): inner-class `$Receiver.onLocationChanged`
            // input replacement. Applies to both v1 and v2 namespaces — both
            // carry a `$Receiver` per the namespace table in design.md §3.4.
            hookReceiverInnerClass(pkg, fqn, lpparam.classLoader, locationConfig)

            // Task 7.5: v2-only `$LocationProviderManager` inner class hooks.
            // v1's analogous inner class is `$LocationProvider` (not a query
            // surface; see design.md §3.4 namespace table) — we deliberately
            // limit `$LocationProviderManager` to the v2 namespace here.
            if (fqn == "com.android.server.location.LocationManagerService") {
                hookProviderManager(pkg, fqn, lpparam.classLoader, locationConfig)
            }
        }

        log(
            "install: probed namespaces for $pkg, " +
                "${foundClasses.size}/${NAMESPACES.size} present " +
                "(${foundClasses.keys.joinToString(", ")}), method hooks registered"
        )
    }

    // ========================================================================
    // Task 7.3 — per-method / per-overload registration
    // ========================================================================

    /**
     * Register a `HotSwappableHook` on every overload of `[cls].[methodName]`.
     *
     * Per Req 4 AC 3 we enumerate overloads via `declaredMethods.filter`
     * rather than guessing parameter types — the signatures of
     * `LocationManagerService` methods drift across Android versions (e.g.
     * `getLastLocation` has taken `String`, `LocationRequest`, and
     * `LocationRequest + String + String + int` overloads across 10 → 15),
     * and enumerating the actually-declared overloads is the only correct
     * way to cover them all.
     *
     * Zero matches is *not* reported to `CrashReportBridge`: it just means
     * this particular method name is absent on this namespace (e.g.
     * `getLocations` only exists on some OEM forks). Per design.md §6.1 the
     * "method absent on this class" condition is a silent-skip condition —
     * only a **present** method whose signature mismatches counts as a hook
     * failure.
     */
    private fun registerMethodHooks(
        pkg: String,
        fqn: String,
        cls: Class<*>,
        methodName: String,
        config: LocationMaskConfig,
    ) {
        val overloads = cls.declaredMethods.filter { it.name == methodName }
        if (overloads.isEmpty()) {
            // Silent: method absent on this namespace is a normal condition.
            return
        }

        for (method in overloads) {
            registerOverloadHook(pkg, fqn, cls, methodName, method, config)
        }
    }

    /**
     * Register a single overload with a `HotSwappableHook` wrapper (Req 4 AC 8).
     *
     * Error routing matches [SubscriptionTripleHook] and Req 4 AC 7:
     *
     * - `NoSuchMethodError` / any `Throwable` from `XposedBridge.hookMethod`
     *   → `CrashReportBridge.reportHookException` + continue.
     * - Handler body failures (e.g. `Location` construction throws, Consumer
     *   reflection throws) → `CrashReportBridge` + leave `param.result`
     *   unchanged (pass through the original system value rather than a
     *   half-built spoof).
     */
    private fun registerOverloadHook(
        pkg: String,
        fqn: String,
        cls: Class<*>,
        methodName: String,
        method: Method,
        config: LocationMaskConfig,
    ) {
        val targetMethod = "$fqn.$methodName${method.parameterSignature()}"
        try {
            val hook = HotSwappableHook(object : HookHandler() {
                override val handlerName: String = "LocServiceDual.${cls.simpleName}.$methodName"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    // `getCurrentLocation` has a void return and delivers the
                    // result via a `Consumer<Location>` argument — we must
                    // fulfil the contract in `before` and return early so the
                    // original implementation never runs.
                    if (methodName == "getCurrentLocation") {
                        try {
                            if (dispatchGetCurrentLocation(param, method, config)) {
                                // Setting `param.result` internally flips the
                                // package-private `returnEarly` field via
                                // MethodHookParam.setResult(Object), so direct
                                // access to `returnEarly` (which is not visible
                                // to Kotlin against api:82) is not required.
                                param.result = null
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log(
                                "[$TAG] getCurrentLocation dispatch failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                            CrashReportBridge.reportHookException(
                                t,
                                hookClass = "LocationServiceDualHook",
                                targetMethod = targetMethod,
                                targetPackage = pkg,
                            )
                        }
                    }
                }

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    if (methodName == "getCurrentLocation") {
                        // Already handled in `before` when dispatch succeeded;
                        // if it failed we intentionally let the original flow
                        // through unchanged.
                        return
                    }
                    try {
                        val spoofed = computeReturnValue(methodName, method, param, config)
                        if (spoofed !== SKIP_RESULT) {
                            param.result = spoofed
                        }
                    } catch (t: Throwable) {
                        // Per task spec: Location reflection construction
                        // failure → CrashReportBridge + leave param.result
                        // unchanged. Applies to every other per-method branch
                        // as well (safer than half-fabricated value).
                        XposedBridge.log(
                            "[$TAG] spoof failed for $targetMethod: " +
                                "${t.javaClass.simpleName}: ${t.message}"
                        )
                        CrashReportBridge.reportHookException(
                            t,
                            hookClass = "LocationServiceDualHook",
                            targetMethod = targetMethod,
                            targetPackage = pkg,
                        )
                    }
                }
            })
            XposedBridge.hookMethod(method, hook)
        } catch (e: NoSuchMethodError) {
            // Req 4 AC 7 — signature mismatch is a hook failure, report + continue.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LocationServiceDualHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        } catch (e: Throwable) {
            // Cross-cutting constraint 5 — isolate hookMethod() failures so
            // one broken overload does not cascade through the module.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LocationServiceDualHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        }
    }

    // ========================================================================
    // Per-method dispatch
    // ========================================================================

    /**
     * Sentinel returned by [computeReturnValue] when the method name is
     * known to us but runtime conditions make spoofing impossible; caller
     * leaves `param.result` unchanged (the real system value passes through).
     *
     * A singleton `Any()` is used instead of `null` because `null` is a
     * valid spoofed return for some methods (e.g. `getProvider(String)`).
     */
    private val SKIP_RESULT: Any = Any()

    /**
     * Compute the spoofed return value for a non-void method, given its
     * runtime `MethodHookParam`. Throws on reflection/construction failure;
     * the caller in [registerOverloadHook] routes those exceptions through
     * `CrashReportBridge` and preserves `param.result`.
     */
    private fun computeReturnValue(
        methodName: String,
        method: Method,
        param: XC_MethodHook.MethodHookParam,
        config: LocationMaskConfig,
    ): Any? {
        return when (methodName) {
            "getLastKnownLocation", "getLastLocation" -> buildFakeLocation(config)

            "getBestProvider" -> LocationManager.GPS_PROVIDER

            "getProviders" -> {
                // Some overloads return List<String>, others String[] — pick
                // the shape that matches the declared return type so the
                // caller does not ClassCastException.
                val returnType = method.returnType
                val providers = listOf(
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER,
                    "fused",
                )
                when {
                    returnType.isArray && returnType.componentType == String::class.java ->
                        providers.toTypedArray()
                    List::class.java.isAssignableFrom(returnType) -> providers
                    else -> providers
                }
            }

            "getProvider" -> {
                // Constructing a valid `android.location.LocationProvider`
                // requires access to package-private internals (and on newer
                // APIs `ProviderProperties`) which is too brittle to do
                // portably. Fall back to the original `param.result` — we
                // skip spoofing rather than crash the system_server. This
                // branch intentionally returns SKIP_RESULT (not `null`),
                // because `null` already has meaning ("provider not found")
                // which we do not want to fabricate.
                SKIP_RESULT
            }

            "isProviderEnabled", "isProviderEnabledForUser" -> {
                val requested = param.args.firstOrNull() as? String
                when (requested) {
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    "fused" -> true
                    // Unknown provider name — preserve the real answer.
                    else -> SKIP_RESULT
                }
            }

            "getLocations" -> {
                // Some vendors define `getLocations` returning Location[]
                // (single-element array containing fake location). If the
                // declared return type is not an array (unexpected), fall
                // back to skipping so we do not break the caller.
                val returnType = method.returnType
                if (returnType.isArray && returnType.componentType == Location::class.java) {
                    val arr = ReflectArray.newInstance(Location::class.java, 1) as Array<*>
                    @Suppress("UNCHECKED_CAST")
                    (arr as Array<Any?>)[0] = buildFakeLocation(config)
                    arr
                } else {
                    SKIP_RESULT
                }
            }

            // `getCurrentLocation` is void — dispatched in beforeHookedMethod,
            // should not reach here.
            "getCurrentLocation" -> SKIP_RESULT

            else -> SKIP_RESULT
        }
    }

    /**
     * `getCurrentLocation` (API 30+) is a void method whose result is
     * delivered via a `Consumer<Location>` argument. We scan `param.args`
     * for the Consumer, invoke `accept(fakeLocation)` via reflection, and
     * tell the caller (via return value) that the dispatch succeeded so
     * `returnEarly = true` can be applied.
     *
     * Returns `false` when no Consumer argument is found — in that case the
     * original method is allowed to run, which is the safe fallback for
     * unexpected overloads.
     *
     * Consumer is invoked synchronously via reflection. If the overload
     * also provides an `Executor` we *could* dispatch through it, but
     * synchronous delivery is observationally indistinguishable for callers
     * that just want the Location and matches the behavior in
     * [LocationMaskHook.hookGetCurrentLocation] when the executor path
     * fails.
     */
    private fun dispatchGetCurrentLocation(
        param: XC_MethodHook.MethodHookParam,
        method: Method,
        config: LocationMaskConfig,
    ): Boolean {
        // Find the Consumer arg — `java.util.function.Consumer` is the
        // canonical type; on older AndroidX surfaces it may appear as a
        // different Consumer interface, so we match by simpleName too.
        val consumerArg = param.args.firstOrNull { arg ->
            arg != null && isConsumer(arg.javaClass)
        } ?: return false

        val fakeLocation = buildFakeLocation(config)

        // Reflectively invoke Consumer.accept(Object). Using getMethod (not
        // getDeclaredMethod) so we walk inherited interfaces — Consumer is
        // typically implemented by a lambda whose synthetic class declares
        // `accept` directly, but we must not rely on that.
        val accept = consumerArg.javaClass.methods.firstOrNull {
            it.name == "accept" && it.parameterTypes.size == 1
        } ?: return false
        accept.isAccessible = true
        accept.invoke(consumerArg, fakeLocation)
        return true
    }

    private fun isConsumer(cls: Class<*>): Boolean {
        // Walk interfaces; java.util.function.Consumer is the expected type
        // across AOSP 10-15.
        if (cls.name == "java.util.function.Consumer") return true
        for (iface in cls.interfaces) {
            if (iface.name == "java.util.function.Consumer") return true
        }
        val superCls = cls.superclass
        return superCls != null && superCls != Any::class.java && isConsumer(superCls)
    }

    // ========================================================================
    // Fake Location builder
    // ========================================================================

    /**
     * Build an `android.location.Location` populated from [config].
     *
     * This module only runs inside `system_server` (the `"android"` package),
     * where the Android framework is fully loaded, so we can use
     * `android.location.Location` directly without the reflection dance
     * [LocationMaskHook.buildSpoofedLocation] uses for some fields — the
     * reflection there is driven by other considerations (e.g. accessing
     * `mExtras`), not by class availability. For the system_server surface
     * we only need the well-known public setters.
     *
     * Provider is `gps` to match [computeReturnValue]'s `getBestProvider`
     * answer — apps that call `getBestProvider` and then
     * `getLastKnownLocation` with that result should see a location tagged
     * with the same provider string.
     */
    private fun buildFakeLocation(config: LocationMaskConfig): Location {
        val loc = Location(LocationManager.GPS_PROVIDER)
        loc.latitude = config.latitude
        loc.longitude = config.longitude
        loc.altitude = config.altitude
        loc.accuracy = config.accuracy
        loc.speed = config.speed
        loc.bearing = config.bearing
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            loc.verticalAccuracyMeters = config.verticalAccuracy
            loc.speedAccuracyMetersPerSecond = config.accuracy * 0.5f
            loc.bearingAccuracyDegrees = 10f
        }

        // `satellites` extras: apps (and the GNSS subsystem) probe this
        // value to decide whether a fix is "solid". 12 is the default per
        // LocationMaskConfig.satelliteCount.
        val extras = Bundle()
        extras.putInt("satellites", config.satelliteCount)
        loc.extras = extras

        return loc
    }

    // ========================================================================
    // Task 7.4 — inner-class `$Receiver.onLocationChanged` input replacement
    // ========================================================================

    /**
     * Hook `onLocationChanged(Location)` on the `$Receiver` inner class of
     * the given namespace (Req 4 AC 5).
     *
     * The semantic difference from the main-class hooks in
     * [registerMethodHooks] is **result replacement vs input replacement**:
     * `LocationManagerService$Receiver` is the Binder-side proxy that
     * receives `Location` callbacks from the GNSS engine and forwards them
     * upward to clients; by swapping `param.args[0]` in `beforeHookedMethod`
     * we make the real-device fix invisible to every downstream consumer
     * that receives it via this receiver (design.md §3.4 inner-class table,
     * Req 4 AC 5 "入参替换").
     *
     * Error routing follows Req 4 AC 7 plus the design.md §3.4 exception:
     *
     * - `$Receiver` class absent on this namespace → silent skip via
     *   `XposedHelpers.ClassNotFoundError`. Both v1 and v2 *normally* have
     *   this inner class, but OEM forks or future API removals may drop it,
     *   and the class-absent path is explicitly silent per design.md §6.1.
     * - `hookMethod`-time `NoSuchMethodError` / other `Throwable` →
     *   `CrashReportBridge.reportHookException` + continue (same
     *   registration-site policy as the main-class hooks).
     * - **Handler-body reflection failures** (e.g. `buildFakeLocation`
     *   throws) → `XposedBridge.log` warning + leave `param.args[0]`
     *   unchanged. This is the design.md §3.4 "入参替换失败等同于未施加
     *   伪装，不构成模块失败" exception: a failed input replacement falls
     *   back to passing the real Location through, which is functionally
     *   worse than a successful spoof but strictly better than blocking the
     *   callback chain in `system_server`.
     */
    private fun hookReceiverInnerClass(
        pkg: String,
        namespaceFqn: String,
        classLoader: ClassLoader,
        config: LocationMaskConfig,
    ) {
        val receiverFqn = "$namespaceFqn\$Receiver"
        val receiverCls: Class<*> = try {
            XposedHelpers.findClass(receiverFqn, classLoader)
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Silent skip per design.md §6.1 — an absent inner class is a
            // normal condition on some OEM forks and does not constitute a
            // hook failure. The outer namespace being present tells us
            // nothing about whether this specific inner class exists.
            log("hookReceiverInnerClass: $receiverFqn absent, skipping")
            return
        }

        // Match every overload named `onLocationChanged` whose first
        // parameter is assignable to `Location`. Historically the receiver
        // declares the single-arg `onLocationChanged(Location)` form; API 30+
        // added `onLocationChanged(List<Location>)` in parallel on some
        // surfaces. We hook both shapes so a single-Location vs
        // batched-update overload split does not leak the real fix.
        val overloads = receiverCls.declaredMethods.filter {
            it.name == "onLocationChanged" && it.parameterTypes.isNotEmpty()
        }
        if (overloads.isEmpty()) {
            log("hookReceiverInnerClass: no onLocationChanged overloads on $receiverFqn")
            return
        }

        for (method in overloads) {
            registerReceiverOverload(pkg, receiverFqn, method, config)
        }
    }

    private fun registerReceiverOverload(
        pkg: String,
        receiverFqn: String,
        method: Method,
        config: LocationMaskConfig,
    ) {
        val targetMethod = "$receiverFqn.${method.name}${method.parameterSignature()}"
        try {
            val hook = HotSwappableHook(object : HookHandler() {
                override val handlerName: String = "LocServiceDual.Receiver.${method.name}"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    // Req 4 AC 5: swap the *input* Location for the fake one
                    // before the receiver's body runs. Done in `before` so
                    // that whatever the receiver body does with
                    // `args[0]` (dispatch to clients, cache it, log it,
                    // anything) sees the spoofed value, not the real one.
                    try {
                        val args = param.args
                        if (args == null || args.isEmpty()) return
                        val current = args[0] ?: return
                        // Single-Location overload: drop in a spoofed Location.
                        if (current is Location) {
                            args[0] = buildFakeLocation(config)
                            return
                        }
                        // Batched overload: List<Location> → replace every
                        // element with an independent fake so callers that
                        // iterate the batch still see spoofed fixes.
                        if (current is List<*>) {
                            val spoofed = ArrayList<Location>(current.size)
                            for (element in current) {
                                if (element is Location) {
                                    spoofed.add(buildFakeLocation(config))
                                }
                            }
                            if (spoofed.isNotEmpty()) {
                                args[0] = spoofed
                            }
                        }
                    } catch (t: Throwable) {
                        // Design.md §3.4 exception: handler-body reflection
                        // failure on the receiver input path is logged but
                        // does not trigger CrashReportBridge — a failed
                        // input replacement silently degrades to "no
                        // spoofing on this callback", which is strictly
                        // better than a broken receiver chain in
                        // system_server (Req 4 AC 7 + design.md §3.4).
                        XposedBridge.log(
                            "[$TAG] receiver input replace failed for $targetMethod: " +
                                "${t.javaClass.simpleName}: ${t.message}"
                        )
                    }
                }
            })
            XposedBridge.hookMethod(method, hook)
        } catch (e: NoSuchMethodError) {
            // Registration-time signature mismatch is still a hook failure
            // per Req 4 AC 7 — report and continue with the next overload.
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LocationServiceDualHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        } catch (e: Throwable) {
            CrashReportBridge.reportHookException(
                e,
                hookClass = "LocationServiceDualHook",
                targetMethod = targetMethod,
                targetPackage = pkg,
            )
        }
    }

    // ========================================================================
    // Task 7.5 — v2-only `$LocationProviderManager` inner class hooks
    // ========================================================================

    /**
     * Hook location-query methods on the v2-only inner class
     * `com.android.server.location.LocationManagerService$LocationProviderManager`
     * (design.md §3.4 — v1's analogous `$LocationProvider` is not a query
     * surface and is intentionally not covered here).
     *
     * The method-name set is the same [METHODS] table used for the outer
     * class: design.md §3.4 explicitly states the inner class reuses the
     * outer dispatch table. Availability varies by Android version, so we
     * enumerate `cls.declaredMethods` once and reuse [registerMethodHooks]
     * — the helper already handles the "method absent on this class is a
     * silent skip" semantics (methods with zero overloads fall out of the
     * filter with no log spam).
     *
     * Errors follow the same routing as the main-class hooks:
     *
     * - Class absent → silent skip (not every v2 build declares this inner
     *   class; in particular early Android 11 dev previews split the
     *   LocationProviderManager into a top-level class that lives under a
     *   different FQN, which is fine — we just skip here).
     * - Method registration failures → `CrashReportBridge` + continue via
     *   [registerOverloadHook].
     */
    private fun hookProviderManager(
        pkg: String,
        namespaceFqn: String,
        classLoader: ClassLoader,
        config: LocationMaskConfig,
    ) {
        val providerManagerFqn = "$namespaceFqn\$LocationProviderManager"
        val providerManagerCls: Class<*> = try {
            XposedHelpers.findClass(providerManagerFqn, classLoader)
        } catch (_: XposedHelpers.ClassNotFoundError) {
            log("hookProviderManager: $providerManagerFqn absent, skipping")
            return
        }

        // Reuse the outer-class dispatch table per design.md §3.4. The
        // declaredMethods filter in registerMethodHooks will already drop
        // any method name not present on LocationProviderManager (e.g. it
        // typically has `getLastLocation` / `isProviderEnabled` but not
        // `getBestProvider`, which belongs on the service orchestrator, not
        // the per-provider manager).
        for (methodName in METHODS) {
            registerMethodHooks(pkg, providerManagerFqn, providerManagerCls, methodName, config)
        }

        log("hookProviderManager: registered for $providerManagerFqn")
    }

    // ========================================================================
    // Diagnostic helpers
    // ========================================================================

    /**
     * Compact parameter signature for log / CrashReport diagnostics, e.g.
     * `"(int)"` for `getProvider(int)` or `"()"` for the no-arg overload.
     * The full JNI descriptor is overkill for a human-readable hook name.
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
