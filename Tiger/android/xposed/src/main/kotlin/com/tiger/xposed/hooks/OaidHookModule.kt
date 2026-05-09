package com.tiger.xposed.hooks

import android.content.ComponentName
import android.content.Intent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * OAID Hook Intercept Module — runs inside target app processes.
 *
 * This Xposed hook module intercepts `bindService()` calls within target app processes
 * that match known OAID intent actions. When a match is detected, the intent's component
 * is redirected to Tiger's OAIDService running in the `:boot` process, which returns
 * a deterministic spoofed OAID derived from the active Profile seed.
 *
 * ## How it works
 *
 * 1. Hooks `android.app.ContextImpl.bindService()` and `bindServiceAsUser()` — the
 *    underlying implementation that all `Context.bindService()` calls route through.
 * 2. Inspects the Intent argument for known OAID intent actions or known OAID package targets.
 * 3. If matched, rewrites the Intent's component to point to Tiger's OAIDService.
 * 4. The OAIDService (task 8.3) handles the actual OAID derivation and returns the
 *    spoofed value via the appropriate AIDL binder.
 *
 * ## Unknown SDK Versions
 *
 * If a bindService call targets a known OAID package but uses an unrecognized class name
 * (indicating an unknown SDK version), the hook still redirects to Tiger's OAIDService.
 * The OAIDService will return a random valid UUID for unrecognized interfaces and log a
 * warning for diagnostic purposes.
 *
 * ## Supported OAID Intent Actions
 *
 * - `com.uodis.opendevice.OPENIDS_SERVICE` — Huawei HMS
 * - `com.heytap.openid.OPEN_ID_SERVICE` — OPPO/OnePlus/Realme
 * - `action.com.heytap.openid.OPEN_ID_SERVICE` — OPPO/OnePlus/Realme (alt)
 * - `action.com.oplus.stdid.ID_SERVICE` — Oplus standard ID
 * - `com.bun.msa.action.bindto.service` — MSA (Mobile Security Alliance)
 * - `com.bun.msa.action.start.service` — MSA (start variant)
 * - `com.samsung.android.deviceidservice.DEVICEID_SERVICE` — Samsung
 * - `com.hihonor.id.service` — Honor
 *
 * ## Supported OAID Target Packages
 *
 * - `com.huawei.hwid` — Huawei ID service
 * - `com.huawei.hms` — Huawei Mobile Services
 * - `com.heytap.openid` — OPPO/OnePlus/Realme OpenID
 * - `com.oplus.stdid` — Oplus standard ID
 * - `com.bun.msa` — MSA (Mobile Security Alliance)
 * - `com.samsung.android.deviceidservice` — Samsung Device ID
 * - `com.hihonor.id` — Honor ID
 * - `com.uodis.opendevice` — Huawei OpenDevice
 *
 * Requirements: 1.11
 */
object OaidHookModule {

    private const val TAG = "Tiger.OaidHook"

    /** Tiger's OAIDService component in the :boot process */
    private const val TIGER_PACKAGE = "com.tiger.mask"
    private const val TIGER_OAID_SERVICE_CLASS = "com.tiger.mask.oaid.OAIDService"
    private val TIGER_OAID_COMPONENT = ComponentName(TIGER_PACKAGE, TIGER_OAID_SERVICE_CLASS)

    /**
     * Fallback action used when an OAID binding is intercepted but the original action
     * is null or unrecognized. MSA is used as the default because it's the most generic
     * OAID interface (single getOAID() method, no extra parameters).
     * This ensures OAIDService.onBind() always returns a valid binder for unknown SDK versions.
     */
    private const val FALLBACK_OAID_ACTION = "com.bun.msa.action.bindto.service"

    /**
     * All known OAID intent actions that should be intercepted and redirected.
     */
    private val OAID_INTENT_ACTIONS: Set<String> = setOf(
        "com.uodis.opendevice.OPENIDS_SERVICE",
        "com.heytap.openid.OPEN_ID_SERVICE",
        "action.com.heytap.openid.OPEN_ID_SERVICE",
        "action.com.oplus.stdid.ID_SERVICE",
        "com.bun.msa.action.bindto.service",
        "com.bun.msa.action.start.service",
        "com.samsung.android.deviceidservice.DEVICEID_SERVICE",
        "com.hihonor.id.service",
    )

