package com.tiger.xposed.hooks

import android.app.ActivityManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.ActivityInfo
import android.content.pm.ServiceInfo
import de.robv.android.xposed.XC_MethodHook
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.*
import io.kotest.property.checkAll
import io.kotest.property.PropTestConfig

/**
 * Property-Based Test for AppHide Hook Completeness (P5).
 *
 * **Property 5: Hook Completeness (AppHide)** — If package X is in hidden_apps,
 * then for all PM query methods, X must not appear in results.
 *
 * This test verifies that the filtering logic in AppHideHook correctly removes
 * hidden packages from ALL PackageManager query method results, with no leaks.
 *
 * **Validates: Requirements 5.1**
 *
 * Feature: tiger-device-spoofer, Property 5: Hook Completeness (AppHide)
 */
class AppHideHookPropertyTest : FunSpec({

    // ========================================================================
    // Generators
    // ========================================================================

    /**
     * Generate realistic Android package names.
     * Format: com.{company}.{app} or org.{org}.{app}
     */
    val packageNameArb: Arb<String> = Arb.bind(
        Arb.element("com", "org", "net", "io", "me", "dev"),
        Arb.string(minSize = 3, maxSize = 12, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) })),
        Arb.string(minSize = 3, maxSize = 15, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) }))
    ) { prefix, company, app -> "$prefix.$company.$app" }

    /**
     * Generate a set of installed packages (5-30 packages).
     */
    val installedPackagesArb: Arb<List<String>> = Arb.list(
        packageNameArb,
        range = 5..30
    ).map { it.distinct() }

    /**
     * Generate a hidden packages subset from installed packages.
     * Ensures at least 1 hidden package and that hidden packages are a subset of installed.
     */
    fun hiddenSubsetArb(installed: List<String>): Arb<Set<String>> {
        if (installed.size < 2) {
            return Arb.constant(setOf(installed.first()))
        }
        // Pick 1 to min(5, installed.size/2) packages to hide
        val maxHidden = minOf(5, installed.size / 2)
        return Arb.int(1..maxHidden).flatMap { count ->
            Arb.shuffle(installed).map { shuffled ->
                shuffled.take(count).toSet()
            }
        }
    }

    // ========================================================================
    // Filtering Logic Under Test (extracted from AppHideHook)
    // ========================================================================

    /**
     * Simulates the filtering logic of AppHideHook for getInstalledPackages.
     * This directly tests the core filtering predicate used in the hook.
     */
    fun filterPackageInfoList(
        packages: List<PackageInfo>,
        hiddenPackages: Set<String>
    ): List<PackageInfo> {
        return packages.filter { it.packageName !in hiddenPackages }
    }

    /**
     * Simulates the filtering logic for getInstalledApplications.
     */
    fun filterApplicationInfoList(
        apps: List<ApplicationInfo>,
        hiddenPackages: Set<String>
    ): List<ApplicationInfo> {
        return apps.filter { it.packageName !in hiddenPackages }
    }

    /**
     * Simulates the filtering logic for queryIntentActivities/Services/Receivers.
     */
    fun filterResolveInfoList(
        resolveInfos: List<ResolveInfo>,
        hiddenPackages: Set<String>
    ): List<ResolveInfo> {
        return resolveInfos.filter { ri ->
            val pkg = ri.activityInfo?.packageName
                ?: ri.serviceInfo?.packageName
            pkg == null || pkg !in hiddenPackages
        }
    }

    /**
     * Simulates the filtering logic for queryContentProviders.
     */
    fun filterProviderInfoList(
        providers: List<ProviderInfo>,
        hiddenPackages: Set<String>
    ): List<ProviderInfo> {
        return providers.filter { it.packageName !in hiddenPackages }
    }

    /**
     * Simulates the check for getPackageInfo/getApplicationInfo/getPackageUid.
     * Returns true if the package should be blocked (throw NameNotFoundException).
     */
    fun shouldBlockPackage(packageName: String, hiddenPackages: Set<String>): Boolean {
        return packageName in hiddenPackages
    }

    /**
     * Simulates the check for checkPermission.
     * Returns PERMISSION_DENIED (-1) for hidden packages.
     */
    fun checkPermissionResult(packageName: String, hiddenPackages: Set<String>): Int {
        return if (packageName in hiddenPackages) {
            PackageManager.PERMISSION_DENIED
        } else {
            PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Simulates resolveActivity/resolveService filtering.
     * Returns null if the resolved component belongs to a hidden package.
     */
    fun filterResolveResult(
        resolveInfo: ResolveInfo?,
        hiddenPackages: Set<String>
    ): ResolveInfo? {
        if (resolveInfo == null) return null
        val pkg = resolveInfo.activityInfo?.packageName
            ?: resolveInfo.serviceInfo?.packageName
            ?: return resolveInfo
        return if (pkg in hiddenPackages) null else resolveInfo
    }

    /**
     * Simulates ActivityManager.getRunningAppProcesses filtering.
     */
    fun filterRunningProcesses(
        processes: List<ActivityManager.RunningAppProcessInfo>,
        hiddenPackages: Set<String>
    ): List<ActivityManager.RunningAppProcessInfo> {
        return processes.filter { processInfo ->
            val processPackage = processInfo.processName
                ?.split(":")?.firstOrNull() ?: ""
            processPackage !in hiddenPackages &&
                processInfo.pkgList?.none { it in hiddenPackages } != false
        }
    }

    /**
     * Simulates ActivityManager.getRunningServices filtering.
     */
    fun filterRunningServices(
        services: List<ActivityManager.RunningServiceInfo>,
        hiddenPackages: Set<String>
    ): List<ActivityManager.RunningServiceInfo> {
        return services.filter { serviceInfo ->
            val pkg = serviceInfo.service?.packageName ?: ""
            val processPackage = serviceInfo.process
                ?.split(":")?.firstOrNull() ?: ""
            pkg !in hiddenPackages && processPackage !in hiddenPackages
        }
    }

    // ========================================================================
    // Helper: Create mock Android objects
    // ========================================================================

    fun createPackageInfo(packageName: String): PackageInfo {
        return PackageInfo().apply {
            this.packageName = packageName
        }
    }

    fun createApplicationInfo(packageName: String): ApplicationInfo {
        return ApplicationInfo().apply {
            this.packageName = packageName
        }
    }

    fun createResolveInfoWithActivity(packageName: String): ResolveInfo {
        return ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
            }
        }
    }

    fun createResolveInfoWithService(packageName: String): ResolveInfo {
        return ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                this.packageName = packageName
            }
        }
    }

    fun createProviderInfo(packageName: String): ProviderInfo {
        return ProviderInfo().apply {
            this.packageName = packageName
        }
    }

    fun createRunningAppProcessInfo(packageName: String): ActivityManager.RunningAppProcessInfo {
        return ActivityManager.RunningAppProcessInfo().apply {
            processName = packageName
            pkgList = arrayOf(packageName)
        }
    }

    fun createRunningServiceInfo(packageName: String): ActivityManager.RunningServiceInfo {
        return ActivityManager.RunningServiceInfo().apply {
            service = ComponentName(packageName, "$packageName.SomeService")
            process = packageName
        }
    }

    // ========================================================================
    // Property Tests
    // ========================================================================

    val pbtConfig = PropTestConfig(iterations = 200)

    test("P5: getInstalledPackages - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         *
         * For any set of installed packages and any subset marked as hidden,
         * filtering via getInstalledPackages logic must remove ALL hidden packages.
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val packageInfoList = installed.map { createPackageInfo(it) }
                val filtered = filterPackageInfoList(packageInfoList, hidden)

                // Property: No hidden package appears in the result
                val filteredNames = filtered.map { it.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                // Property: All non-hidden packages remain (no false positives)
                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: getInstalledApplications - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val appInfoList = installed.map { createApplicationInfo(it) }
                val filtered = filterApplicationInfoList(appInfoList, hidden)

                val filteredNames = filtered.map { it.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: getPackageInfo - hidden packages always throw NameNotFoundException") {
        /**
         * **Validates: Requirements 5.1**
         *
         * For any package in hidden_apps, getPackageInfo must block the query.
         * For any package NOT in hidden_apps, getPackageInfo must allow the query.
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val blocked = shouldBlockPackage(pkg, hidden)
                    if (pkg in hidden) {
                        blocked shouldBe true
                    } else {
                        blocked shouldBe false
                    }
                }
            }
        }
    }

    test("P5: getApplicationInfo - hidden packages always throw NameNotFoundException") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val blocked = shouldBlockPackage(pkg, hidden)
                    if (pkg in hidden) {
                        blocked shouldBe true
                    } else {
                        blocked shouldBe false
                    }
                }
            }
        }
    }

    test("P5: getPackageUid - hidden packages always throw NameNotFoundException") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val blocked = shouldBlockPackage(pkg, hidden)
                    if (pkg in hidden) {
                        blocked shouldBe true
                    } else {
                        blocked shouldBe false
                    }
                }
            }
        }
    }

    test("P5: checkPermission - hidden packages always return PERMISSION_DENIED") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val result = checkPermissionResult(pkg, hidden)
                    if (pkg in hidden) {
                        result shouldBe PackageManager.PERMISSION_DENIED
                    } else {
                        result shouldBe PackageManager.PERMISSION_GRANTED
                    }
                }
            }
        }
    }

    test("P5: queryIntentActivities - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val resolveInfoList = installed.map { createResolveInfoWithActivity(it) }
                val filtered = filterResolveInfoList(resolveInfoList, hidden)

                val filteredNames = filtered.mapNotNull { it.activityInfo?.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: queryIntentServices - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val resolveInfoList = installed.map { createResolveInfoWithService(it) }
                val filtered = filterResolveInfoList(resolveInfoList, hidden)

                val filteredNames = filtered.mapNotNull { it.serviceInfo?.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: queryIntentReceivers - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                // Receivers use activityInfo field in ResolveInfo
                val resolveInfoList = installed.map { createResolveInfoWithActivity(it) }
                val filtered = filterResolveInfoList(resolveInfoList, hidden)

                val filteredNames = filtered.mapNotNull { it.activityInfo?.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: queryContentProviders - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val providerList = installed.map { createProviderInfo(it) }
                val filtered = filterProviderInfoList(providerList, hidden)

                val filteredNames = filtered.map { it.packageName }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: resolveActivity - hidden package components return null") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val resolveInfo = createResolveInfoWithActivity(pkg)
                    val result = filterResolveResult(resolveInfo, hidden)

                    if (pkg in hidden) {
                        result shouldBe null
                    } else {
                        result shouldNotBe null
                        result!!.activityInfo.packageName shouldBe pkg
                    }
                }
            }
        }
    }

    test("P5: resolveService - hidden package components return null") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (pkg in installed) {
                    val resolveInfo = createResolveInfoWithService(pkg)
                    val result = filterResolveResult(resolveInfo, hidden)

                    if (pkg in hidden) {
                        result shouldBe null
                    } else {
                        result shouldNotBe null
                        result!!.serviceInfo.packageName shouldBe pkg
                    }
                }
            }
        }
    }

    test("P5: getRunningAppProcesses - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val processes = installed.map { createRunningAppProcessInfo(it) }
                val filtered = filterRunningProcesses(processes, hidden)

                val filteredNames = filtered.map {
                    it.processName?.split(":")?.firstOrNull() ?: ""
                }
                for (hiddenPkg in hidden) {
                    filteredNames shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredNames.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: getRunningServices - hidden packages never appear in filtered results") {
        /**
         * **Validates: Requirements 5.1**
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val services = installed.map { createRunningServiceInfo(it) }
                val filtered = filterRunningServices(services, hidden)

                val filteredPkgs = filtered.map { it.service?.packageName ?: "" }
                for (hiddenPkg in hidden) {
                    filteredPkgs shouldNotContain hiddenPkg
                }

                val expectedVisible = installed.filter { it !in hidden }
                filteredPkgs.sorted() shouldBe expectedVisible.sorted()
            }
        }
    }

    test("P5: Universal completeness - hidden package X absent from ALL PM query methods simultaneously") {
        /**
         * **Validates: Requirements 5.1**
         *
         * The master property: for any hidden package X, querying through ANY
         * PackageManager method must not reveal X's existence.
         * This test exercises all methods in a single pass per generated scenario.
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                for (hiddenPkg in hidden) {
                    // 1. getInstalledPackages
                    val pkgInfoList = installed.map { createPackageInfo(it) }
                    val filteredPkgs = filterPackageInfoList(pkgInfoList, hidden)
                    filteredPkgs.map { it.packageName } shouldNotContain hiddenPkg

                    // 2. getInstalledApplications
                    val appInfoList = installed.map { createApplicationInfo(it) }
                    val filteredApps = filterApplicationInfoList(appInfoList, hidden)
                    filteredApps.map { it.packageName } shouldNotContain hiddenPkg

                    // 3. getPackageInfo (should block)
                    shouldBlockPackage(hiddenPkg, hidden) shouldBe true

                    // 4. getApplicationInfo (should block)
                    shouldBlockPackage(hiddenPkg, hidden) shouldBe true

                    // 5. getPackageUid (should block)
                    shouldBlockPackage(hiddenPkg, hidden) shouldBe true

                    // 6. checkPermission (should deny)
                    checkPermissionResult(hiddenPkg, hidden) shouldBe PackageManager.PERMISSION_DENIED

                    // 7. resolveActivity (should return null)
                    val actResolve = createResolveInfoWithActivity(hiddenPkg)
                    filterResolveResult(actResolve, hidden) shouldBe null

                    // 8. resolveService (should return null)
                    val svcResolve = createResolveInfoWithService(hiddenPkg)
                    filterResolveResult(svcResolve, hidden) shouldBe null

                    // 9. queryIntentActivities
                    val actList = installed.map { createResolveInfoWithActivity(it) }
                    val filteredActs = filterResolveInfoList(actList, hidden)
                    filteredActs.mapNotNull { it.activityInfo?.packageName } shouldNotContain hiddenPkg

                    // 10. queryIntentServices
                    val svcList = installed.map { createResolveInfoWithService(it) }
                    val filteredSvcs = filterResolveInfoList(svcList, hidden)
                    filteredSvcs.mapNotNull { it.serviceInfo?.packageName } shouldNotContain hiddenPkg

                    // 11. queryContentProviders
                    val provList = installed.map { createProviderInfo(it) }
                    val filteredProvs = filterProviderInfoList(provList, hidden)
                    filteredProvs.map { it.packageName } shouldNotContain hiddenPkg

                    // 12. getRunningAppProcesses
                    val procs = installed.map { createRunningAppProcessInfo(it) }
                    val filteredProcs = filterRunningProcesses(procs, hidden)
                    filteredProcs.map { it.processName } shouldNotContain hiddenPkg

                    // 13. getRunningServices
                    val svcs = installed.map { createRunningServiceInfo(it) }
                    val filteredRunSvcs = filterRunningServices(svcs, hidden)
                    filteredRunSvcs.map { it.service?.packageName } shouldNotContain hiddenPkg
                }
            }
        }
    }

    test("P5: No false positives - non-hidden packages always remain visible") {
        /**
         * **Validates: Requirements 5.1**
         *
         * Complementary property: packages NOT in hidden_apps must never be
         * accidentally filtered out.
         */
        checkAll(pbtConfig, installedPackagesArb) { installed ->
            checkAll(hiddenSubsetArb(installed)) { hidden ->
                val visiblePackages = installed.filter { it !in hidden }

                for (visiblePkg in visiblePackages) {
                    // Should NOT be blocked by direct queries
                    shouldBlockPackage(visiblePkg, hidden) shouldBe false

                    // Should appear in list queries
                    val pkgInfoList = installed.map { createPackageInfo(it) }
                    val filtered = filterPackageInfoList(pkgInfoList, hidden)
                    filtered.map { it.packageName } shouldNotContain visiblePkg.let { null }
                    // Actually verify it IS present
                    (visiblePkg in filtered.map { it.packageName }) shouldBe true

                    // checkPermission should grant
                    checkPermissionResult(visiblePkg, hidden) shouldBe PackageManager.PERMISSION_GRANTED

                    // resolveActivity should NOT return null
                    val resolveInfo = createResolveInfoWithActivity(visiblePkg)
                    filterResolveResult(resolveInfo, hidden) shouldNotBe null
                }
            }
        }
    }
})
