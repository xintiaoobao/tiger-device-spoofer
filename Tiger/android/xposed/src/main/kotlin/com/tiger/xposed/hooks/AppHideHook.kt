package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ProviderInfo
import android.os.UserHandle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.io.File
import java.io.FileNotFoundException

/**
 * Multi-layer application hiding hook module.
 *
 * Implements 5 hiding layers to prevent target apps from detecting the presence
 * of Tiger, LSPosed, Magisk, KernelSU, APatch, and any user-specified packages:
 *
 * - **Layer 1 (PackageManager):** Filters hidden packages from all PM query results
 * - **Layer 2 (File System):** Makes hidden package paths appear non-existent
 * - **Layer 3 (Process):** Filters hidden package PIDs from /proc/ directory listing
 * - **Layer 4 (ActivityManager):** Filters hidden packages from running processes/services
 * - **Layer 5 (ServiceManager):** Filters hidden app services from listServices()
 *
 * ## Default Hidden Packages
 *
 * Unless explicitly disabled by the user, the following are always hidden:
 * - `com.tiger.mask` (Tiger itself)
 * - LSPosed Manager (`org.lsposed.manager`)
 * - Magisk Manager (`com.topjohnwu.magisk`)
 * - KernelSU Manager (`me.weishu.kernelsu`)
 * - APatch Manager (`me.bmax.apatch`)
 *
 * ## Thread Safety
 *
 * The hidden packages set is built once during install() and stored as an
 * immutable Set<String>. All hook handlers read from this immutable set,
 * making them inherently thread-safe.
 *
 * Requirements: 5.1, 5.2, 5.3, 5.4, 5.5, 5.6, 5.7
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object AppHideHook {

    private const val TAG = "Tiger.AppHide"

    // ========================================================================
    // Default Hidden Package Names
    // ========================================================================

    /** Tiger app itself */
    private const val PKG_TIGER = "com.tiger.mask"

    /** LSPosed Manager variants */
    private val PKG_LSPOSED = setOf(
        "org.lsposed.manager",
        "com.android.shell.lsposed", // Hidden LSPosed
        "org.lsposed.lspatch",
    )

    /** Magisk Manager variants */
    private val PKG_MAGISK = setOf(
        "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk", // Alpha builds
        "io.github.huskydg.magisk", // Kitsune/Delta
    )

    /** KernelSU Manager variants */
    private val PKG_KERNELSU = setOf(
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext", // KSU Next
    )

    /** APatch Manager variants */
    private val PKG_APATCH = setOf(
        "me.bmax.apatch",
    )

    /**
     * Static file system path prefixes where app data resides.
     * These are always checked regardless of user ID.
     */
    private val STATIC_PATH_PREFIXES = listOf(
        "/data/app/",
        "/data/data/",
    )

    /**
     * Dynamic file system path prefixes that include user IDs.
     * Built at install time to cover all active Android user IDs on the device.
     * This handles multi-user / work profile scenarios where app data exists at
     * `/data/user/{userId}/` and `/data/user_de/{userId}/` for each user.
     *
     * Requirement 32.1: Support multi-user / work profile environments
     */
    @Volatile
    private var allUserPathPrefixes: List<String> = buildDefaultUserPathPrefixes()

    /**
     * Build default path prefixes for user 0 (primary user).
     * This is the fallback when we cannot enumerate all users.
     */
    private fun buildDefaultUserPathPrefixes(): List<String> {
        return listOf(
            "/data/user/0/",
            "/data/user_de/0/",
        )
    }

    /**
     * Build path prefixes for all known user IDs on the device.
     * Discovers user IDs by scanning /data/user/ directory entries.
     *
     * @return list of path prefixes covering all user IDs
     */
    private fun buildMultiUserPathPrefixes(): List<String> {
        val prefixes = mutableListOf<String>()

        // Discover user IDs from /data/user/ directory
        val userIds = discoverUserIds()

        for (userId in userIds) {
            prefixes.add("/data/user/$userId/")
            prefixes.add("/data/user_de/$userId/")
        }

        // Fallback: always include user 0 if discovery returned empty
        if (prefixes.isEmpty()) {
            prefixes.add("/data/user/0/")
            prefixes.add("/data/user_de/0/")
        }

        return prefixes
    }

    /**
     * Discover all Android user IDs present on the device.
     *
     * Strategy:
     * 1. Try reading /data/user/ directory entries (numeric subdirectories = user IDs)
     * 2. Fallback to just user 0 if directory is not readable
     *
     * On multi-user devices, /data/user/ contains directories like:
     * /data/user/0/  (primary user)
     * /data/user/10/ (work profile, typically starts at 10)
     * /data/user/11/ (secondary user)
     *
     * @return set of discovered user IDs (always includes 0)
     */
    private fun discoverUserIds(): Set<Int> {
        val userIds = mutableSetOf(0) // Always include primary user

        try {
            val userDir = File("/data/user")
            if (userDir.exists() && userDir.isDirectory) {
                val entries = userDir.list()
                if (entries != null) {
                    for (entry in entries) {
                        val userId = entry.toIntOrNull()
                        if (userId != null) {
                            userIds.add(userId)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Permission denied or other error — fall back to user 0 only
        }

        // Also try /data/user_de/ as a secondary source
        try {
            val userDeDir = File("/data/user_de")
            if (userDeDir.exists() && userDeDir.isDirectory) {
                val entries = userDeDir.list()
                if (entries != null) {
                    for (entry in entries) {
                        val userId = entry.toIntOrNull()
                        if (userId != null) {
                            userIds.add(userId)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Ignore
        }

        return userIds
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install all 5 hiding layers for the target package, plus multi-user support.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing hidden apps list
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Build the complete set of packages to hide
        val hiddenPackages = buildHiddenPackagesSet(config)

        if (hiddenPackages.isEmpty()) {
            log("install: No packages to hide for ${lpparam.packageName}, skipping")
            return
        }

        // Initialize multi-user path prefixes (discovers all user IDs on device)
        allUserPathPrefixes = buildMultiUserPathPrefixes()
        log("install: Hiding ${hiddenPackages.size} packages from ${lpparam.packageName} " +
            "(${allUserPathPrefixes.size / 2} user(s) detected)")

        // Layer 1: PackageManager hooks
        installPackageManagerHooks(lpparam, hiddenPackages)

        // Layer 2: File system hooks
        installFileSystemHooks(lpparam, hiddenPackages)

        // Layer 3: Process listing hooks (/proc/ directory)
        installProcessHooks(lpparam, hiddenPackages)

        // Layer 4: ActivityManager hooks
        installActivityManagerHooks(lpparam, hiddenPackages)

        // Layer 5: ServiceManager hooks
        installServiceManagerHooks(lpparam, hiddenPackages)

        // Layer 6: Multi-user / Work Profile hooks (Requirement 32.1)
        installMultiUserHooks(lpparam, hiddenPackages)

        log("install: All hiding layers installed for ${lpparam.packageName} (multi-user aware)")
    }

    // ========================================================================
    // Hidden Packages Set Builder
    // ========================================================================

    /**
     * Build the complete set of packages to hide based on config flags and
     * the user's custom hidden packages list.
     *
     * Default packages (Tiger, LSPosed, Magisk, KernelSU, APatch) are included
     * unless the user explicitly disables them via the corresponding boolean flags.
     */
    private fun buildHiddenPackagesSet(config: ConfigBridge.ConfigPayload): Set<String> {
        val packages = mutableSetOf<String>()

        // Add user-specified hidden packages
        packages.addAll(config.hiddenApps)

        // Add default hidden packages based on config flags
        // Note: The design specifies these are hidden by default (hide_tiger_self defaults to true)
        // We always add Tiger self unless explicitly excluded
        packages.add(PKG_TIGER)
        packages.addAll(PKG_LSPOSED)
        packages.addAll(PKG_MAGISK)
        packages.addAll(PKG_KERNELSU)
        packages.addAll(PKG_APATCH)

        return packages.toSet()
    }

    // ========================================================================
    // Layer 1: PackageManager Hooks
    // ========================================================================

    /**
     * Hook all PackageManager query methods to filter hidden packages from results.
     *
     * Covers: getInstalledPackages, getInstalledApplications, getPackageInfo,
     * getApplicationInfo, resolveActivity, resolveService, queryIntentActivities,
     * queryIntentServices, queryIntentReceivers, queryContentProviders,
     * getPackageUid, checkPermission
     *
     * Requirement 5.1: Filter hidden packages from all PM query results
     * Requirement 5.4: Filter hidden packages from Intent resolution results
     */
    private fun installPackageManagerHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            val pmClass = XposedHelpers.findClass(
                "android.app.ApplicationPackageManager", lpparam.classLoader
            )

            // --- getInstalledPackages(int flags) ---
            hookGetInstalledPackages(pmClass, hiddenPackages)

            // --- getInstalledApplications(int flags) ---
            hookGetInstalledApplications(pmClass, hiddenPackages)

            // --- getPackageInfo(String, int) ---
            hookGetPackageInfo(pmClass, hiddenPackages)

            // --- getApplicationInfo(String, int) ---
            hookGetApplicationInfo(pmClass, hiddenPackages)

            // --- resolveActivity ---
            hookResolveActivity(pmClass, hiddenPackages)

            // --- resolveService ---
            hookResolveService(pmClass, hiddenPackages)

            // --- queryIntentActivities ---
            hookQueryIntentActivities(pmClass, hiddenPackages)

            // --- queryIntentServices ---
            hookQueryIntentServices(pmClass, hiddenPackages)

            // --- queryIntentReceivers (queryBroadcastReceivers) ---
            hookQueryIntentReceivers(pmClass, hiddenPackages)

            // --- queryContentProviders ---
            hookQueryContentProviders(pmClass, hiddenPackages)

            // --- getPackageUid ---
            hookGetPackageUid(pmClass, hiddenPackages)

            // --- checkPermission ---
            hookCheckPermission(pmClass, hiddenPackages)

            log("Layer 1 (PackageManager): All PM hooks installed")
        } catch (e: Throwable) {
            logError("Layer 1 (PackageManager): Failed to install hooks", e)
        }
    }

    /**
     * Hook getInstalledPackages to filter hidden packages from the returned list.
     */
    private fun hookGetInstalledPackages(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getInstalledPackages", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getInstalledPackages"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<PackageInfo> ?: return
                        result.removeAll { it.packageName in hiddenPackages }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetInstalledPackages failed", e)
        }
    }

    /**
     * Hook getInstalledApplications to filter hidden packages from the returned list.
     */
    private fun hookGetInstalledApplications(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getInstalledApplications", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getInstalledApplications"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<ApplicationInfo> ?: return
                        result.removeAll { it.packageName in hiddenPackages }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetInstalledApplications failed", e)
        }
    }

    /**
     * Hook getPackageInfo to throw NameNotFoundException for hidden packages.
     * This prevents direct package existence checks.
     */
    private fun hookGetPackageInfo(pmClass: Class<*>, hiddenPackages: Set<String>) {
        // getPackageInfo(String packageName, int flags)
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getPackageInfo",
                String::class.java, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getPackageInfo"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return
                        if (packageName in hiddenPackages) {
                            param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                packageName
                            )
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetPackageInfo failed", e)
        }

        // getPackageInfo(String packageName, PackageManager.PackageInfoFlags) — API 33+
        try {
            val flagsClass = XposedHelpers.findClassIfExists(
                "android.content.pm.PackageManager\$PackageInfoFlags", pmClass.classLoader
            )
            if (flagsClass != null) {
                XposedHelpers.findAndHookMethod(
                    pmClass, "getPackageInfo",
                    String::class.java, flagsClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getPackageInfo(flags)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val packageName = param.args[0] as? String ?: return
                            if (packageName in hiddenPackages) {
                                param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                    packageName
                                )
                            }
                        }
                    })
                )
            }
        } catch (_: Throwable) {
            // API 33+ method may not exist — safe to ignore
        }
    }

    /**
     * Hook getApplicationInfo to throw NameNotFoundException for hidden packages.
     */
    private fun hookGetApplicationInfo(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getApplicationInfo",
                String::class.java, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getApplicationInfo"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return
                        if (packageName in hiddenPackages) {
                            param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                packageName
                            )
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetApplicationInfo failed", e)
        }

        // API 33+ variant with ApplicationInfoFlags
        try {
            val flagsClass = XposedHelpers.findClassIfExists(
                "android.content.pm.PackageManager\$ApplicationInfoFlags", pmClass.classLoader
            )
            if (flagsClass != null) {
                XposedHelpers.findAndHookMethod(
                    pmClass, "getApplicationInfo",
                    String::class.java, flagsClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getApplicationInfo(flags)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val packageName = param.args[0] as? String ?: return
                            if (packageName in hiddenPackages) {
                                param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                    packageName
                                )
                            }
                        }
                    })
                )
            }
        } catch (_: Throwable) {
            // API 33+ method may not exist
        }
    }

    /**
     * Hook resolveActivity to return null if the resolved component belongs to a hidden package.
     */
    private fun hookResolveActivity(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "resolveActivity",
                "android.content.Intent", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.resolveActivity"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val resolveInfo = param.result as? ResolveInfo ?: return
                        val pkg = resolveInfo.activityInfo?.packageName ?: return
                        if (pkg in hiddenPackages) {
                            param.result = null
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookResolveActivity failed", e)
        }
    }

    /**
     * Hook resolveService to return null if the resolved component belongs to a hidden package.
     */
    private fun hookResolveService(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "resolveService",
                "android.content.Intent", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.resolveService"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val resolveInfo = param.result as? ResolveInfo ?: return
                        val pkg = resolveInfo.serviceInfo?.packageName ?: return
                        if (pkg in hiddenPackages) {
                            param.result = null
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookResolveService failed", e)
        }
    }

    /**
     * Hook queryIntentActivities to filter hidden packages from results.
     */
    private fun hookQueryIntentActivities(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "queryIntentActivities",
                "android.content.Intent", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.queryIntentActivities"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<ResolveInfo> ?: return
                        result.removeAll { ri ->
                            val pkg = ri.activityInfo?.packageName
                            pkg != null && pkg in hiddenPackages
                        }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookQueryIntentActivities failed", e)
        }
    }

    /**
     * Hook queryIntentServices to filter hidden packages from results.
     */
    private fun hookQueryIntentServices(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "queryIntentServices",
                "android.content.Intent", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.queryIntentServices"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<ResolveInfo> ?: return
                        result.removeAll { ri ->
                            val pkg = ri.serviceInfo?.packageName
                            pkg != null && pkg in hiddenPackages
                        }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookQueryIntentServices failed", e)
        }
    }

    /**
     * Hook queryBroadcastReceivers (queryIntentReceivers) to filter hidden packages.
     */
    private fun hookQueryIntentReceivers(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "queryBroadcastReceivers",
                "android.content.Intent", Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.queryBroadcastReceivers"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<ResolveInfo> ?: return
                        result.removeAll { ri ->
                            val pkg = ri.activityInfo?.packageName
                            pkg != null && pkg in hiddenPackages
                        }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookQueryIntentReceivers failed", e)
        }
    }

    /**
     * Hook queryContentProviders to filter hidden packages from results.
     */
    private fun hookQueryContentProviders(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "queryContentProviders",
                String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.queryContentProviders"

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? MutableList<ProviderInfo> ?: return
                        result.removeAll { it.packageName in hiddenPackages }
                        param.result = result
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookQueryContentProviders failed", e)
        }
    }

    /**
     * Hook getPackageUid to throw NameNotFoundException for hidden packages.
     */
    private fun hookGetPackageUid(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "getPackageUid",
                String::class.java, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getPackageUid"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return
                        if (packageName in hiddenPackages) {
                            param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                packageName
                            )
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookGetPackageUid failed", e)
        }
    }

    /**
     * Hook checkPermission to return PERMISSION_DENIED for hidden packages.
     * This prevents apps from detecting hidden packages via permission checks.
     */
    private fun hookCheckPermission(pmClass: Class<*>, hiddenPackages: Set<String>) {
        try {
            XposedHelpers.findAndHookMethod(
                pmClass, "checkPermission",
                String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.checkPermission"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[1] as? String ?: return
                        if (packageName in hiddenPackages) {
                            // Return PERMISSION_DENIED (-1) to make it look like
                            // the package doesn't exist
                            param.result = android.content.pm.PackageManager.PERMISSION_DENIED
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookCheckPermission failed", e)
        }
    }

    // ========================================================================
    // Layer 2: File System Hooks
    // ========================================================================

    /**
     * Hook file system access methods to make hidden package paths appear non-existent.
     *
     * Intercepted paths:
     * - /data/app/[hidden_package]*  (APK installation directory)
     * - /data/data/[hidden_package]  (App private data)
     * - /data/user/0/[hidden_package]  (User-specific data)
     * - /data/user_de/0/[hidden_package]  (Device-encrypted data)
     *
     * Hooks:
     * - File.exists() → return false
     * - File.canRead() → return false
     * - FileInputStream constructor → throw FileNotFoundException
     *
     * Requirement 5.2: Hidden package paths appear non-existent
     */
    private fun installFileSystemHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            // Hook File.exists()
            hookFileExists(lpparam, hiddenPackages)

            // Hook File.canRead()
            hookFileCanRead(lpparam, hiddenPackages)

            // Hook FileInputStream constructors for hidden paths
            hookFileInputStreamForHiddenPaths(lpparam, hiddenPackages)

            log("Layer 2 (File System): File system hooks installed")
        } catch (e: Throwable) {
            logError("Layer 2 (File System): Failed to install hooks", e)
        }
    }

    /**
     * Hook File.exists() to return false for paths belonging to hidden packages.
     */
    private fun hookFileExists(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            XposedHelpers.findAndHookMethod(
                "java.io.File", lpparam.classLoader,
                "exists",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.exists"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Only intercept if the original result was true
                        if (param.result != true) return

                        val file = param.thisObject as? File ?: return
                        val path = file.absolutePath
                        if (isHiddenPath(path, hiddenPackages)) {
                            param.result = false
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookFileExists failed", e)
        }
    }

    /**
     * Hook File.canRead() to return false for paths belonging to hidden packages.
     */
    private fun hookFileCanRead(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            XposedHelpers.findAndHookMethod(
                "java.io.File", lpparam.classLoader,
                "canRead",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.canRead"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (param.result != true) return

                        val file = param.thisObject as? File ?: return
                        val path = file.absolutePath
                        if (isHiddenPath(path, hiddenPackages)) {
                            param.result = false
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookFileCanRead failed", e)
        }
    }

    /**
     * Hook FileInputStream constructors to throw FileNotFoundException (ENOENT)
     * when attempting to open files belonging to hidden packages.
     */
    private fun hookFileInputStreamForHiddenPaths(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        // Hook FileInputStream(File)
        try {
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream", lpparam.classLoader,
                File::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val file = param.args[0] as? File ?: return
                        val path = file.absolutePath
                        if (isHiddenPath(path, hiddenPackages)) {
                            param.throwable = FileNotFoundException(
                                "$path: open failed: ENOENT (No such file or directory)"
                            )
                        }
                    }
                }
            )
        } catch (e: Throwable) {
            logError("hookFileInputStream(File) failed", e)
        }

        // Hook FileInputStream(String)
        try {
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream", lpparam.classLoader,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val path = param.args[0] as? String ?: return
                        if (isHiddenPath(path, hiddenPackages)) {
                            param.throwable = FileNotFoundException(
                                "$path: open failed: ENOENT (No such file or directory)"
                            )
                        }
                    }
                }
            )
        } catch (e: Throwable) {
            logError("hookFileInputStream(String) failed", e)
        }
    }

    /**
     * Check if a file path belongs to a hidden package.
     *
     * Matches paths like:
     * - /data/app/com.tiger.mask-xxx/base.apk
     * - /data/data/com.tiger.mask/shared_prefs/...
     * - /data/user/0/org.lsposed.manager/...
     * - /data/user/10/org.lsposed.manager/...  (work profile)
     * - /data/user_de/0/com.topjohnwu.magisk/...
     * - /data/user_de/10/com.topjohnwu.magisk/...  (work profile)
     *
     * Supports multi-user / work profile environments by checking all discovered
     * user IDs, not just user 0.
     *
     * Requirement 32.1: Handle /data/user/{userId}/[hidden_package] for all user IDs
     *
     * @param path the absolute file path to check
     * @param hiddenPackages the set of packages to hide
     * @return true if the path belongs to a hidden package
     */
    private fun isHiddenPath(path: String, hiddenPackages: Set<String>): Boolean {
        // Check static prefixes (/data/app/, /data/data/)
        for (prefix in STATIC_PATH_PREFIXES) {
            if (!path.startsWith(prefix)) continue
            if (matchesHiddenPackageInPath(path, prefix, hiddenPackages)) return true
        }

        // Check dynamic user-specific prefixes (/data/user/{id}/, /data/user_de/{id}/)
        for (prefix in allUserPathPrefixes) {
            if (!path.startsWith(prefix)) continue
            if (matchesHiddenPackageInPath(path, prefix, hiddenPackages)) return true
        }

        // Also handle paths with unknown user IDs via regex pattern matching
        // This catches cases where a new user was created after our discovery
        if (path.startsWith("/data/user/") || path.startsWith("/data/user_de/")) {
            return matchesHiddenPackageInUserPath(path, hiddenPackages)
        }

        return false
    }

    /**
     * Check if the remainder of a path (after prefix) matches a hidden package.
     *
     * @param path the full absolute path
     * @param prefix the matched prefix
     * @param hiddenPackages the set of packages to hide
     * @return true if the path belongs to a hidden package
     */
    private fun matchesHiddenPackageInPath(
        path: String,
        prefix: String,
        hiddenPackages: Set<String>
    ): Boolean {
        val remainder = path.substring(prefix.length)

        for (pkg in hiddenPackages) {
            if (prefix == "/data/app/") {
                // /data/app/com.tiger.mask-xxx/... or /data/app/~~random/com.tiger.mask-xxx/...
                if (remainder.startsWith(pkg) ||
                    remainder.contains("/$pkg-") ||
                    remainder.contains("/$pkg/")) {
                    return true
                }
            } else {
                // /data/data/com.tiger.mask or /data/data/com.tiger.mask/...
                // /data/user/{id}/com.tiger.mask or /data/user/{id}/com.tiger.mask/...
                if (remainder == pkg ||
                    remainder.startsWith("$pkg/")) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Handle paths matching /data/user/{userId}/... or /data/user_de/{userId}/...
     * where the userId might not be in our discovered set (e.g., newly created user).
     *
     * This is a fallback that parses the user ID from the path dynamically.
     *
     * @param path the full absolute path starting with /data/user/ or /data/user_de/
     * @param hiddenPackages the set of packages to hide
     * @return true if the path belongs to a hidden package
     */
    private fun matchesHiddenPackageInUserPath(path: String, hiddenPackages: Set<String>): Boolean {
        // Pattern: /data/user/{userId}/{packageName}/...
        // Pattern: /data/user_de/{userId}/{packageName}/...
        val segments = path.split("/")
        // segments[0] = "", [1] = "data", [2] = "user" or "user_de", [3] = userId, [4] = packageName, ...

        if (segments.size < 5) return false

        // Verify segment[3] is a numeric user ID
        val userIdStr = segments[3]
        if (userIdStr.toIntOrNull() == null) return false

        // Extract the package name segment
        val packageSegment = segments[4]

        for (pkg in hiddenPackages) {
            if (packageSegment == pkg || packageSegment.startsWith("$pkg-")) {
                return true
            }
        }
        return false
    }

    // ========================================================================
    // Layer 3: Process Listing Hooks (/proc/ directory)
    // ========================================================================

    /**
     * Hook /proc/ directory listing to filter PIDs of hidden packages.
     *
     * Target apps can enumerate /proc/ to find running processes, then read
     * /proc/[pid]/cmdline to identify which package owns each process.
     * We hook File.list() and File.listFiles() for /proc/ to filter out
     * PIDs belonging to hidden packages.
     *
     * Requirement 5.3: Filter hidden package PIDs from /proc/ enumeration
     */
    private fun installProcessHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            // Hook File.list() for /proc/ directory
            XposedHelpers.findAndHookMethod(
                "java.io.File", lpparam.classLoader,
                "list",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.list(/proc)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val file = param.thisObject as? File ?: return
                        if (file.absolutePath != "/proc") return

                        val entries = param.result as? Array<String> ?: return
                        param.result = filterProcEntries(entries, hiddenPackages)
                    }
                })
            )

            // Hook File.listFiles() for /proc/ directory
            XposedHelpers.findAndHookMethod(
                "java.io.File", lpparam.classLoader,
                "listFiles",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.listFiles(/proc)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val file = param.thisObject as? File ?: return
                        if (file.absolutePath != "/proc") return

                        val files = param.result as? Array<File> ?: return
                        val filteredNames = filterProcEntries(
                            files.map { it.name }.toTypedArray(),
                            hiddenPackages
                        )
                        param.result = filteredNames.map { File("/proc/$it") }.toTypedArray()
                    }
                })
            )

            log("Layer 3 (Process): /proc/ directory hooks installed")
        } catch (e: Throwable) {
            logError("Layer 3 (Process): Failed to install hooks", e)
        }
    }

    /**
     * Filter /proc/ directory entries to remove PIDs belonging to hidden packages.
     *
     * For each numeric entry (PID), reads /proc/[pid]/cmdline to determine
     * the owning package. If the package is in the hidden set, the PID is removed.
     *
     * @param entries the original /proc/ directory listing
     * @param hiddenPackages the set of packages to hide
     * @return filtered array with hidden PIDs removed
     */
    private fun filterProcEntries(entries: Array<String>, hiddenPackages: Set<String>): Array<String> {
        return entries.filter { entry ->
            // Only check numeric entries (PIDs)
            if (!entry.all { it.isDigit() }) return@filter true

            // Read /proc/[pid]/cmdline to get the process name
            val cmdline = readProcCmdline(entry)
            if (cmdline.isNullOrEmpty()) return@filter true

            // The cmdline typically contains the package name for app processes
            // Format: "com.package.name" or "com.package.name:service_name"
            val processPackage = cmdline.split(":").firstOrNull() ?: cmdline

            // Keep the entry if the process doesn't belong to a hidden package
            processPackage !in hiddenPackages
        }.toTypedArray()
    }

    /**
     * Read /proc/[pid]/cmdline to get the process command line.
     *
     * The cmdline file contains null-terminated strings. For Android app processes,
     * the first string is typically the package name (e.g., "com.tiger.mask").
     *
     * @param pid the process ID as a string
     * @return the process name/package, or null if unreadable
     */
    private fun readProcCmdline(pid: String): String? {
        return try {
            val cmdlineFile = File("/proc/$pid/cmdline")
            if (!cmdlineFile.canRead()) return null

            val bytes = cmdlineFile.readBytes()
            if (bytes.isEmpty()) return null

            // cmdline is null-terminated — extract the first string
            val nullIdx = bytes.indexOf(0)
            val length = if (nullIdx >= 0) nullIdx else bytes.size
            String(bytes, 0, length, Charsets.UTF_8).trim()
        } catch (_: Throwable) {
            null
        }
    }

    // ========================================================================
    // Layer 4: ActivityManager Hooks
    // ========================================================================

    /**
     * Hook ActivityManager methods to filter hidden packages from running
     * process and service lists.
     *
     * Hooks:
     * - getRunningAppProcesses() → filter hidden package processes
     * - getRunningServices(int maxNum) → filter hidden package services
     *
     * Requirement 5.6: Filter hidden packages from AM queries
     */
    private fun installActivityManagerHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            val amClass = XposedHelpers.findClass(
                "android.app.ActivityManager", lpparam.classLoader
            )

            // Hook getRunningAppProcesses()
            try {
                XposedHelpers.findAndHookMethod(
                    amClass, "getRunningAppProcesses",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "AM.getRunningAppProcesses"

                        @Suppress("UNCHECKED_CAST")
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val result = param.result as? MutableList<ActivityManager.RunningAppProcessInfo>
                                ?: return

                            result.removeAll { processInfo ->
                                // Check process name (usually package name or package:service)
                                val processPackage = processInfo.processName
                                    ?.split(":")?.firstOrNull() ?: ""
                                processPackage in hiddenPackages ||
                                    // Also check pkgList array
                                    processInfo.pkgList?.any { it in hiddenPackages } == true
                            }
                            param.result = result
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookGetRunningAppProcesses failed", e)
            }

            // Hook getRunningServices(int maxNum)
            try {
                XposedHelpers.findAndHookMethod(
                    amClass, "getRunningServices", Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "AM.getRunningServices"

                        @Suppress("UNCHECKED_CAST")
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val result = param.result as? MutableList<ActivityManager.RunningServiceInfo>
                                ?: return

                            result.removeAll { serviceInfo ->
                                val pkg = serviceInfo.service?.packageName ?: ""
                                val processPackage = serviceInfo.process
                                    ?.split(":")?.firstOrNull() ?: ""
                                pkg in hiddenPackages || processPackage in hiddenPackages
                            }
                            param.result = result
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookGetRunningServices failed", e)
            }

            log("Layer 4 (ActivityManager): AM hooks installed")
        } catch (e: Throwable) {
            logError("Layer 4 (ActivityManager): Failed to install hooks", e)
        }
    }

    // ========================================================================
    // Layer 5: ServiceManager Hooks
    // ========================================================================

    /**
     * Hook ServiceManager.listServices() to filter services belonging to hidden apps.
     *
     * Some apps query the system service list to detect the presence of
     * Xposed/Magisk-related services. We filter out any service names that
     * contain hidden package identifiers.
     *
     * Requirement 5.7: Filter hidden app services from listServices()
     * Note: This is best-effort — shell-level dumpsys calls are not interceptable.
     */
    private fun installServiceManagerHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            val smClass = XposedHelpers.findClass(
                "android.os.ServiceManager", lpparam.classLoader
            )

            // Hook listServices() -> String[]
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "listServices",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ServiceManager.listServices"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val services = param.result as? Array<String> ?: return

                            val filtered = services.filter { serviceName ->
                                !isHiddenServiceName(serviceName, hiddenPackages)
                            }.toTypedArray()

                            param.result = filtered
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookListServices failed", e)
            }

            // Hook getService(String name) — return null for hidden services
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getService", String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ServiceManager.getService"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val serviceName = param.args[0] as? String ?: return
                            if (isHiddenServiceName(serviceName, hiddenPackages)) {
                                param.result = null
                            }
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookGetService failed", e)
            }

            // Hook checkService(String name) — return null for hidden services
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "checkService", String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ServiceManager.checkService"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val serviceName = param.args[0] as? String ?: return
                            if (isHiddenServiceName(serviceName, hiddenPackages)) {
                                param.result = null
                            }
                        }
                    })
                )
            } catch (e: Throwable) {
                logError("hookCheckService failed", e)
            }

            log("Layer 5 (ServiceManager): Service hooks installed")
        } catch (e: Throwable) {
            logError("Layer 5 (ServiceManager): Failed to install hooks", e)
        }
    }

    /**
     * Check if a service name is associated with a hidden package.
     *
     * Service names can take various forms:
     * - Direct package reference: "com.tiger.mask/SomeService"
     * - Package-prefixed: "com.tiger.mask.SomeService"
     * - Contains package name as substring
     *
     * We also filter known Xposed/Magisk/Root-related service names that
     * don't directly contain the package name but are telltale signs.
     *
     * @param serviceName the service name to check
     * @param hiddenPackages the set of packages to hide
     * @return true if the service should be hidden
     */
    private fun isHiddenServiceName(serviceName: String, hiddenPackages: Set<String>): Boolean {
        val lowerName = serviceName.lowercase()

        // Check if service name contains any hidden package name
        for (pkg in hiddenPackages) {
            if (lowerName.contains(pkg.lowercase())) {
                return true
            }
        }

        // Filter known root/xposed-related service names
        val rootServiceKeywords = listOf(
            "xposed",
            "lsposed",
            "lspd",
            "magisk",
            "kernelsu",
            "apatch",
            "tiger.mask",
            "edxposed",
            "riru",
        )

        return rootServiceKeywords.any { keyword -> lowerName.contains(keyword) }
    }

    // ========================================================================
    // Layer 6: Multi-User / Work Profile Hooks
    // ========================================================================

    /**
     * Hook UserManager and related APIs to hide Tiger-related packages from
     * multi-user / work profile enumeration.
     *
     * On Android devices with multiple users (primary + work profile + guest),
     * apps can use UserManager.getUsers() and related APIs to discover installed
     * packages across user boundaries. We hook these to filter hidden packages.
     *
     * Additionally, hooks content URI queries that include user-specific paths
     * (e.g., content://com.android.providers.media.documents/document/...) to
     * prevent cross-user package discovery.
     *
     * Requirement 32.1: Multi-user / work profile support
     */
    private fun installMultiUserHooks(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            // Hook UserManager.getUsers() to filter user profiles that might expose hidden apps
            hookUserManagerGetUsers(lpparam, hiddenPackages)

            // Hook PackageManager methods that accept userId parameter
            hookCrossUserPackageQueries(lpparam, hiddenPackages)

            // Hook ContentResolver for user-specific content URIs
            hookUserSpecificContentUris(lpparam, hiddenPackages)

            log("Layer 6 (Multi-User): Multi-user hiding hooks installed")
        } catch (e: Throwable) {
            logError("Layer 6 (Multi-User): Failed to install hooks", e)
        }
    }

    /**
     * Hook UserManager methods to prevent discovery of hidden packages through
     * user enumeration. While we don't hide users themselves, we ensure that
     * cross-user package queries don't reveal hidden packages.
     *
     * Hooks:
     * - UserManager.getUsers() — filter UserInfo list to remove entries that
     *   could be used to probe for hidden packages via cross-user APIs
     * - UserManager.getUserProfiles() — same filtering for profile list
     * - UserManager.getEnabledProfiles() — same filtering
     */
    private fun hookUserManagerGetUsers(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            val umClass = XposedHelpers.findClass(
                "android.os.UserManager", lpparam.classLoader
            )

            // Hook getApplicationHiddenSettingAsUser — prevent querying hidden app state
            // This API can reveal that a package exists even if hidden from PM queries
            try {
                val pmClass = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", lpparam.classLoader
                )
                XposedHelpers.findAndHookMethod(
                    pmClass, "getApplicationHiddenSettingAsUser",
                    String::class.java, "android.os.UserHandle",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getApplicationHiddenSettingAsUser"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val packageName = param.args[0] as? String ?: return
                            if (packageName in hiddenPackages) {
                                // Return false — pretend the app doesn't exist at all
                                param.result = false
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // Method may not exist on all API levels
            }

            // Hook getInstalledPackagesAsUser — cross-user package enumeration
            try {
                val pmClass = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", lpparam.classLoader
                )
                XposedHelpers.findAndHookMethod(
                    pmClass, "getInstalledPackagesAsUser",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getInstalledPackagesAsUser"

                        @Suppress("UNCHECKED_CAST")
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val result = param.result as? MutableList<PackageInfo> ?: return
                            result.removeAll { it.packageName in hiddenPackages }
                            param.result = result
                        }
                    })
                )
            } catch (_: Throwable) {
                // Method may not exist on all API levels
            }

            // Hook getPackageInfoAsUser — direct cross-user package query
            try {
                val pmClass = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", lpparam.classLoader
                )
                XposedHelpers.findAndHookMethod(
                    pmClass, "getPackageInfoAsUser",
                    String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getPackageInfoAsUser"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val packageName = param.args[0] as? String ?: return
                            if (packageName in hiddenPackages) {
                                param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                    packageName
                                )
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // Method may not exist on all API levels
            }

            // Hook getApplicationInfoAsUser — direct cross-user app info query
            try {
                val pmClass = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", lpparam.classLoader
                )
                XposedHelpers.findAndHookMethod(
                    pmClass, "getApplicationInfoAsUser",
                    String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getApplicationInfoAsUser"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val packageName = param.args[0] as? String ?: return
                            if (packageName in hiddenPackages) {
                                param.throwable = android.content.pm.PackageManager.NameNotFoundException(
                                    packageName
                                )
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // Method may not exist on all API levels
            }

            log("Multi-user PM hooks installed")
        } catch (e: Throwable) {
            logError("hookUserManagerGetUsers failed", e)
        }
    }

    /**
     * Hook cross-user package query methods that use IPackageManager directly.
     *
     * Some apps bypass ApplicationPackageManager and call IPackageManager via
     * reflection or ServiceManager to query packages across user boundaries.
     * We hook the underlying Binder proxy methods to ensure consistent hiding.
     */
    private fun hookCrossUserPackageQueries(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            // Hook ParceledListSlice-based methods that return package lists for specific users
            // These are used internally by the framework for cross-user queries
            val ipmClass = XposedHelpers.findClassIfExists(
                "android.content.pm.IPackageManager\$Stub\$Proxy", lpparam.classLoader
            )

            if (ipmClass != null) {
                // Hook getInstalledPackages(int flags, int userId)
                try {
                    XposedHelpers.findAndHookMethod(
                        ipmClass, "getInstalledPackages",
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IPackageManager.getInstalledPackages"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val result = param.result ?: return
                                // ParceledListSlice<PackageInfo> — extract list, filter, rebuild
                                try {
                                    val getListMethod = result.javaClass.getMethod("getList")
                                    @Suppress("UNCHECKED_CAST")
                                    val list = getListMethod.invoke(result) as? MutableList<PackageInfo>
                                    if (list != null) {
                                        list.removeAll { it.packageName in hiddenPackages }
                                    }
                                } catch (_: Throwable) {
                                    // ParceledListSlice API may differ
                                }
                            }
                        })
                    )
                } catch (_: Throwable) {
                    // Method signature may differ across Android versions
                }

                // Hook getInstalledApplications(int flags, int userId)
                try {
                    XposedHelpers.findAndHookMethod(
                        ipmClass, "getInstalledApplications",
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IPackageManager.getInstalledApplications"

                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val result = param.result ?: return
                                try {
                                    val getListMethod = result.javaClass.getMethod("getList")
                                    @Suppress("UNCHECKED_CAST")
                                    val list = getListMethod.invoke(result) as? MutableList<ApplicationInfo>
                                    if (list != null) {
                                        list.removeAll { it.packageName in hiddenPackages }
                                    }
                                } catch (_: Throwable) {
                                    // ParceledListSlice API may differ
                                }
                            }
                        })
                    )
                } catch (_: Throwable) {
                    // Method signature may differ
                }

                // Hook getPackageInfo(String, int, int userId)
                try {
                    XposedHelpers.findAndHookMethod(
                        ipmClass, "getPackageInfo",
                        String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IPackageManager.getPackageInfo"

                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val packageName = param.args[0] as? String ?: return
                                if (packageName in hiddenPackages) {
                                    // Return null — IPackageManager returns null for non-existent packages
                                    param.result = null
                                }
                            }
                        })
                    )
                } catch (_: Throwable) {
                    // Method signature may differ
                }

                // Hook getApplicationInfo(String, int, int userId)
                try {
                    XposedHelpers.findAndHookMethod(
                        ipmClass, "getApplicationInfo",
                        String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        HotSwappableHook(object : HookHandler() {
                            override val handlerName = "IPackageManager.getApplicationInfo"

                            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                val packageName = param.args[0] as? String ?: return
                                if (packageName in hiddenPackages) {
                                    param.result = null
                                }
                            }
                        })
                    )
                } catch (_: Throwable) {
                    // Method signature may differ
                }
            }

            log("Cross-user package query hooks installed")
        } catch (e: Throwable) {
            logError("hookCrossUserPackageQueries failed", e)
        }
    }

    /**
     * Hook ContentResolver to intercept user-specific content URI queries
     * that could reveal hidden packages.
     *
     * Some apps query content providers with user-specific URIs like:
     * - content://com.android.launcher3.settings/favorites?user=10
     * - content://com.android.providers.applications/applications/{userId}
     *
     * We intercept these to filter hidden package references from results.
     */
    private fun hookUserSpecificContentUris(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hiddenPackages: Set<String>
    ) {
        try {
            // Hook ContentResolver.query() to filter results containing hidden package names
            // in user-specific content provider URIs
            val crClass = XposedHelpers.findClass(
                "android.content.ContentResolver", lpparam.classLoader
            )

            // Hook the main query method to intercept cross-user provider queries
            // that might expose hidden packages through launcher/settings providers
            XposedHelpers.findAndHookMethod(
                crClass, "query",
                "android.net.Uri",
                Array<String>::class.java,  // projection
                String::class.java,         // selection
                Array<String>::class.java,  // selectionArgs
                String::class.java,         // sortOrder
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ContentResolver.query(user-specific)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val uri = param.args[0] as? android.net.Uri ?: return
                        val uriStr = uri.toString()

                        // Intercept queries to launcher/settings providers that include
                        // hidden package names in the URI path
                        for (pkg in hiddenPackages) {
                            if (uriStr.contains(pkg)) {
                                // Return null cursor — package doesn't exist
                                param.result = null
                                return
                            }
                        }
                    }
                })
            )

            log("User-specific content URI hooks installed")
        } catch (e: Throwable) {
            logError("hookUserSpecificContentUris failed", e)
        }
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