    /**
     * Known OAID-related package names. If a bindService targets one of these packages
     * (via component or package field), it should be redirected even without a matching action.
     */
    private val OAID_TARGET_PACKAGES: Set<String> = setOf(
        "com.huawei.hwid",
        "com.huawei.hms",
        "com.heytap.openid",
        "com.oplus.stdid",
        "com.bun.msa",
        "com.samsung.android.deviceidservice",
        "com.hihonor.id",
        "com.uodis.opendevice",
    )

    /**
     * Known OAID-related class name fragments. If a service class name contains any of these,
     * it's likely an OAID service even without a matching action.
     */
    private val OAID_CLASS_INDICATORS: List<String> = listOf(
        "OpenDeviceIdentifier",
        "OpenID",
        "MsaId",
        "MsaService",
        "DeviceIdService",
        "IdentifierService",
        "OAIDService",
        "HnOaIdService",
        "openid",
        "deviceid",
    )

    /**
     * Install the OAID hook intercept for the target package.
     *
     * Hooks `ContextImpl.bindService()` and `bindServiceAsUser()` to intercept
     * all service binding calls and redirect OAID-related ones to Tiger's OAIDService.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration (used to check if OAID spoofing is active)
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Only install if OAID spoofing is configured (honeyPot.oaid is non-empty)
        if (config.honeyPot.oaid.isEmpty()) {
            log("install: No OAID config for ${lpparam.packageName}, skipping OAID hook")
            return
        }

        hookBindService(lpparam.classLoader)
        log("install: OAID hook intercept installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // bindService Hook
    // ========================================================================

    /**
     * Hook ContextImpl.bindService() to intercept OAID service binding calls.
     *
     * We hook at the ContextImpl level because all Context.bindService() calls
     * (from Activity, Service, Application, ContextWrapper) ultimately delegate
     * to ContextImpl. This gives us a single interception point.
     *
     * Also hooks bindServiceAsUser() which is used by some system-level callers.
     */
    private fun hookBindService(classLoader: ClassLoader) {
        try {
            val contextImplClass = XposedHelpers.findClass(
                "android.app.ContextImpl",
                classLoader
            )

            // Hook bindService(Intent, ServiceConnection, int) — the primary variant
            XposedHelpers.findAndHookMethod(
                contextImplClass,
                "bindService",
                Intent::class.java,
                "android.content.ServiceConnection",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "OaidHook.bindService"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val intent = param.args[0] as? Intent ?: return
                        interceptOaidBinding(intent)
                    }
                })
            )

            log("hookBindService: ContextImpl.bindService(Intent,SC,int) hooked")
        } catch (e: Throwable) {
            logError("hookBindService: Failed to hook ContextImpl.bindService", e)
        }

        // Also hook the bindService variant with Executor (API 29+)
        try {
            val contextImplClass = XposedHelpers.findClass(
                "android.app.ContextImpl",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                contextImplClass,
                "bindService",
                Intent::class.java,
                Int::class.javaPrimitiveType,
                "java.util.concurrent.Executor",
                "android.content.ServiceConnection",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "OaidHook.bindService.Executor"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val intent = param.args[0] as? Intent ?: return
                        interceptOaidBinding(intent)
                    }
                })
            )

            log("hookBindService: ContextImpl.bindService(Intent,int,Executor,SC) hooked")
        } catch (_: NoSuchMethodError) {
            // This variant may not exist on all API levels — that's fine
        } catch (e: Throwable) {
            logError("hookBindService: Failed to hook Executor variant", e)
        }

        // Hook bindServiceAsUser (used by some system-level OAID calls)
        try {
            val contextImplClass = XposedHelpers.findClass(
                "android.app.ContextImpl",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                contextImplClass,
                "bindServiceAsUser",
                Intent::class.java,
                "android.content.ServiceConnection",
                Int::class.javaPrimitiveType,
                "android.os.UserHandle",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "OaidHook.bindServiceAsUser"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val intent = param.args[0] as? Intent ?: return
                        interceptOaidBinding(intent)
                    }
                })
            )

            log("hookBindService: ContextImpl.bindServiceAsUser() hooked")
        } catch (_: NoSuchMethodError) {
            // May not exist on all API levels
        } catch (e: Throwable) {
            logError("hookBindService: Failed to hook bindServiceAsUser", e)
        }
    }

    // ========================================================================
    // Intent Interception Logic
    // ========================================================================

    /**
     * Inspect a bindService Intent and redirect it to Tiger's OAIDService if it
     * matches known OAID intent actions or targets known OAID packages.
     *
     * The intent is modified in-place (component is rewritten). The original action
     * is preserved so that OAIDService.onBind() can route to the correct binder.
     *
     * For unknown manufacturer SDK versions (recognized package but unrecognized class),
     * the intent is still redirected. OAIDService handles unknown interfaces by returning
     * a random valid UUID and logging a warning.
     *
     * @param intent the Intent from the bindService call (modified in-place if matched)
     */
    internal fun interceptOaidBinding(intent: Intent) {
        // Strategy 1: Match by intent action
        val action = intent.action
        if (action != null && action in OAID_INTENT_ACTIONS) {
            redirectToTigerOaid(intent, "action=$action")
            return
        }

        // Strategy 2: Match by component package name
        val component = intent.component
        if (component != null) {
            val targetPackage = component.packageName
            if (targetPackage in OAID_TARGET_PACKAGES) {
                redirectToTigerOaid(intent, "component_pkg=$targetPackage")
                return
            }

            // Strategy 3: Match by class name indicators (unknown SDK version handling)
            val className = component.className
            if (OAID_CLASS_INDICATORS.any { indicator ->
                    className.contains(indicator, ignoreCase = true)
                }) {
                logWarn(
                    "Intercepting unknown OAID SDK variant: " +
                        "pkg=$targetPackage class=$className"
                )
                redirectToTigerOaid(intent, "class_indicator=$className")
                return
            }
        }

        // Strategy 4: Match by intent package field
        val intentPackage = intent.`package`
        if (intentPackage != null && intentPackage in OAID_TARGET_PACKAGES) {
            redirectToTigerOaid(intent, "intent_pkg=$intentPackage")
            return
        }
    }

    /**
     * Redirect the intent to Tiger's OAIDService.
     *
     * Preserves the original action (needed by OAIDService.onBind() for routing)
     * and stores original component info as extras for diagnostic purposes.
     *
     * If the original action is null or not a recognized OAID action, sets a fallback
     * action (MSA) so that OAIDService.onBind() can still return a valid binder.
     * This handles unknown manufacturer SDK versions by ensuring a valid UUID is returned.
     *
     * @param intent the intent to redirect (modified in-place)
     * @param matchReason human-readable reason for the match (for logging)
     */
    private fun redirectToTigerOaid(intent: Intent, matchReason: String) {
        val originalComponent = intent.component
        val originalAction = intent.action

        try {
            // Rewrite component to Tiger's OAIDService
            intent.component = TIGER_OAID_COMPONENT

            // Store original info as extras for OAIDService diagnostics
            if (originalAction != null) {
                intent.putExtra("ORIGIN_ACTION", originalAction)
            }
            if (originalComponent != null) {
                intent.putExtra("ORIGIN_PACKAGE", originalComponent.packageName)
                intent.putExtra("ORIGIN_CLASS", originalComponent.className)
            }

            // If the action is null or not recognized by OAIDService, set a fallback action
            // so that OAIDService.onBind() returns a valid binder (MSA as default).
            // This handles unknown manufacturer SDK versions per Requirement 1.11.
            if (intent.action == null || intent.action !in OAID_INTENT_ACTIONS) {
                intent.action = FALLBACK_OAID_ACTION
                logWarn(
                    "Unknown OAID action (original=$originalAction), " +
                        "using fallback action for valid UUID response"
                )
            }

            log("Redirected OAID binding: $matchReason → ${TIGER_OAID_COMPONENT.flattenToShortString()}")
        } catch (e: Throwable) {
            // If redirect fails, restore original component to avoid breaking the app
            logError("Failed to redirect OAID binding ($matchReason), restoring original", e)
            try {
                intent.component = originalComponent
            } catch (_: Throwable) {
                // Best effort restoration
            }
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logWarn(message: String) {
        XposedBridge.log("[$TAG] WARN: $message")
    }

    private fun logError(message: String, throwable: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message")
        XposedBridge.log(throwable)
    }
}
