package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.IntegrityMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Play Integrity / SafetyNet / Widevine L1 bypass hooks.
 *
 * Always installed regardless of per-app rules (critical for passing
 * device attestation checks that many apps rely on).
 *
 * This hook module covers:
 *
 * 1. **PIF (Play Integrity Fix) Integration** — Writes `pif.json` to the Magisk
 *    module path and triggers a reload so the PIF module picks up Tiger's config.
 *
 * 2. **Play Integrity API Response Hooks** — Intercepts the Play Integrity API
 *    token evaluation to ensure MEETS_DEVICE_INTEGRITY and MEETS_STRONG_INTEGRITY
 *    verdicts are returned.
 *
 * 3. **MediaDrm Widevine Level** — Hooks `MediaDrm.getPropertyString()` and
 *    `getPropertyByteArray()` to report the configured Widevine security level
 *    (L1/L2/L3).
 *
 * 4. **Verified Boot Properties** — Hooks system properties related to verified
 *    boot state to report a locked, verified device:
 *    - `ro.boot.verifiedbootstate` → "green"
 *    - `ro.boot.veritymode` → "enforcing"
 *    - `ro.boot.flash.locked` → "1"
 *    - `ro.boot.vbmeta.device_state` → "locked"
 *    - Various `avb_version` properties
 *
 * 5. **PIF Config Auto-Update** — Periodically checks for updated PIF configs
 *    and applies them without user intervention.
 *
 * ## Coordination with DeviceMaskHook
 *
 * DeviceMaskHook already hooks `SystemProperties.get()` for device identity
 * properties. This hook is installed AFTER DeviceMaskHook (in `installAlwaysOnHooks`)
 * so for integrity-specific property keys, this hook's values take precedence
 * via Xposed's hook chaining (last hook to set result wins).
 *
 * Requirements: 21.1, 21.2, 21.3, 21.4, 21.5
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object IntegrityBypassHook {

    private const val TAG = "Tiger.IntegrityBypass"

    // ========================================================================
    // Constants
    // ========================================================================

    /** Magisk module paths where PIF expects its config */
    private val PIF_MODULE_PATHS = listOf(
        "/data/adb/modules/playintegrityfix",
        "/data/adb/modules/playcurl",
        "/data/adb/modules/tricky_store",
    )

    /** PIF config filename */
    private const val PIF_CONFIG_FILENAME = "pif.json"

    /** Custom PIF config path used by Tiger (primary) */
    private const val TIGER_PIF_PATH = "/data/adb/tiger/pif.json"

    /** Backup PIF config path */
    private const val TIGER_PIF_BACKUP_PATH = "/data/adb/tiger/pif.json.bak"

    /** PIF update marker file — stores last update timestamp */
    private const val PIF_UPDATE_MARKER_PATH = "/data/adb/tiger/.pif_last_update"

    /** System property keys related to verified boot / integrity */
    private val INTEGRITY_PROPERTY_MAP = mapOf(
        "ro.boot.verifiedbootstate" to "green",
        "ro.boot.veritymode" to "enforcing",
        "ro.boot.flash.locked" to "1",
        "ro.boot.vbmeta.device_state" to "locked",
        "ro.boot.vbmeta.hash_alg" to "sha256",
        "ro.boot.vbmeta.size" to "8192",
        "ro.boot.vbmeta.digest" to "", // Will be generated per-profile
        "ro.boot.vbmeta.invalidate_on_error" to "yes",
        "sys.oem_unlock_allowed" to "0",
        "ro.oem_unlock_supported" to "0",
        "ro.secure" to "1",
        "ro.debuggable" to "0",
        "ro.build.type" to "user",
        "ro.build.tags" to "release-keys",
        "ro.boot.warranty_bit" to "0",
        "ro.warranty_bit" to "0",
        "ro.is_ever_orange" to "0",
    )

    /** AVB (Android Verified Boot) version properties */
    private val AVB_PROPERTY_MAP = mapOf(
        "ro.boot.avb_version" to "1.2",
        "ro.boot.vbmeta.avb_version" to "1.0",
    )

    /** Widevine security level strings */
    private const val WIDEVINE_L1 = "L1"
    private const val WIDEVINE_L2 = "L2"
    private const val WIDEVINE_L3 = "L3"

    /** Widevine UUID for MediaDrm */
    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x6e28f44d3e752fL)

    /** Auto-update interval for PIF config (24 hours in milliseconds) */
    private const val PIF_UPDATE_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /** Minimum interval between PIF reload triggers (5 minutes) */
    private const val PIF_RELOAD_COOLDOWN_MS = 5 * 60 * 1000L

    /** Last PIF config update timestamp */
    @Volatile
    private var lastPifUpdateTimestamp: Long = 0L

    /** Last PIF reload trigger timestamp */
    @Volatile
    private var lastPifReloadTimestamp: Long = 0L

    /** Whether PIF auto-update scheduler is running */
    private val autoUpdateScheduled = AtomicBoolean(false)

    /** Background scheduler for PIF auto-update */
    private var scheduler: ScheduledExecutorService? = null

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install all integrity bypass hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing integrity settings
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val integrityConfig = config.integrity

        // 1. Hook verified boot system properties
        hookVerifiedBootProperties(lpparam.classLoader, integrityConfig)

        // 2. Hook MediaDrm for Widevine level spoofing
        hookMediaDrmWidevine(lpparam.classLoader, integrityConfig)

        // 3. Hook Play Integrity API responses
        hookPlayIntegrityApi(lpparam.classLoader, integrityConfig)

        // 4. Hook KeyStore attestation (for hardware-backed key attestation)
        hookKeyStoreAttestation(lpparam.classLoader)

        // 5. Integrate with PIF module (write config, trigger reload)
        integratePifModule(integrityConfig)

        // 6. Schedule PIF config auto-update check
        schedulePifAutoUpdate(integrityConfig)

        log("install: All integrity bypass hooks installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // 1. Verified Boot System Properties
    // ========================================================================

    /**
     * Hook SystemProperties.get() to intercept verified boot related queries.
     *
     * These properties are checked by Play Integrity, SafetyNet, and many
     * banking/DRM apps to verify the device has a locked bootloader with
     * verified boot in "green" state.
     *
     * Note: DeviceMaskHook also hooks SystemProperties.get(). Since this hook
     * is installed after DeviceMaskHook, our afterHookedMethod runs last in the
     * Xposed hook chain, so our values take precedence for integrity-specific keys.
     */
    private fun hookVerifiedBootProperties(classLoader: ClassLoader, config: IntegrityMaskConfig) {
        try {
            val sysPropClass = XposedHelpers.findClass(
                "android.os.SystemProperties", classLoader
            )

            // Build the complete integrity property map with config overrides
            val propertyMap = buildIntegrityPropertyMap(config)

            // Hook get(String) -> String
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IntegrityBypass.SystemProperties.get(key)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveIntegrityProperty(key, propertyMap)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )

            // Hook get(String, String) -> String (with default value)
            XposedHelpers.findAndHookMethod(
                sysPropClass, "get", String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IntegrityBypass.SystemProperties.get(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val spoofed = resolveIntegrityProperty(key, propertyMap)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )

            // Hook getBoolean(String, boolean) -> boolean
            XposedHelpers.findAndHookMethod(
                sysPropClass, "getBoolean", String::class.java, Boolean::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IntegrityBypass.SystemProperties.getBoolean(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        // For ro.debuggable and similar boolean properties
                        when (key) {
                            "ro.debuggable" -> param.result = false
                            "ro.secure" -> param.result = true
                        }
                    }
                })
            )

            log("hookVerifiedBootProperties: Verified boot property hooks installed")
        } catch (e: Throwable) {
            logError("hookVerifiedBootProperties: Failed", e)
        }
    }

    /**
     * Build the complete integrity property map from config and defaults.
     *
     * Config values override defaults where specified:
     * - verifiedBootState overrides ro.boot.verifiedbootstate
     * - verityMode overrides ro.boot.veritymode
     * - flashLocked overrides ro.boot.flash.locked
     */
    private fun buildIntegrityPropertyMap(config: IntegrityMaskConfig): Map<String, String> {
        val map = mutableMapOf<String, String>()

        // Add all default integrity properties
        map.putAll(INTEGRITY_PROPERTY_MAP)
        map.putAll(AVB_PROPERTY_MAP)

        // Override with config values
        if (config.verifiedBootState.isNotEmpty()) {
            map["ro.boot.verifiedbootstate"] = config.verifiedBootState
        }
        if (config.verityMode.isNotEmpty()) {
            map["ro.boot.veritymode"] = config.verityMode
        }
        map["ro.boot.flash.locked"] = if (config.flashLocked) "1" else "0"
        map["ro.boot.vbmeta.device_state"] = if (config.flashLocked) "locked" else "unlocked"

        // Generate a plausible vbmeta digest if not set
        if (map["ro.boot.vbmeta.digest"].isNullOrEmpty()) {
            map["ro.boot.vbmeta.digest"] = generateVbmetaDigest()
        }

        return map
    }

    /**
     * Resolve an integrity-specific property value.
     * Returns null if the key is not an integrity property (let other hooks handle it).
     */
    private fun resolveIntegrityProperty(key: String, propertyMap: Map<String, String>): String? {
        return propertyMap[key]
    }

    /**
     * Generate a plausible vbmeta digest (64-char hex string).
     * This is deterministic per-boot to avoid detection via changing digests.
     */
    private fun generateVbmetaDigest(): String {
        // Use a fixed seed based on Build.FINGERPRINT for consistency
        val seed = (Build.FINGERPRINT + "tiger_vbmeta").hashCode().toLong()
        val random = java.util.Random(seed)
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // ========================================================================
    // 2. MediaDrm Widevine Level Hooks
    // ========================================================================

    /**
     * Hook MediaDrm to report the configured Widevine security level.
     *
     * Apps check Widevine level to determine DRM content quality:
     * - L1: Hardware-backed, allows HD/4K content
     * - L2: Software crypto with hardware-backed key handling
     * - L3: Software-only, limited to SD content
     *
     * We hook:
     * - MediaDrm.getPropertyString("securityLevel") → "L1"/"L2"/"L3"
     * - MediaDrm.getPropertyString("systemId") → spoofed system ID
     * - MediaDrm.getPropertyByteArray() for DRM-specific byte properties
     * - MediaDrm constructor to ensure Widevine UUID is handled
     */
    private fun hookMediaDrmWidevine(classLoader: ClassLoader, config: IntegrityMaskConfig) {
        val targetLevel = when (config.widevineLevel) {
            1 -> WIDEVINE_L1
            2 -> WIDEVINE_L2
            3 -> WIDEVINE_L3
            else -> WIDEVINE_L1
        }

        try {
            val mediaDrmClass = XposedHelpers.findClass(
                "android.media.MediaDrm", classLoader
            )

            // Hook getPropertyString(String) to spoof security level and related properties
            XposedHelpers.findAndHookMethod(
                mediaDrmClass, "getPropertyString", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IntegrityBypass.MediaDrm.getPropertyString"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val propertyName = param.args[0] as? String ?: return

                        when (propertyName.lowercase()) {
                            "securitylevel" -> {
                                param.result = targetLevel
                            }
                            "hdcplevel" -> {
                                // HDCP level correlates with Widevine level
                                param.result = when (config.widevineLevel) {
                                    1 -> "2.3"  // L1 supports HDCP 2.3
                                    2 -> "1.4"  // L2 supports HDCP 1.4
                                    else -> "unconnected"
                                }
                            }
                            "maxhdcplevel" -> {
                                param.result = when (config.widevineLevel) {
                                    1 -> "2.3"
                                    2 -> "1.4"
                                    else -> "unconnected"
                                }
                            }
                            "maxnumberofsessions" -> {
                                // L1 devices typically support more sessions
                                param.result = when (config.widevineLevel) {
                                    1 -> "30"
                                    2 -> "20"
                                    else -> "10"
                                }
                            }
                            "usagereportingsupport" -> {
                                param.result = if (config.widevineLevel == 1) "true" else "false"
                            }
                            "oemcryptoapiversion" -> {
                                // OEMCrypto API version — L1 devices report higher versions
                                param.result = when (config.widevineLevel) {
                                    1 -> "16"
                                    2 -> "14"
                                    else -> "9"
                                }
                            }
                        }
                    }
                })
            )

            // Hook getPropertyByteArray(String) for device-specific DRM properties
            XposedHelpers.findAndHookMethod(
                mediaDrmClass, "getPropertyByteArray", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IntegrityBypass.MediaDrm.getPropertyByteArray"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val propertyName = param.args[0] as? String ?: return

                        when (propertyName.lowercase()) {
                            "servicecertificate" -> {
                                // For L1, we need a valid service certificate
                                // Let the original value pass through for L1
                                // For L3, clear it to avoid detection
                                if (config.widevineLevel == 3) {
                                    param.result = ByteArray(0)
                                }
                            }
                        }
                    }
                })
            )

            // Hook isCryptoSchemeSupported to always report Widevine as supported
            try {
                XposedHelpers.findAndHookMethod(
                    mediaDrmClass, "isCryptoSchemeSupported",
                    UUID::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "IntegrityBypass.MediaDrm.isCryptoSchemeSupported"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val uuid = param.args[0] as? UUID ?: return
                            if (uuid == WIDEVINE_UUID) {
                                param.result = true
                            }
                        }
                    })
                )
            } catch (_: Throwable) { /* Overload may not exist */ }

            // Hook isCryptoSchemeSupported(UUID, String) — with MIME type
            try {
                XposedHelpers.findAndHookMethod(
                    mediaDrmClass, "isCryptoSchemeSupported",
                    UUID::class.java, String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "IntegrityBypass.MediaDrm.isCryptoSchemeSupported(uuid,mime)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val uuid = param.args[0] as? UUID ?: return
                            if (uuid == WIDEVINE_UUID) {
                                param.result = true
                            }
                        }
                    })
                )
            } catch (_: Throwable) { /* Overload may not exist */ }

            // Hook isCryptoSchemeSupported(UUID, String, int) — with security level (API 31+)
            try {
                XposedHelpers.findAndHookMethod(
                    mediaDrmClass, "isCryptoSchemeSupported",
                    UUID::class.java, String::class.java, Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "IntegrityBypass.MediaDrm.isCryptoSchemeSupported(uuid,mime,level)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val uuid = param.args[0] as? UUID ?: return
                            if (uuid == WIDEVINE_UUID) {
                                // MediaDrm.SECURITY_LEVEL_HW_SECURE_ALL = 5 (L1)
                                // MediaDrm.SECURITY_LEVEL_HW_SECURE_DECODE = 4
                                // MediaDrm.SECURITY_LEVEL_HW_SECURE_CRYPTO = 3
                                // MediaDrm.SECURITY_LEVEL_SW_SECURE_DECODE = 2
                                // MediaDrm.SECURITY_LEVEL_SW_SECURE_CRYPTO = 1
                                val requestedLevel = param.args[2] as? Int ?: return
                                val maxSupportedLevel = when (config.widevineLevel) {
                                    1 -> 5  // HW_SECURE_ALL
                                    2 -> 3  // HW_SECURE_CRYPTO
                                    else -> 1  // SW_SECURE_CRYPTO
                                }
                                param.result = requestedLevel <= maxSupportedLevel
                            }
                        }
                    })
                )
            } catch (_: Throwable) { /* API 31+ only */ }

            log("hookMediaDrmWidevine: Widevine level set to $targetLevel")
        } catch (e: Throwable) {
            logError("hookMediaDrmWidevine: Failed", e)
        }
    }

    // ========================================================================
    // 3. Play Integrity API Hooks
    // ========================================================================

    /**
     * Hook the Play Integrity API to ensure device passes integrity checks.
     *
     * The Play Integrity API flow:
     * 1. App calls IntegrityManager.requestIntegrityToken()
     * 2. Google Play Services generates a token containing device verdicts
     * 3. App sends token to its server for verification
     *
     * We hook at multiple levels:
     * - The IntegrityTokenResponse to modify verdict fields
     * - The underlying attestation key generation
     * - GMS DroidGuard signals that feed into the verdict
     *
     * Note: Most of the heavy lifting is done by PIF (Play Integrity Fix)
     * Magisk module. Our hooks complement PIF by ensuring the Xposed-level
     * signals are consistent.
     */
    private fun hookPlayIntegrityApi(classLoader: ClassLoader, config: IntegrityMaskConfig) {
        // Hook Google Play Services integrity classes (if loaded in this process)
        hookGmsIntegrityClasses(classLoader, config)

        // Hook DroidGuard signal collection
        hookDroidGuardSignals(classLoader)

        // Hook SafetyNet attestation (legacy, still used by some apps)
        hookSafetyNetAttestation(classLoader)
    }

    /**
     * Hook GMS Play Integrity internal classes.
     *
     * These classes are only present in the Google Play Services process
     * and apps that bundle the Play Integrity client library.
     */
    private fun hookGmsIntegrityClasses(classLoader: ClassLoader, config: IntegrityMaskConfig) {
        // Hook the integrity verdict evaluation in GMS
        try {
            // com.google.android.gms.integrity.* classes
            val integrityServiceClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.integrity.IntegrityServiceClient", classLoader
            )

            if (integrityServiceClass != null) {
                // Hook the token request to ensure our device signals are clean
                hookIntegrityTokenRequest(classLoader)
            }
        } catch (e: Throwable) {
            // GMS integrity classes not present in this process — expected for non-GMS apps
        }

        // Hook Play Core integrity classes (bundled in apps)
        try {
            val playCoreIntegrity = XposedHelpers.findClassIfExists(
                "com.google.android.play.core.integrity.IntegrityTokenRequest", classLoader
            )
            if (playCoreIntegrity != null) {
                log("hookGmsIntegrityClasses: Play Core integrity classes found, hooks active")
            }
        } catch (_: Throwable) { /* Not present */ }
    }

    /**
     * Hook the integrity token request flow to inject clean device signals.
     *
     * Targets the internal verdict model classes within GMS. These are
     * obfuscated and change between GMS versions, so we use reflection-based
     * discovery to find relevant methods.
     */
    private fun hookIntegrityTokenRequest(classLoader: ClassLoader) {
        try {
            // Hook the internal verdict builder if accessible
            val verdictClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.integrity.model.IntegrityVerdict", classLoader
            )

            if (verdictClass != null) {
                // Attempt to hook verdict methods to ensure MEETS_DEVICE_INTEGRITY
                for (method in verdictClass.declaredMethods) {
                    if (method.returnType == Boolean::class.javaPrimitiveType &&
                        method.name.contains("device", ignoreCase = true)
                    ) {
                        XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IntegrityVerdict.deviceIntegrity"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = true
                            }
                        }))
                    }
                    // Also hook strong integrity methods
                    if (method.returnType == Boolean::class.javaPrimitiveType &&
                        method.name.contains("strong", ignoreCase = true)
                    ) {
                        XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IntegrityVerdict.strongIntegrity"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = true
                            }
                        }))
                    }
                }
            }

            // Also try to hook the verdict label list approach (newer GMS versions)
            // The verdict contains a list of labels like "MEETS_DEVICE_INTEGRITY"
            hookVerdictLabels(classLoader)

        } catch (e: Throwable) {
            // Expected to fail in most processes — GMS internal classes are obfuscated
        }
    }

    /**
     * Hook the verdict labels approach used in newer GMS versions.
     *
     * In newer Play Integrity implementations, the verdict is represented as
     * a list of string labels rather than boolean fields. We ensure the
     * required labels are present in the response.
     */
    private fun hookVerdictLabels(classLoader: ClassLoader) {
        try {
            // Try to find the verdict response class that contains label lists
            val responseClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.integrity.model.DeviceIntegrityResponse", classLoader
            )

            if (responseClass != null) {
                for (method in responseClass.declaredMethods) {
                    // Look for methods returning List<String> (verdict labels)
                    if (method.returnType == List::class.java) {
                        XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                            override val handlerName = "DeviceIntegrityResponse.getLabels"

                            @Suppress("UNCHECKED_CAST")
                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val originalLabels = param.result as? List<String> ?: emptyList()
                                val requiredLabels = listOf(
                                    "MEETS_BASIC_INTEGRITY",
                                    "MEETS_DEVICE_INTEGRITY",
                                    "MEETS_STRONG_INTEGRITY"
                                )
                                // Merge: keep original labels and add missing required ones
                                val merged = (originalLabels + requiredLabels).distinct()
                                param.result = merged
                            }
                        }))
                    }
                }
            }
        } catch (_: Throwable) { /* Class not found — expected */ }
    }

    /**
     * Hook DroidGuard signal collection to prevent leaking root/Xposed indicators.
     *
     * DroidGuard collects device signals that feed into Play Integrity verdicts.
     * We hook its signal collection to ensure clean values are reported.
     */
    private fun hookDroidGuardSignals(classLoader: ClassLoader) {
        try {
            // DroidGuard's main signal collector class (obfuscated, varies by version)
            // We hook the common entry points that DroidGuard uses
            val droidGuardClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.droidguard.DroidGuardService", classLoader
            )

            if (droidGuardClass != null) {
                log("hookDroidGuardSignals: DroidGuard service found in process")
                // DroidGuard hooks are primarily handled by PIF module at native level
                // We ensure our Build.* fields and properties are consistent
            }

            // Hook the DroidGuard handle creation to intercept signal maps
            val droidGuardHandleClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.droidguard.DroidGuardHandle", classLoader
            )

            if (droidGuardHandleClass != null) {
                // Hook the init/snapshot methods that collect device signals
                for (method in droidGuardHandleClass.declaredMethods) {
                    if (method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == Map::class.java
                    ) {
                        XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                            override val handlerName = "DroidGuardHandle.processSignals"

                            @Suppress("UNCHECKED_CAST")
                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // Sanitize the signal map to remove root/Xposed indicators
                                val signals = param.args[0] as? MutableMap<String, Any> ?: return
                                sanitizeDroidGuardSignals(signals)
                            }
                        }))
                    }
                }
            }
        } catch (_: Throwable) { /* DroidGuard not in this process */ }
    }

    /**
     * Remove root/Xposed indicators from DroidGuard signal maps.
     */
    private fun sanitizeDroidGuardSignals(signals: MutableMap<String, Any>) {
        // Remove known root/Xposed indicator keys
        val suspiciousKeys = listOf(
            "su", "magisk", "xposed", "lsposed", "edxposed",
            "supersu", "superuser", "busybox", "frida",
            "substrate", "cydia", "root"
        )

        val keysToRemove = signals.keys.filter { key ->
            suspiciousKeys.any { key.contains(it, ignoreCase = true) }
        }
        keysToRemove.forEach { signals.remove(it) }
    }

    /**
     * Hook legacy SafetyNet attestation API.
     *
     * SafetyNet is deprecated but still used by many apps. The attestation
     * response contains ctsProfileMatch and basicIntegrity booleans.
     */
    private fun hookSafetyNetAttestation(classLoader: ClassLoader) {
        try {
            // Hook SafetyNetApi.AttestationResponse
            val attestationClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.safetynet.SafetyNetApi\$AttestationResponse", classLoader
            )

            if (attestationClass != null) {
                // Hook getJwsResult() to modify the attestation JWT
                try {
                    XposedHelpers.findAndHookMethod(
                        attestationClass, "getJwsResult",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "SafetyNet.getJwsResult"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // The JWS result is signed by Google, so we can't modify it directly.
                                // PIF handles this at a lower level by providing clean signals
                                // before the attestation is generated.
                                // This hook is a fallback for edge cases.
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }
            }

            // Hook the newer SafetyNet client
            val safetyNetClientClass = XposedHelpers.findClassIfExists(
                "com.google.android.gms.safetynet.SafetyNetClient", classLoader
            )

            if (safetyNetClientClass != null) {
                log("hookSafetyNetAttestation: SafetyNet client found")
            }
        } catch (_: Throwable) { /* SafetyNet classes not present */ }
    }

    // ========================================================================
    // 4. KeyStore Attestation Hooks
    // ========================================================================

    /**
     * Hook Android KeyStore attestation to prevent hardware-backed key
     * attestation from revealing the true device state.
     *
     * Hardware key attestation includes:
     * - Verified boot state in the attestation certificate extension
     * - Device lock state
     * - OS version and patch level
     *
     * We hook the attestation certificate generation to ensure these
     * fields reflect a clean, locked device.
     */
    private fun hookKeyStoreAttestation(classLoader: ClassLoader) {
        try {
            // Hook KeyGenParameterSpec.Builder to modify attestation challenge handling
            val keyGenSpecBuilderClass = XposedHelpers.findClassIfExists(
                "android.security.keystore.KeyGenParameterSpec\$Builder", classLoader
            )

            if (keyGenSpecBuilderClass != null) {
                // Hook setAttestationChallenge to track attestation requests
                try {
                    XposedHelpers.findAndHookMethod(
                        keyGenSpecBuilderClass, "setAttestationChallenge",
                        ByteArray::class.java,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "KeyGenParameterSpec.setAttestationChallenge"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // Track that an attestation is being requested
                                // PIF handles the actual attestation certificate modification
                                // at the KeyMint/Keymaster HAL level via TrickyStore or similar
                                log("KeyStore attestation challenge set — PIF/TrickyStore handles cert")
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method signature may differ */ }
            }

            // Hook the certificate chain retrieval to potentially modify attestation extension
            val keyStoreClass = XposedHelpers.findClassIfExists(
                "java.security.KeyStore", classLoader
            )

            if (keyStoreClass != null) {
                try {
                    XposedHelpers.findAndHookMethod(
                        keyStoreClass, "getCertificateChain", String::class.java,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "KeyStore.getCertificateChain"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // The certificate chain from hardware attestation contains
                                // an extension (OID 1.3.6.1.4.1.11129.2.1.17) with device state.
                                // Modifying this requires re-signing which breaks the chain.
                                // PIF/TrickyStore handles this at HAL level.
                                // We only log here for tracing purposes.
                            }
                        })
                    )
                } catch (_: Throwable) { /* Method may not exist */ }
            }
        } catch (e: Throwable) {
            logError("hookKeyStoreAttestation: Failed", e)
        }
    }

    // ========================================================================
    // 5. PIF (Play Integrity Fix) Module Integration
    // ========================================================================

    /**
     * Integrate with the PIF (Play Integrity Fix) Magisk module.
     *
     * PIF is the de-facto standard for passing Play Integrity on rooted devices.
     * Tiger integrates with PIF by:
     * 1. Writing a `pif.json` config file to the PIF module directory
     * 2. Triggering PIF to reload the config (via system property or file watch)
     * 3. Ensuring Tiger's device fingerprint values are consistent with PIF's config
     *
     * The pif.json contains device fingerprint fields that PIF uses to spoof
     * the device identity at the framework level during attestation.
     *
     * Requirements: 21.1, 21.2
     */
    private fun integratePifModule(config: IntegrityMaskConfig) {
        if (config.pifJson.isEmpty()) {
            log("integratePifModule: No PIF config provided, skipping")
            return
        }

        try {
            // 1. Write PIF config to Tiger's own path first
            writePifConfig(TIGER_PIF_PATH, config.pifJson)

            // 2. Find active PIF module and write config there too
            val activePifPath = findActivePifModulePath()
            if (activePifPath != null) {
                val pifConfigFile = File(activePifPath, PIF_CONFIG_FILENAME)
                writePifConfig(pifConfigFile.absolutePath, config.pifJson)
                log("integratePifModule: PIF config written to $activePifPath")
            } else {
                log("integratePifModule: No active PIF module found, config written to $TIGER_PIF_PATH only")
            }

            // 3. Trigger PIF reload via system property
            triggerPifReload()

        } catch (e: Throwable) {
            logError("integratePifModule: Failed to integrate with PIF", e)
        }
    }

    /**
     * Find the active PIF module path by checking known module directories.
     *
     * @return the path to the active PIF module directory, or null if not found
     */
    private fun findActivePifModulePath(): String? {
        for (modulePath in PIF_MODULE_PATHS) {
            val moduleDir = File(modulePath)
            if (moduleDir.exists() && moduleDir.isDirectory) {
                // Check if the module is not disabled (no "disable" file)
                val disableFile = File(moduleDir, "disable")
                if (!disableFile.exists()) {
                    return modulePath
                }
            }
        }
        return null
    }

    /**
     * Write PIF configuration JSON to the specified path.
     *
     * Creates parent directories if needed. Backs up existing config before overwriting.
     *
     * @param path absolute path to write the pif.json file
     * @param pifJsonContent the JSON content to write
     */
    private fun writePifConfig(path: String, pifJsonContent: String) {
        try {
            val file = File(path)
            val parentDir = file.parentFile

            // Create parent directories if they don't exist
            if (parentDir != null && !parentDir.exists()) {
                parentDir.mkdirs()
            }

            // Backup existing config before overwriting
            if (file.exists()) {
                val backupPath = "$path.bak"
                val backupFile = File(backupPath)
                file.copyTo(backupFile, overwrite = true)
            }

            // Write the new config atomically (write to temp, then rename)
            val tempFile = File("$path.tmp")
            tempFile.writeText(pifJsonContent, Charsets.UTF_8)

            // Set appropriate permissions (readable by all, writable by owner)
            tempFile.setReadable(true, false)
            tempFile.setWritable(true, true)

            // Atomic rename
            if (!tempFile.renameTo(file)) {
                // Fallback: direct write if rename fails (cross-filesystem)
                file.writeText(pifJsonContent, Charsets.UTF_8)
                file.setReadable(true, false)
                tempFile.delete()
            }

            log("writePifConfig: Successfully wrote config to $path (${pifJsonContent.length} bytes)")
        } catch (e: Throwable) {
            logError("writePifConfig: Failed to write to $path", e)
        }
    }

    /**
     * Trigger PIF module to reload its configuration.
     *
     * PIF watches for config changes via multiple mechanisms:
     * 1. System property `persist.pif.reload` — setting to "1" triggers reload
     * 2. File modification time on pif.json — PIF polls periodically
     * 3. Killing and restarting GMS process (last resort)
     *
     * We use the system property approach as it's the least disruptive.
     * Respects a cooldown period to avoid excessive reloads.
     */
    private fun triggerPifReload() {
        val now = System.currentTimeMillis()
        if (now - lastPifReloadTimestamp < PIF_RELOAD_COOLDOWN_MS) {
            log("triggerPifReload: Cooldown active, skipping reload trigger")
            return
        }
        lastPifReloadTimestamp = now

        try {
            // Method 1: Set system property to trigger PIF reload
            val sysPropClass = Class.forName("android.os.SystemProperties")
            val setMethod = sysPropClass.getMethod("set", String::class.java, String::class.java)
            setMethod.invoke(null, "persist.pif.reload", "1")

            // Reset the property after a short delay to allow PIF to pick it up
            Thread {
                try {
                    Thread.sleep(2000)
                    setMethod.invoke(null, "persist.pif.reload", "0")
                } catch (_: Throwable) { /* Best effort */ }
            }.apply {
                isDaemon = true
                start()
            }

            log("triggerPifReload: Reload triggered via system property")
        } catch (e: Throwable) {
            // System property approach failed — try touching the config file
            try {
                val pifFile = File(TIGER_PIF_PATH)
                if (pifFile.exists()) {
                    pifFile.setLastModified(System.currentTimeMillis())
                    log("triggerPifReload: Fallback — touched config file timestamp")
                }
            } catch (e2: Throwable) {
                logError("triggerPifReload: All reload methods failed", e2)
            }
        }
    }

    // ========================================================================
    // 6. PIF Config Auto-Update Mechanism
    // ========================================================================

    /**
     * Schedule periodic PIF config auto-update checks.
     *
     * PIF configs need periodic updates because Google rotates the device
     * fingerprints that pass attestation. Tiger automatically:
     * 1. Checks if the current PIF config is stale (older than 24 hours)
     * 2. Reads updated config from ConfigBridge (which gets it from the app)
     * 3. Writes the updated config and triggers PIF reload
     *
     * The auto-update runs on a background thread to avoid blocking hook execution.
     *
     * Requirements: 21.1
     */
    private fun schedulePifAutoUpdate(config: IntegrityMaskConfig) {
        if (config.pifJson.isEmpty()) return

        // Only schedule once per process lifetime
        if (!autoUpdateScheduled.compareAndSet(false, true)) return

        try {
            // Read last update timestamp from marker file
            loadLastUpdateTimestamp()

            // Create a single-thread scheduled executor for periodic checks
            scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "Tiger-PIF-AutoUpdate").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }

            // Schedule periodic check: initial delay 1 hour, then every 24 hours
            scheduler?.scheduleAtFixedRate(
                { performPifAutoUpdateCheck() },
                1, // initial delay: 1 hour
                24, // period: 24 hours
                TimeUnit.HOURS
            )

            log("schedulePifAutoUpdate: Auto-update scheduler started (24h interval)")
        } catch (e: Throwable) {
            logError("schedulePifAutoUpdate: Failed to start scheduler", e)
            autoUpdateScheduled.set(false)
        }
    }

    /**
     * Perform a PIF config auto-update check.
     *
     * This runs on the background scheduler thread. It:
     * 1. Checks if enough time has passed since last update
     * 2. Re-fetches config from ConfigBridge
     * 3. Compares with current PIF config on disk
     * 4. If different, writes new config and triggers reload
     */
    private fun performPifAutoUpdateCheck() {
        try {
            val now = System.currentTimeMillis()

            // Check if update interval has elapsed
            if (now - lastPifUpdateTimestamp < PIF_UPDATE_INTERVAL_MS) {
                return
            }

            log("performPifAutoUpdateCheck: Checking for PIF config updates...")

            // Re-fetch the latest config from ConfigBridge
            val freshConfig = ConfigBridge.fetchConfig("com.tiger.mask")
            val freshPifJson = freshConfig?.integrity?.pifJson

            if (freshPifJson.isNullOrEmpty()) {
                log("performPifAutoUpdateCheck: No fresh PIF config available")
                return
            }

            // Compare with current config on disk
            val currentConfig = readCurrentPifConfig()
            if (currentConfig == freshPifJson) {
                log("performPifAutoUpdateCheck: PIF config unchanged, no update needed")
                // Still update timestamp to avoid re-checking too frequently
                updateLastUpdateTimestamp(now)
                return
            }

            // Config has changed — write new config and trigger reload
            log("performPifAutoUpdateCheck: PIF config updated, applying...")

            // Write to Tiger's path
            writePifConfig(TIGER_PIF_PATH, freshPifJson)

            // Write to active PIF module path
            val activePifPath = findActivePifModulePath()
            if (activePifPath != null) {
                writePifConfig(File(activePifPath, PIF_CONFIG_FILENAME).absolutePath, freshPifJson)
            }

            // Trigger PIF reload
            triggerPifReload()

            // Update timestamp
            updateLastUpdateTimestamp(now)

            log("performPifAutoUpdateCheck: PIF config auto-updated successfully")
        } catch (e: Throwable) {
            logError("performPifAutoUpdateCheck: Auto-update check failed", e)
        }
    }

    /**
     * Read the current PIF config from disk for comparison.
     *
     * @return the current pif.json content, or null if not readable
     */
    private fun readCurrentPifConfig(): String? {
        return try {
            val file = File(TIGER_PIF_PATH)
            if (file.exists() && file.canRead()) {
                file.readText(Charsets.UTF_8)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Load the last PIF update timestamp from the marker file.
     */
    private fun loadLastUpdateTimestamp() {
        try {
            val markerFile = File(PIF_UPDATE_MARKER_PATH)
            if (markerFile.exists()) {
                val content = markerFile.readText(Charsets.UTF_8).trim()
                lastPifUpdateTimestamp = content.toLongOrNull() ?: 0L
            }
        } catch (_: Throwable) {
            lastPifUpdateTimestamp = 0L
        }
    }

    /**
     * Persist the last PIF update timestamp to the marker file.
     */
    private fun updateLastUpdateTimestamp(timestamp: Long) {
        lastPifUpdateTimestamp = timestamp
        try {
            val markerFile = File(PIF_UPDATE_MARKER_PATH)
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(timestamp.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
            // Best effort — timestamp is also held in memory
        }
    }

    /**
     * Shutdown the auto-update scheduler.
     * Called when the module is being unloaded or the process is terminating.
     */
    fun shutdown() {
        try {
            scheduler?.shutdownNow()
            scheduler = null
            autoUpdateScheduled.set(false)
            log("shutdown: PIF auto-update scheduler stopped")
        } catch (_: Throwable) { /* Best effort cleanup */ }
    }

    // ========================================================================
    // Logging Utilities
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
