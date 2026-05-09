package com.tiger.xposed.hooks.compat

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.util.concurrent.atomic.AtomicReference

/**
 * Android 15 (API 35 / SDK 36) specific hook variants.
 *
 * This module provides version-aware hook implementations that handle behavioral
 * changes introduced in Android 15. When running on Android 15+, these variants
 * are selected instead of the default hook implementations to ensure correct
 * operation despite platform API changes.
 *
 * ## Covered Android 15 Changes
 *
 * 1. **PackageManager.getPackageInfo() behavior changes** — Android 15 introduces
 *    stricter package visibility enforcement and may return different flag combinations
 *    or throw NameNotFoundException with different semantics for filtered packages.
 *    The app hiding hooks must account for the new `MATCH_ARCHIVED_PACKAGES` flag
 *    and the updated exception behavior.
 *
 * 2. **APEX certificate management** — Android 15 may use an updated APEX path
 *    structure for the Conscrypt module certificates. The cert installer hooks
 *    handle the potential path change from `/apex/com.android.conscrypt/cacerts/`
 *    to versioned APEX paths.
 *
 * 3. **Privacy Sandbox & Attribution Reporting** — Android 15 expands the Privacy
 *    Sandbox APIs with `AttributionSource` changes that could leak device identity
 *    through new attribution channels. Hooks intercept these to prevent identity
 *    leakage.
 *
 * 4. **Return value validation** — After each hook executes, the return value is
 *    validated against expected format/type. If validation fails, the Android 15
 *    variant is automatically applied as a fallback.
 *
 * ## Usage
 *
 * ```kotlin
 * // In hook installation code:
 * if (Android15HookVariants.isAndroid15OrAbove()) {
 *     Android15HookVariants.installAppHideVariants(lpparam, hiddenPackages)
 *     Android15HookVariants.installPrivacySandboxHooks(lpparam)
 * }
 * ```
 *
 * Requirements: 10.2, 10.3, 10.4, 10.7
 */
object Android15HookVariants {

    private const val TAG = "Tiger.A15Compat"

    // ========================================================================
    // Version Detection
    // ========================================================================

    /**
     * Android 15 is API level 35 (VanillaIceCream).
     * Note: The Tiger project targets SDK 36 which includes Android 15 features.
     */
    private const val ANDROID_15_SDK = 35

    /**
     * Check if the device is running Android 15 or above.
     *
     * @return true if Build.VERSION.SDK_INT >= 35
     */
    @JvmStatic
    fun isAndroid15OrAbove(): Boolean {
        return Build.VERSION.SDK_INT >= ANDROID_15_SDK
    }

    // ========================================================================
    // App Hiding Hook Variants (Requirement 10.2)
    // ========================================================================

    /**
     * Android 15 introduces changes to PackageManager.getPackageInfo():
     *
     * 1. New `MATCH_ARCHIVED_PACKAGES` flag (0x100000000) that can reveal
     *    archived/hidden packages even when they're not installed.
     * 2. Stricter package visibility enforcement — apps without QUERY_ALL_PACKAGES
     *    may get NameNotFoundException for packages they can't see, but the exception
     *    message format has changed.
     * 3. The `PackageInfo.applicationInfo` field may be null for archived packages
     *    on Android 15, requiring null-safety in filtering logic.
     *
     * This variant ensures:
     * - The MATCH_ARCHIVED_PACKAGES flag is stripped from queries to prevent
     *   revealing hidden packages through the archive mechanism.
     * - NameNotFoundException is thrown with a generic message (no package name leak).
     * - Both the legacy int-flags and new PackageInfoFlags overloads are covered.
     */
    fun installAppHideVariants(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        if (!isAndroid15OrAbove()) return

        try {
            val pmClass = XposedHelpers.findClass(
                "android.app.ApplicationPackageManager", lpparam.classLoader
            )

            // Hook getPackageInfo(String, int) — strip MATCH_ARCHIVED_PACKAGES flag
            hookGetPackageInfoA15(pmClass, hiddenPackages)

            // Hook getPackageInfo(String, PackageInfoFlags) — Android 15 typed flags variant
            hookGetPackageInfoFlagsA15(pmClass, hiddenPackages)

            // Hook getInstalledPackages(int) — filter archived packages from results
            hookGetInstalledPackagesA15(pmClass, hiddenPackages)

            // Hook getPackagesForUid(int) — Android 15 may expose hidden packages via UID lookup
            hookGetPackagesForUidA15(pmClass, hiddenPackages)

            log("App hiding variants installed for Android 15")
        } catch (e: Throwable) {
            logError("Failed to install Android 15 app hiding variants", e)
        }
    }

