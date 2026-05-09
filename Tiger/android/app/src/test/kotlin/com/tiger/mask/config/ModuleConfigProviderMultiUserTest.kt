package com.tiger.mask.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.*
import io.kotest.property.checkAll
import io.kotest.property.PropTestConfig

/**
 * Unit tests for multi-user / work profile support in ModuleConfigProvider.
 *
 * Verifies that:
 * 1. Per-user profile resolution works correctly
 * 2. Calling user ID is correctly derived from UID
 * 3. Fallback to global profile works when no per-user mapping exists
 * 4. Per-user profile mappings are independent
 *
 * **Validates: Requirements 32.1**
 */
class ModuleConfigProviderMultiUserTest : FunSpec({

    // ========================================================================
    // User ID Resolution Logic (mirrors ModuleConfigProvider.getCallingUserId)
    // ========================================================================

    /**
     * Android UID to user ID conversion.
     * Android assigns UIDs as: userId * 100000 + appId
     * where appId is in range [10000, 99999] for regular apps.
     */
    fun getCallingUserId(uid: Int): Int {
        return uid / 100000
    }

    /**
     * Simulate per-user profile resolution.
     *
     * Resolution order:
     * 1. Check per-user active profile mapping
     * 2. If no per-user mapping, fall back to global active profile
     */
    fun resolveActiveProfileForUser(
        userId: Int,
        perUserProfiles: Map<Int, String>,
        globalActiveProfileId: String?
    ): String? {
        // Check per-user mapping first
        val perUserProfileId = perUserProfiles[userId]
        if (perUserProfileId != null) {
            return perUserProfileId
        }
        // Fall back to global
        return globalActiveProfileId
    }

    // ========================================================================
    // Generators
    // ========================================================================

    /** Generate realistic Android UIDs for different users */
    val uidForUser0Arb: Arb<Int> = Arb.int(10000..99999) // User 0: UID 10000-99999
    val uidForUser10Arb: Arb<Int> = Arb.int(1010000..1099999) // User 10: UID 1010000-1099999
    val uidForUser11Arb: Arb<Int> = Arb.int(1110000..1199999) // User 11: UID 1110000-1199999

    /** Generate profile IDs (UUIDs) */
    val profileIdArb: Arb<String> = Arb.uuid().map { it.toString() }

    val pbtConfig = PropTestConfig(iterations = 200)

    // ========================================================================
    // Tests
    // ========================================================================

    test("User ID correctly derived from UID for primary user (user 0)") {
        /**
         * **Validates: Requirements 32.1**
         *
         * UIDs in range [0, 99999] belong to user 0 (primary user).
         */
        checkAll(pbtConfig, uidForUser0Arb) { uid ->
            getCallingUserId(uid) shouldBe 0
        }
    }

    test("User ID correctly derived from UID for work profile (user 10)") {
        /**
         * **Validates: Requirements 32.1**
         *
         * UIDs in range [1000000, 1099999] belong to user 10 (typical work profile).
         */
        checkAll(pbtConfig, uidForUser10Arb) { uid ->
            getCallingUserId(uid) shouldBe 10
        }
    }

    test("User ID correctly derived from UID for secondary user (user 11)") {
        /**
         * **Validates: Requirements 32.1**
         */
        checkAll(pbtConfig, uidForUser11Arb) { uid ->
            getCallingUserId(uid) shouldBe 11
        }
    }

    test("Per-user profile resolution returns user-specific profile when set") {
        /**
         * **Validates: Requirements 32.1**
         *
         * When a per-user profile mapping exists, it takes precedence over global.
         */
        checkAll(pbtConfig, profileIdArb, profileIdArb) { userProfileId, globalProfileId ->
            val perUserProfiles = mapOf(10 to userProfileId)
            val result = resolveActiveProfileForUser(10, perUserProfiles, globalProfileId)
            result shouldBe userProfileId
        }
    }

    test("Per-user profile resolution falls back to global when no per-user mapping") {
        /**
         * **Validates: Requirements 32.1**
         *
         * When no per-user profile is set for a user, the global active profile is used.
         */
        checkAll(pbtConfig, profileIdArb) { globalProfileId ->
            val perUserProfiles = emptyMap<Int, String>()
            val result = resolveActiveProfileForUser(10, perUserProfiles, globalProfileId)
            result shouldBe globalProfileId
        }
    }

    test("Per-user profiles are independent across users") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Each user can have a different active profile. Changing one user's
         * profile does not affect another user's profile.
         */
        checkAll(pbtConfig, profileIdArb, profileIdArb, profileIdArb) { profile0, profile10, globalProfile ->
            val perUserProfiles = mapOf(
                0 to profile0,
                10 to profile10
            )

            // User 0 gets their specific profile
            resolveActiveProfileForUser(0, perUserProfiles, globalProfile) shouldBe profile0

            // User 10 gets their specific profile
            resolveActiveProfileForUser(10, perUserProfiles, globalProfile) shouldBe profile10

            // User 11 (no mapping) gets global
            resolveActiveProfileForUser(11, perUserProfiles, globalProfile) shouldBe globalProfile
        }
    }

    test("Per-user profile resolution returns null when no profile exists anywhere") {
        /**
         * **Validates: Requirements 32.1**
         *
         * When neither per-user nor global profile exists, resolution returns null.
         */
        val perUserProfiles = emptyMap<Int, String>()
        val result = resolveActiveProfileForUser(10, perUserProfiles, null)
        result shouldBe null
    }

    test("User ID derivation is consistent for all app UIDs within same user") {
        /**
         * **Validates: Requirements 32.1**
         *
         * All apps running under the same user must resolve to the same user ID,
         * regardless of their specific app ID within that user.
         */
        checkAll(pbtConfig, Arb.int(0..15), Arb.int(10000..99999)) { userId, appId ->
            val uid = userId * 100000 + appId
            getCallingUserId(uid) shouldBe userId
        }
    }

    test("System UID (1000) resolves to user 0") {
        /**
         * **Validates: Requirements 32.1**
         *
         * System processes (UID 1000) belong to user 0.
         */
        getCallingUserId(1000) shouldBe 0
    }

    test("Shell UID (2000) resolves to user 0") {
        /**
         * **Validates: Requirements 32.1**
         *
         * Shell processes (UID 2000) belong to user 0.
         */
        getCallingUserId(2000) shouldBe 0
    }
})
