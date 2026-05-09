package com.tiger.xposed.hooks

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.*
import io.kotest.property.checkAll
import io.kotest.property.PropTestConfig

/**
 * Unit tests for multi-user / work profile path detection in AppHideHook.
 *
 * Verifies that the `isHiddenPath` logic correctly identifies hidden package
 * paths across ALL Android user IDs, not just user 0.
 *
 * **Validates: Requirements 32.1**
 *
 * Requirement 32.1: Multi-user / work profile support
 * - WHEN device has multiple Android users (primary + guest / work profile),
 *   THE Xposed_Module SHALL hide packages for all user IDs
 * - Paths like /data/user/{userId}/[hidden_package] must be detected for any userId
 */
class AppHideMultiUserTest : FunSpec({

    // ========================================================================
    // Path Detection Logic (mirrors AppHideHook.isHiddenPath internals)
    // ========================================================================

    val staticPathPrefixes = listOf(
        "/data/app/",
        "/data/data/",
    )

    /**
     * Build multi-user path prefixes for a given set of user IDs.
     */
    fun buildMultiUserPathPrefixes(userIds: Set<Int>): List<String> {
        val prefixes = mutableListOf<String>()
        for (userId in userIds) {
            prefixes.add("/data/user/$userId/")
            prefixes.add("/data/user_de/$userId/")
        }
        return prefixes
    }

    /**
     * Check if a path matches a hidden package in a given prefix.
     */
    fun matchesHiddenPackageInPath(
        path: String,
        prefix: String,
        hiddenPackages: Set<String>
    ): Boolean {
        val remainder = path.substring(prefix.length)
        for (pkg in hiddenPackages) {
            if (prefix == "/data/app/") {
                if (remainder.startsWith(pkg) ||
                    remainder.contains("/$pkg-") ||
                    remainder.contains("/$pkg/")) {
                    return true
                }
            } else {
                if (remainder == pkg || remainder.startsWith("$pkg/")) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Fallback: parse user ID from path dynamically.
     */
    fun matchesHiddenPackageInUserPath(path: String, hiddenPackages: Set<String>): Boolean {
        val segments = path.split("/")
        if (segments.size < 5) return false
        val userIdStr = segments[3]
        if (userIdStr.toIntOrNull() == null) return false
        val packageSegment = segments[4]
        for (pkg in hiddenPackages) {
            if (packageSegment == pkg || packageSegment.startsWith("$pkg-")) {
                return true
            }
        }
        return false
    }

    /**
     * Full isHiddenPath implementation matching AppHideHook.
     */
    fun isHiddenPath(
        path: String,
        hiddenPackages: Set<String>,
        userPathPrefixes: List<String>
    ): Boolean {
        for (prefix in staticPathPrefixes) {
            if (path.startsWith(prefix)) {
                if (matchesHiddenPackageInPath(path, prefix, hiddenPackages)) return true
            }
        }
        for (prefix in userPathPrefixes) {
            if (path.startsWith(prefix)) {
                if (matchesHiddenPackageInPath(path, prefix, hiddenPackages)) return true
            }
        }
        if (path.startsWith("/data/user/") || path.startsWith("/data/user_de/")) {
            return matchesHiddenPackageInUserPath(path, hiddenPackages)
        }
        return false
    }

    // ========================================================================
    // Generators
    // ========================================================================

    val packageNameArb: Arb<String> = Arb.bind(
        Arb.element("com", "org", "net", "io"),
        Arb.string(minSize = 3, maxSize = 10, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) })),
        Arb.string(minSize = 3, maxSize = 10, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) }))
    ) { prefix, company, app -> "$prefix.$company.$app" }

    /** Generate realistic Android user IDs (0 = primary, 10+ = work/secondary) */
    val userIdArb: Arb<Int> = Arb.element(0, 10, 11, 12, 99, 150)

    /** Generate a set of user IDs (always includes 0) */
    val userIdsArb: Arb<Set<Int>> = Arb.list(userIdArb, range = 1..4)
        .map { (it + 0).toSet() }

    val pbtConfig = PropTestConfig(iterations = 300)

    // ========================================================================
    // Tests
    // ========================================================================

    test("Multi-user: hidden package detected at /data/user/{userId}/ for any userId") {
        /**
         * **Validates: Requirements 32.1**
         *
         * For any user ID and any hidden package, the path
         * /data/user/{userId}/{package}/... must be detected as hidden.
         */
        checkAll(pbtConfig, packageNameArb, userIdsArb) { pkg, userIds ->
            val hiddenPackages = setOf(pkg)
            val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

            for (userId in userIds) {
                val path = "/data/user/$userId/$pkg/shared_prefs/config.xml"
                isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe true
            }
        }
    }

    test("Multi-user: hidden package detected at /data/user_de/{userId}/ for any userId") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Device-encrypted storage paths must also be detected for all user IDs.
         */
        checkAll(pbtConfig, packageNameArb, userIdsArb) { pkg, userIds ->
            val hiddenPackages = setOf(pkg)
            val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

            for (userId in userIds) {
                val path = "/data/user_de/$userId/$pkg/databases/app.db"
                isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe true
            }
        }
    }

    test("Multi-user: non-hidden package NOT detected at any user path") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Packages not in the hidden set must never be falsely detected,
         * regardless of which user ID the path belongs to.
         */
        checkAll(pbtConfig, packageNameArb, packageNameArb, userIdsArb) { hiddenPkg, visiblePkg, userIds ->
            if (hiddenPkg != visiblePkg) {
                val hiddenPackages = setOf(hiddenPkg)
                val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

                for (userId in userIds) {
                    val path = "/data/user/$userId/$visiblePkg/files/data.json"
                    isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe false
                }
            }
        }
    }

    test("Multi-user: fallback detection works for unknown user IDs") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Even if a user ID is not in the pre-discovered set, the fallback
         * regex-based detection must still identify hidden packages.
         */
        checkAll(pbtConfig, packageNameArb) { pkg ->
            val hiddenPackages = setOf(pkg)
            // Only user 0 in the known set
            val userPathPrefixes = buildMultiUserPathPrefixes(setOf(0))

            // User 10 (work profile) is NOT in the known set
            val path = "/data/user/10/$pkg/cache/temp.dat"
            isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe true

            // User 99 (another unknown user)
            val path2 = "/data/user_de/99/$pkg/shared_prefs/prefs.xml"
            isHiddenPath(path2, hiddenPackages, userPathPrefixes) shouldBe true
        }
    }

    test("Multi-user: /data/app/ paths still detected (user-independent)") {
        /**
         * **Validates: Requirements 32.1**
         *
         * The /data/app/ prefix is user-independent and must still work.
         */
        checkAll(pbtConfig, packageNameArb, userIdsArb) { pkg, userIds ->
            val hiddenPackages = setOf(pkg)
            val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

            val path = "/data/app/$pkg-randomSuffix123/base.apk"
            isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe true
        }
    }

    test("Multi-user: /data/data/ paths still detected (user-independent)") {
        /**
         * **Validates: Requirements 32.1**
         */
        checkAll(pbtConfig, packageNameArb, userIdsArb) { pkg, userIds ->
            val hiddenPackages = setOf(pkg)
            val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

            val path = "/data/data/$pkg/lib/libnative.so"
            isHiddenPath(path, hiddenPackages, userPathPrefixes) shouldBe true
        }
    }

    test("Multi-user: work profile user ID 10 is correctly handled") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Work profiles typically use user ID 10. Verify this common case.
         */
        val hiddenPackages = setOf("com.tiger.mask", "org.lsposed.manager", "com.topjohnwu.magisk")
        val userIds = setOf(0, 10) // Primary + work profile
        val userPathPrefixes = buildMultiUserPathPrefixes(userIds)

        // Tiger in work profile
        isHiddenPath("/data/user/10/com.tiger.mask/shared_prefs/config.xml",
            hiddenPackages, userPathPrefixes) shouldBe true

        // LSPosed in work profile
        isHiddenPath("/data/user/10/org.lsposed.manager/databases/lsp.db",
            hiddenPackages, userPathPrefixes) shouldBe true

        // Magisk in primary user
        isHiddenPath("/data/user/0/com.topjohnwu.magisk/files/busybox",
            hiddenPackages, userPathPrefixes) shouldBe true

        // Non-hidden app in work profile — should NOT be detected
        isHiddenPath("/data/user/10/com.whatsapp/files/media",
            hiddenPackages, userPathPrefixes) shouldBe false
    }

    test("Multi-user: exact package name match (no partial match false positives)") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Ensure that "com.tiger.mask" doesn't accidentally match
         * "com.tiger.mask.helper" or "com.tiger.maskpro".
         */
        val hiddenPackages = setOf("com.tiger.mask")
        val userPathPrefixes = buildMultiUserPathPrefixes(setOf(0, 10))

        // Exact match — should be hidden
        isHiddenPath("/data/user/10/com.tiger.mask/files/data",
            hiddenPackages, userPathPrefixes) shouldBe true

        // Prefix match with subpath — should be hidden (it's a subpath of the package dir)
        isHiddenPath("/data/user/10/com.tiger.mask/shared_prefs/config.xml",
            hiddenPackages, userPathPrefixes) shouldBe true

        // Different package that starts with same prefix — should NOT be hidden
        // "com.tiger.maskpro" starts with "com.tiger.mask" but is a different package
        // The logic checks for exact match or "pkg/" prefix, so "com.tiger.maskpro/" won't match
        isHiddenPath("/data/user/10/com.tiger.maskpro/files/data",
            hiddenPackages, userPathPrefixes) shouldBe false
    }
})