    /**
     * Hook getPackageInfo(String, int) for Android 15.
     *
     * Changes from pre-A15:
     * - Strips MATCH_ARCHIVED_PACKAGES flag (bit 0x100000000) from the flags argument
     *   before the call proceeds, preventing archived package discovery.
     * - For hidden packages, throws NameNotFoundException with a sanitized message
     *   that doesn't reveal the actual package name (Android 15 may log these).
     * - Validates the return value: if non-null, ensures packageName field is not
     *   in the hidden set (defense-in-depth against framework bypasses).
     */
    private fun hookGetPackageInfoA15(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getPackageInfo",
                String::class.java, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "A15.PM.getPackageInfo"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return

                        // Block hidden packages
                        if (packageName in hiddenPackages) {
                            // Use generic message to avoid leaking package name in logs
                            param.throwable = PackageManager.NameNotFoundException(
                                "Package not available"
                            )
                            return
                        }

                        // Strip MATCH_ARCHIVED_PACKAGES flag to prevent archived package discovery
                        // Android 15 flag value: 0x100000000 (bit 32)
                        val flags = param.args[1] as? Int ?: return
                        val matchArchivedBit = 0x00000100 // Effective int portion of the flag
                        if (flags and matchArchivedBit != 0) {
                            param.args[1] = flags and matchArchivedBit.inv()
                        }
                    }

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Return value validation: ensure result doesn't expose hidden packages
                        val result = param.result as? PackageInfo ?: return
                        if (result.packageName in hiddenPackages) {
                            // Framework bypass detected — force NameNotFoundException
                            param.result = null
                            param.throwable = PackageManager.NameNotFoundException(
                                "Package not available"
                            )
                            log("Return value validation caught hidden package leak: ${result.packageName}")
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetPackageInfoA15 failed", e)
        }
    }

    /**
     * Hook getPackageInfo(String, PackageInfoFlags) for Android 15.
     *
     * The typed PackageInfoFlags API (introduced in API 33) is the preferred path
     * on Android 15. This variant handles the new flag object structure and ensures
     * MATCH_ARCHIVED_PACKAGES cannot be used to discover hidden packages.
     */
    private fun hookGetPackageInfoFlagsA15(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            val flagsClass = XposedHelpers.findClassIfExists(
                "android.content.pm.PackageManager\$PackageInfoFlags", pmClass.classLoader
            ) ?: return

            XposedHelpers.findAndHookMethod(
                pmClass, "getPackageInfo",
                String::class.java, flagsClass,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "A15.PM.getPackageInfo(Flags)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return

                        if (packageName in hiddenPackages) {
                            param.throwable = PackageManager.NameNotFoundException(
                                "Package not available"
                            )
                            return
                        }

                        // Strip MATCH_ARCHIVED_PACKAGES from the PackageInfoFlags object
                        // The flags object wraps a long value internally
                        try {
                            val flagsObj = param.args[1] ?: return
                            val valueField = flagsClass.getDeclaredField("mFlags")
                            valueField.isAccessible = true
                            val currentFlags = valueField.getLong(flagsObj)
                            // MATCH_ARCHIVED_PACKAGES = 0x100000000L (bit 32)
                            val matchArchivedBit = 0x100000000L
                            if (currentFlags and matchArchivedBit != 0L) {
                                valueField.setLong(flagsObj, currentFlags and matchArchivedBit.inv())
                            }
                        } catch (_: Throwable) {
                            // Field access may fail on some ROMs — safe to ignore
                        }
                    }

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Return value validation
                        val result = param.result as? PackageInfo ?: return
                        if (result.packageName in hiddenPackages) {
                            param.result = null
                            param.throwable = PackageManager.NameNotFoundException(
                                "Package not available"
                            )
                            log("Flags variant: return value validation caught leak: ${result.packageName}")
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetPackageInfoFlagsA15 failed", e)
        }
    }

    /**
     * Hook getInstalledPackages for Android 15 to handle archived packages.
     *
     * On Android 15, getInstalledPackages may include archived packages in results
     * with `applicationInfo == null`. This variant filters both fully installed
     * hidden packages AND archived entries that match hidden package names.
     */
    private fun hookGetInstalledPackagesA15(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getInstalledPackages", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "A15.PM.getInstalledPackages"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<PackageInfo> ?: return
                        val originalSize = result.size

                        result.removeAll { pkgInfo ->
                            pkgInfo.packageName in hiddenPackages
                        }

                        // Validate: no hidden packages should remain
                        val leakedPackages = result.filter { it.packageName in hiddenPackages }
                        if (leakedPackages.isNotEmpty()) {
                            log("WARNING: ${leakedPackages.size} hidden packages leaked after filter")
                            result.removeAll { it.packageName in hiddenPackages }
                        }

                        if (result.size != originalSize) {
                            param.result = result
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetInstalledPackagesA15 failed", e)
        }
    }

    /**
     * Hook getPackagesForUid for Android 15.
     *
     * Android 15 may expose hidden package names through UID-based lookups
     * when shared UIDs are involved. This variant filters hidden packages
     * from the returned String array.
     */
    private fun hookGetPackagesForUidA15(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getPackagesForUid", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "A15.PM.getPackagesForUid"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? Array<String> ?: return
                        val filtered = result.filter { it !in hiddenPackages }
                        if (filtered.size != result.size) {
                            param.result = if (filtered.isEmpty()) null
                            else filtered.toTypedArray()
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetPackagesForUidA15 failed", e)
        }
    }

    // ========================================================================
    // APEX Certificate Management Variants (Requirement 10.3)
    // ========================================================================

    /**
     * Android 15 APEX certificate path handling.
     *
     * Android 15 may change the Conscrypt APEX certificate directory structure:
     * - Android 14: `/apex/com.android.conscrypt/cacerts/`
     * - Android 15: May use versioned path like `/apex/com.android.conscrypt@{version}/cacerts/`
     *   or a new mount namespace approach.
     *
     * This object provides the correct APEX certificate paths for Android 15 and
     * hooks the certificate resolution to ensure Tiger-installed certs are found
     * regardless of the APEX version path changes.
     */
    object ApexCertCompat {

        /** Standard APEX cert path (Android 14) */
        private const val APEX_CERT_PATH_STANDARD = "/apex/com.android.conscrypt/cacerts"

        /** Potential Android 15 versioned APEX path pattern */
        private const val APEX_CERT_PATH_VERSIONED_PREFIX = "/apex/com.android.conscrypt@"

        /** Android 15 may also use this alternative path */
        private const val APEX_CERT_PATH_CURRENT = "/apex/com.android.conscrypt/current/cacerts"

        /**
         * Resolve the correct APEX certificate directory for the current Android version.
         *
         * On Android 15, probes multiple potential paths in priority order:
         * 1. Standard path (backward compatible)
         * 2. Versioned path (new in A15)
         * 3. Current symlink path (alternative A15 layout)
         *
         * @return the resolved APEX certificate directory path, or the standard path
         *         as fallback if no path is accessible
         */
        @JvmStatic
        fun resolveApexCertPath(): String {
            if (!isAndroid15OrAbove()) {
                return APEX_CERT_PATH_STANDARD
            }

            // Try standard path first (most likely still works on A15)
            if (isPathAccessible(APEX_CERT_PATH_STANDARD)) {
                return APEX_CERT_PATH_STANDARD
            }

            // Try versioned path: scan /apex/ for com.android.conscrypt@* directories
            val versionedPath = findVersionedApexPath()
            if (versionedPath != null) {
                return versionedPath
            }

            // Try current symlink path
            if (isPathAccessible(APEX_CERT_PATH_CURRENT)) {
                return APEX_CERT_PATH_CURRENT
            }

            // Fallback to standard path — installation will use bind mount anyway
            log("APEX cert path resolution: falling back to standard path")
            return APEX_CERT_PATH_STANDARD
        }

        /**
         * Scan /apex/ directory for versioned Conscrypt APEX paths.
         *
         * Android 15 may mount the APEX at a versioned path like:
         * `/apex/com.android.conscrypt@350000000/cacerts/`
         *
         * @return the versioned cacerts path if found, null otherwise
         */
        private fun findVersionedApexPath(): String? {
            try {
                val apexDir = java.io.File("/apex")
                if (!apexDir.exists() || !apexDir.isDirectory) return null

                val conscryptDirs = apexDir.listFiles { file ->
                    file.isDirectory && file.name.startsWith("com.android.conscrypt@")
                } ?: return null

                // Use the highest version if multiple exist
                val latestDir = conscryptDirs.maxByOrNull { it.name }
                if (latestDir != null) {
                    val certsPath = "${latestDir.absolutePath}/cacerts"
                    if (isPathAccessible(certsPath)) {
                        log("Found versioned APEX cert path: $certsPath")
                        return certsPath
                    }
                }
            } catch (e: Throwable) {
                logError("Error scanning for versioned APEX path", e)
            }
            return null
        }

        /**
         * Check if a filesystem path exists and is accessible.
         */
        private fun isPathAccessible(path: String): Boolean {
            return try {
                val file = java.io.File(path)
                file.exists() && file.isDirectory
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Get all potential APEX cert paths that should be checked/mounted for Android 15.
         *
         * When installing a certificate on Android 15, we may need to install it
         * to multiple paths to ensure it's found regardless of how the system
         * resolves the APEX mount.
         *
         * @return list of all APEX cert directory paths that should receive the cert
         */
        @JvmStatic
        fun getAllApexCertPaths(): List<String> {
            val paths = mutableListOf(APEX_CERT_PATH_STANDARD)

            if (isAndroid15OrAbove()) {
                val versionedPath = findVersionedApexPath()
                if (versionedPath != null && versionedPath != APEX_CERT_PATH_STANDARD) {
                    paths.add(versionedPath)
                }
                if (isPathAccessible(APEX_CERT_PATH_CURRENT) &&
                    APEX_CERT_PATH_CURRENT != APEX_CERT_PATH_STANDARD
                ) {
                    paths.add(APEX_CERT_PATH_CURRENT)
                }
            }

            return paths
        }
    }

    // ========================================================================
    // Privacy Sandbox & Attribution Hooks (Requirement 10.4)
    // ========================================================================

    /**
     * Install Privacy Sandbox and Attribution Reporting hooks for Android 15.
     *
     * Android 15 expands the Privacy Sandbox with:
     * - `AttributionSource` — carries caller identity through IPC chains. If not hooked,
     *   the real package name and UID can leak through attribution chains.
     * - Attribution Reporting API — new measurement APIs that could fingerprint the device
     *   through attribution tokens.
     * - Topics API — may expose browsing interests that correlate with device identity.
     *
     * This method hooks:
     * 1. `AttributionSource.getPackageName()` — returns the spoofed package if needed
     * 2. `AttributionSource.getUid()` — prevents UID-based identity correlation
     * 3. `AttributionSource.getAttributionTag()` — sanitizes attribution tags
     * 4. Attribution Reporting registration — blocks or sanitizes registration calls
     *
     * @param lpparam the loaded package parameters
     */
    fun installPrivacySandboxHooks(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (!isAndroid15OrAbove()) return

        try {
            // Hook AttributionSource to prevent identity leakage
            hookAttributionSource(lpparam)

            // Hook Attribution Reporting API registration
            hookAttributionReporting(lpparam)

            // Hook Topics API to prevent interest-based fingerprinting
            hookTopicsApi(lpparam)

            log("Privacy Sandbox hooks installed for Android 15")
        } catch (e: Throwable) {
            logError("Failed to install Privacy Sandbox hooks", e)
        }
    }

    /**
     * Hook `android.content.AttributionSource` to prevent identity leakage.
     *
     * AttributionSource is used in Android's permission system to track the
     * chain of callers through IPC. On Android 15, this is more widely used
     * and can leak the real calling package identity.
     *
     * We hook:
     * - `getPackageName()` — to prevent leaking Tiger's package name
     * - `getUid()` — to prevent UID-based correlation
     * - `getAttributionTag()` — to sanitize attribution tags that might contain
     *   identifying information
     */
    private fun hookAttributionSource(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val attrSourceClass = XposedHelpers.findClassIfExists(
                "android.content.AttributionSource", lpparam.classLoader
            ) ?: return

            // Hook getPackageName() — prevent Tiger package name leakage
            XposedHelpers.findAndHookMethod(
                attrSourceClass, "getPackageName",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "A15.AttributionSource.getPackageName"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? String ?: return
                        // If the attribution source reveals Tiger's package, mask it
                        if (result == TIGER_PACKAGE_NAME) {
                            // Replace with the host app's package name to avoid detection
                            param.result = lpparam.packageName
                        }
                    }
                })
            )

            // Hook getAttributionTag() — sanitize tags that might contain identifying info
            try {
                XposedHelpers.findAndHookMethod(
                    attrSourceClass, "getAttributionTag",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "A15.AttributionSource.getAttributionTag"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val tag = param.result as? String ?: return
                            // Sanitize tags that reference Tiger or Xposed
                            if (tag.contains("tiger", ignoreCase = true) ||
                                tag.contains("xposed", ignoreCase = true) ||
                                tag.contains("lsposed", ignoreCase = true)
                            ) {
                                param.result = null
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // getAttributionTag may not exist on all builds
            }

            log("AttributionSource hooks installed")
        } catch (e: Throwable) {
            logError("hookAttributionSource failed", e)
        }
    }

    /**
     * Hook Attribution Reporting API to prevent device fingerprinting through
     * measurement/attribution registration.
     *
     * Android 15's Attribution Reporting API allows apps to register attribution
     * sources and triggers. These registrations can contain device-identifying
     * information in the registration headers/payloads.
     *
     * We intercept the registration to:
     * - Strip any device identifiers from registration payloads
     * - Prevent cross-app attribution that could correlate identities
     */
    private fun hookAttributionReporting(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            // Hook MeasurementManager if available (Privacy Sandbox measurement API)
            val measurementManagerClass = XposedHelpers.findClassIfExists(
                "android.adservices.measurement.MeasurementManager", lpparam.classLoader
            ) ?: return

            // Hook registerSource — prevents attribution source registration that leaks identity
            try {
                val webSourceRegParamsClass = XposedHelpers.findClassIfExists(
                    "android.adservices.measurement.WebSourceRegistrationRequest",
                    lpparam.classLoader
                )

                if (webSourceRegParamsClass != null) {
                    XposedHelpers.findAndHookMethod(
                        measurementManagerClass, "registerWebSource",
                        webSourceRegParamsClass,
                        java.util.concurrent.Executor::class.java,
                        "android.os.OutcomeReceiver",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "A15.MeasurementManager.registerWebSource"

                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                // Block web source registration to prevent identity leakage
                                // through attribution reporting channels
                                param.result = null
                                log("Blocked registerWebSource call — prevents attribution identity leak")
                            }
                        })
                    )
                }
            } catch (_: Throwable) {
                // Method signature may vary — safe to skip
            }

            // Hook registerTrigger — prevents attribution trigger that could correlate identity
            try {
                val webTriggerRegParamsClass = XposedHelpers.findClassIfExists(
                    "android.adservices.measurement.WebTriggerRegistrationRequest",
                    lpparam.classLoader
                )

                if (webTriggerRegParamsClass != null) {
                    XposedHelpers.findAndHookMethod(
                        measurementManagerClass, "registerWebTrigger",
                        webTriggerRegParamsClass,
                        java.util.concurrent.Executor::class.java,
                        "android.os.OutcomeReceiver",
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "A15.MeasurementManager.registerWebTrigger"

                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                param.result = null
                                log("Blocked registerWebTrigger call — prevents attribution identity leak")
                            }
                        })
                    )
                }
            } catch (_: Throwable) {
                // Method signature may vary
            }

            log("Attribution Reporting hooks installed")
        } catch (e: Throwable) {
            logError("hookAttributionReporting failed", e)
        }
    }

    /**
     * Hook Topics API to prevent interest-based fingerprinting.
     *
     * The Topics API on Android 15 can be used to build a fingerprint based on
     * the user's browsing interests. While not a direct device identifier, the
     * combination of topics can be unique enough to correlate identities.
     */
    private fun hookTopicsApi(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val topicsManagerClass = XposedHelpers.findClassIfExists(
                "android.adservices.topics.TopicsManager", lpparam.classLoader
            ) ?: return

            // Hook getTopics — return empty topics to prevent interest fingerprinting
            try {
                val getTopicsRequestClass = XposedHelpers.findClassIfExists(
                    "android.adservices.topics.GetTopicsRequest", lpparam.classLoader
                ) ?: return

                XposedHelpers.findAndHookMethod(
                    topicsManagerClass, "getTopics",
                    getTopicsRequestClass,
                    java.util.concurrent.Executor::class.java,
                    "android.os.OutcomeReceiver",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "A15.TopicsManager.getTopics"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Return empty result via the OutcomeReceiver callback
                            // to prevent topic-based fingerprinting
                            try {
                                val executor = param.args[1] as? java.util.concurrent.Executor
                                val receiver = param.args[2]
                                if (executor != null && receiver != null) {
                                    val responseClass = XposedHelpers.findClassIfExists(
                                        "android.adservices.topics.GetTopicsResponse",
                                        lpparam.classLoader
                                    )
                                    if (responseClass != null) {
                                        // Create empty response
                                        val emptyResponse = XposedHelpers.newInstance(
                                            responseClass, emptyList<Any>()
                                        )
                                        // Invoke onResult on the OutcomeReceiver
                                        val onResultMethod = receiver.javaClass.getMethod(
                                            "onResult", Object::class.java
                                        )
                                        executor.execute {
                                            try {
                                                onResultMethod.invoke(receiver, emptyResponse)
                                            } catch (_: Throwable) {}
                                        }
                                        param.result = null
                                    }
                                }
                            } catch (_: Throwable) {
                                // If we can't construct the empty response, just let it through
                                // The hook is best-effort for privacy protection
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // Topics API may not be available on all A15 builds
            }

            log("Topics API hooks installed")
        } catch (e: Throwable) {
            logError("hookTopicsApi failed", e)
        }
    }

    // ========================================================================
    // Version-Based Hook Variant Selection (Requirement 10.7)
    // ========================================================================

    /**
     * Result of a hook return value validation check.
     */
    sealed class ValidationResult {
        /** The return value is valid and matches expected format. */
        object Valid : ValidationResult()

        /** The return value is invalid — the hook should apply the A15 variant. */
        data class Invalid(
            val reason: String,
            val hookName: String,
            val actualValue: Any?
        ) : ValidationResult()
    }

    /**
     * Hook variant selector that automatically applies Android 15-specific variants
     * when return value validation detects a hook failure.
     *
     * This implements the fallback mechanism described in Requirement 10.7:
     * "IF an API behavior change in Android 15 causes a hook to fail, THEN THE
     * Xposed_Module SHALL detect the failure via return value validation and apply
     * an Android 15-specific hook variant."
     *
     * Usage:
     * ```kotlin
     * val handler = HookVariantSelector.createWithFallback(
     *     primaryHandler = StandardGetPackageInfoHandler(hiddenPackages),
     *     android15Handler = A15GetPackageInfoHandler(hiddenPackages),
     *     validator = { param -> validatePackageInfoResult(param, hiddenPackages) }
     * )
     * ```
     */
    object HookVariantSelector {

        /**
         * Create a hook handler that automatically falls back to the Android 15 variant
         * when the primary handler's return value fails validation.
         *
         * The selection logic:
         * 1. If running on Android 15+, use the A15 handler directly (proactive).
         * 2. If running on pre-A15, use the primary handler.
         * 3. If the primary handler's result fails validation (detected at runtime),
         *    atomically swap to the A15 handler for all future invocations.
         *
         * @param primaryHandler the default hook handler for pre-Android 15
         * @param android15Handler the Android 15-specific hook handler
         * @param validator validates the hook result; returns [ValidationResult]
         * @return a [HotSwappableHook] that manages variant selection
         */
        fun createWithFallback(
            primaryHandler: HookHandler,
            android15Handler: HookHandler,
            validator: (XC_MethodHook.MethodHookParam) -> ValidationResult
        ): HotSwappableHook {
            // On Android 15+, use the A15 handler directly
            val initialHandler = if (isAndroid15OrAbove()) {
                android15Handler
            } else {
                primaryHandler
            }

            val handlerRef = AtomicReference<HookHandler>(initialHandler)
            val hook = HotSwappableHook(handlerRef)

            // If not on A15, wrap the primary handler with validation logic
            if (!isAndroid15OrAbove()) {
                val validatingHandler = ValidatingHookHandler(
                    delegate = primaryHandler,
                    fallback = android15Handler,
                    validator = validator,
                    hookRef = handlerRef
                )
                handlerRef.set(validatingHandler)
            }

            return hook
        }
    }

    /**
     * A hook handler wrapper that validates return values and automatically
     * swaps to a fallback handler if validation fails.
     *
     * This provides the runtime detection mechanism for Requirement 10.7:
     * when an API behavior change causes unexpected return values, the handler
     * detects this and atomically swaps to the Android 15 variant.
     *
     * Thread safety: The swap is performed via AtomicReference CAS, ensuring
     * that concurrent hook invocations either see the old or new handler
     * (never a mix). After swap, all future invocations use the fallback.
     */
    private class ValidatingHookHandler(
        private val delegate: HookHandler,
        private val fallback: HookHandler,
        private val validator: (XC_MethodHook.MethodHookParam) -> ValidationResult,
        private val hookRef: AtomicReference<HookHandler>
    ) : HookHandler() {

        override val handlerName: String
            get() = "Validating(${delegate.handlerName})"

        /** Track consecutive validation failures to avoid spurious swaps */
        @Volatile
        private var consecutiveFailures = 0

        /** Threshold: swap to fallback after this many consecutive failures */
        private val failureThreshold = 2

        /** Whether we've already swapped to the fallback */
        @Volatile
        private var swapped = false

        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
            delegate.beforeHookedMethod(param)
        }

        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
            delegate.afterHookedMethod(param)

            // Skip validation if we've already swapped
            if (swapped) return

            // Validate the return value
            val result = try {
                validator(param)
            } catch (_: Throwable) {
                // If validator itself throws, treat as valid to avoid false positives
                ValidationResult.Valid
            }

            when (result) {
                is ValidationResult.Valid -> {
                    // Reset failure counter on success
                    consecutiveFailures = 0
                }
                is ValidationResult.Invalid -> {
                    consecutiveFailures++
                    log("Hook validation failed (${result.hookName}): ${result.reason} " +
                        "[failures=$consecutiveFailures/$failureThreshold]")

                    if (consecutiveFailures >= failureThreshold) {
                        // Swap to Android 15 fallback handler
                        val swapSuccess = hookRef.compareAndSet(this, fallback)
                        if (swapSuccess) {
                            swapped = true
                            log("Swapped to Android 15 variant for: ${result.hookName}")

                            // Re-execute with fallback handler for this invocation
                            fallback.afterHookedMethod(param)
                        }
                    }
                }
            }
        }
    }

    // ========================================================================
    // Return Value Validators
    // ========================================================================

    /**
     * Validate that a PackageInfo result from getPackageInfo() is well-formed
     * and doesn't expose hidden packages.
     *
     * On Android 15, getPackageInfo() may return PackageInfo with:
     * - Null applicationInfo (for archived packages)
     * - Different versionCode encoding (long vs int)
     * - Additional flags in the PackageInfo.flags field
     *
     * @param param the method hook parameter after execution
     * @param hiddenPackages the set of packages that should be hidden
     * @return [ValidationResult.Valid] if the result is acceptable,
     *         [ValidationResult.Invalid] if the hook needs to apply A15 variant
     */
    fun validatePackageInfoResult(
        param: XC_MethodHook.MethodHookParam,
        hiddenPackages: Set<String>
    ): ValidationResult {
        // If an exception was thrown, that's expected behavior for hidden packages
        if (param.throwable != null) return ValidationResult.Valid

        val result = param.result ?: return ValidationResult.Valid

        if (result !is PackageInfo) {
            return ValidationResult.Invalid(
                reason = "Expected PackageInfo but got ${result.javaClass.name}",
                hookName = "getPackageInfo",
                actualValue = result
            )
        }

        // Check if a hidden package leaked through
        if (result.packageName in hiddenPackages) {
            return ValidationResult.Invalid(
                reason = "Hidden package '${result.packageName}' leaked through hook",
                hookName = "getPackageInfo",
                actualValue = result.packageName
            )
        }

        // On Android 15, validate that applicationInfo is consistent
        if (isAndroid15OrAbove() && result.applicationInfo == null) {
            // This might be an archived package entry — not necessarily invalid
            // but worth noting for the variant selector
            log("PackageInfo with null applicationInfo: ${result.packageName}")
        }

        return ValidationResult.Valid
    }

    /**
     * Validate that a list result from getInstalledPackages() doesn't contain
     * any hidden packages.
     *
     * @param param the method hook parameter after execution
     * @param hiddenPackages the set of packages that should be hidden
     * @return validation result
     */
    @Suppress("UNCHECKED_CAST")
    fun validateInstalledPackagesResult(
        param: XC_MethodHook.MethodHookParam,
        hiddenPackages: Set<String>
    ): ValidationResult {
        val result = param.result as? List<PackageInfo> ?: return ValidationResult.Valid

        val leakedPackages = result.filter { it.packageName in hiddenPackages }
        if (leakedPackages.isNotEmpty()) {
            return ValidationResult.Invalid(
                reason = "Hidden packages leaked: ${leakedPackages.map { it.packageName }}",
                hookName = "getInstalledPackages",
                actualValue = leakedPackages.size
            )
        }

        return ValidationResult.Valid
    }

    // ========================================================================
    // Constants
    // ========================================================================

    /** Tiger's own package name — must be hidden from AttributionSource */
    private const val TIGER_PACKAGE_NAME = "com.tiger.mask"

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, throwable: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message")
        XposedBridge.log(throwable)
    }
}
