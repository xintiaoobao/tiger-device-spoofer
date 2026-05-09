package com.tiger.xposed.util

import com.tiger.xposed.bridge.ConfigBridge
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldHaveSize

/**
 * Unit tests for [PerAppRuleResolver].
 *
 * Tests the per-app rule resolution logic including:
 * - Whitelist checking
 * - Category toggle resolution
 * - Device field-level override resolution
 * - Locale field-level override resolution
 * - Bulk override retrieval
 * - Full config resolution with overrides applied
 *
 * **Validates: Requirements 11.1, 11.2, 11.3, 11.4**
 */
class PerAppRuleResolverTest : FunSpec({

    // ========================================================================
    // Test Fixtures
    // ========================================================================

    val globalDeviceConfig = ConfigBridge.DeviceMaskConfig(
        brand = "Samsung",
        model = "SM-S918B",
        manufacturer = "Samsung",
        product = "dm3q",
        device = "dm3q",
        hardware = "qcom",
        fingerprint = "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys",
        serial = "R5CT12345",
        imei = "353970120000015",
        androidId = "abcdef1234567890",
        macWifi = "9C:FC:01:AA:BB:CC",
    )

    val globalLocaleConfig = ConfigBridge.LocaleMaskConfig(
        timezoneId = "Asia/Shanghai",
        language = "zh",
        country = "CN",
        timeFormat = "24",
    )

    /** Config with no per-app rules (all global defaults) */
    val configNoRules = ConfigBridge.ConfigPayload(
        profileId = "test-profile-1",
        profileName = "Test Profile",
        device = globalDeviceConfig,
        locale = globalLocaleConfig,
        perAppRules = emptyMap(),
        whitelistedPackages = listOf("com.whitelisted.app"),
    )

    /** Per-app rule with device overrides */
    val perAppWithOverrides = ConfigBridge.PerAppConfig(
        packageName = "com.target.app",
        deviceEnabled = true,
        simEnabled = false,
        locationEnabled = true,
        appHideEnabled = true,
        webviewEnabled = false,
        batteryEnabled = true,
        cpuEnabled = true,
        memoryEnabled = true,
        storageEnabled = true,
        cameraEnabled = false,
        bluetoothEnabled = true,
        sensorEnabled = true,
        biometricBypass = "pass",
        deviceOverrideJson = """{"brand":"Xiaomi","model":"Redmi Note 12","imei":"861234567890123"}""",
        localeOverrideJson = """{"timezoneId":"America/New_York","language":"en","country":"US"}""",
    )

    /** Per-app rule that is whitelisted */
    val perAppWhitelisted = ConfigBridge.PerAppConfig(
        packageName = "com.excluded.app",
        isWhitelisted = true,
    )

    /** Per-app rule with device disabled */
    val perAppDeviceDisabled = ConfigBridge.PerAppConfig(
        packageName = "com.nodevice.app",
        deviceEnabled = false,
        simEnabled = true,
    )

    /** Per-app rule with empty overrides (use global) */
    val perAppNoOverrides = ConfigBridge.PerAppConfig(
        packageName = "com.default.app",
        deviceEnabled = true,
        simEnabled = true,
        locationEnabled = true,
        deviceOverrideJson = "",
        localeOverrideJson = "",
    )

    /** Config with per-app rules */
    val configWithRules = ConfigBridge.ConfigPayload(
        profileId = "test-profile-2",
        profileName = "Test Profile With Rules",
        device = globalDeviceConfig,
        locale = globalLocaleConfig,
        perAppRules = mapOf(
            "com.target.app" to perAppWithOverrides,
            "com.excluded.app" to perAppWhitelisted,
            "com.nodevice.app" to perAppDeviceDisabled,
            "com.default.app" to perAppNoOverrides,
        ),
        whitelistedPackages = listOf("com.whitelisted.app"),
    )

    // ========================================================================
    // Whitelist Tests
    // ========================================================================

    test("isWhitelisted returns true for packages in whitelistedPackages list") {
        PerAppRuleResolver.isWhitelisted("com.whitelisted.app", configWithRules) shouldBe true
    }

    test("isWhitelisted returns true for packages with isWhitelisted=true in per-app rule") {
        PerAppRuleResolver.isWhitelisted("com.excluded.app", configWithRules) shouldBe true
    }

    test("isWhitelisted returns false for packages not in whitelist") {
        PerAppRuleResolver.isWhitelisted("com.target.app", configWithRules) shouldBe false
    }

    test("isWhitelisted returns false for unknown packages") {
        PerAppRuleResolver.isWhitelisted("com.unknown.app", configWithRules) shouldBe false
    }

    // ========================================================================
    // Category Toggle Tests
    // ========================================================================

    test("isCategoryEnabled returns true for all categories when no per-app rule exists") {
        for (category in PerAppRuleResolver.HookCategory.entries) {
            PerAppRuleResolver.isCategoryEnabled(
                "com.unknown.app", category, configWithRules
            ) shouldBe true
        }
    }

    test("isCategoryEnabled respects per-app toggle for DEVICE") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", PerAppRuleResolver.HookCategory.DEVICE, configWithRules
        ) shouldBe true

        PerAppRuleResolver.isCategoryEnabled(
            "com.nodevice.app", PerAppRuleResolver.HookCategory.DEVICE, configWithRules
        ) shouldBe false
    }

    test("isCategoryEnabled respects per-app toggle for SIM") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", PerAppRuleResolver.HookCategory.SIM, configWithRules
        ) shouldBe false

        PerAppRuleResolver.isCategoryEnabled(
            "com.nodevice.app", PerAppRuleResolver.HookCategory.SIM, configWithRules
        ) shouldBe true
    }

    test("isCategoryEnabled respects per-app toggle for WEBVIEW") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", PerAppRuleResolver.HookCategory.WEBVIEW, configWithRules
        ) shouldBe false
    }

    test("isCategoryEnabled respects per-app toggle for CAMERA") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", PerAppRuleResolver.HookCategory.CAMERA, configWithRules
        ) shouldBe false
    }

    test("isCategoryEnabled with string name works correctly") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", "device", configWithRules
        ) shouldBe true

        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", "sim", configWithRules
        ) shouldBe false

        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", "app_hide", configWithRules
        ) shouldBe true
    }

    test("isCategoryEnabled with unknown category name returns true (safe fallback)") {
        PerAppRuleResolver.isCategoryEnabled(
            "com.target.app", "unknown_category", configWithRules
        ) shouldBe true
    }

    // ========================================================================
    // Device Field Override Tests
    // ========================================================================

    test("resolveDeviceField returns override value when per-app override exists") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.target.app", "brand", "Samsung", configWithRules
        )
        result shouldBe "Xiaomi"
    }

    test("resolveDeviceField returns override for model field") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.target.app", "model", "SM-S918B", configWithRules
        )
        result shouldBe "Redmi Note 12"
    }

    test("resolveDeviceField returns override for imei field") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.target.app", "imei", "353970120000015", configWithRules
        )
        result shouldBe "861234567890123"
    }

    test("resolveDeviceField returns global value when field not in override JSON") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.target.app", "serial", "R5CT12345", configWithRules
        )
        result shouldBe "R5CT12345"
    }

    test("resolveDeviceField returns global value when no per-app rule exists") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.unknown.app", "brand", "Samsung", configWithRules
        )
        result shouldBe "Samsung"
    }

    test("resolveDeviceField returns empty when device category is disabled") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.nodevice.app", "brand", "Samsung", configWithRules
        )
        result shouldBe ""
    }

    test("resolveDeviceField returns global value when override JSON is empty") {
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.default.app", "brand", "Samsung", configWithRules
        )
        result shouldBe "Samsung"
    }

    // ========================================================================
    // Device Field Override (Int/Long) Tests
    // ========================================================================

    test("resolveDeviceFieldInt returns global value when no override exists") {
        val result = PerAppRuleResolver.resolveDeviceFieldInt(
            "com.unknown.app", "sdkInt", 34, configWithRules
        )
        result shouldBe 34
    }

    test("resolveDeviceFieldInt returns 0 when device category is disabled") {
        val result = PerAppRuleResolver.resolveDeviceFieldInt(
            "com.nodevice.app", "sdkInt", 34, configWithRules
        )
        result shouldBe 0
    }

    test("resolveDeviceFieldLong returns global value when no override exists") {
        val result = PerAppRuleResolver.resolveDeviceFieldLong(
            "com.unknown.app", "time", 1700000000L, configWithRules
        )
        result shouldBe 1700000000L
    }

    test("resolveDeviceFieldLong returns 0 when device category is disabled") {
        val result = PerAppRuleResolver.resolveDeviceFieldLong(
            "com.nodevice.app", "time", 1700000000L, configWithRules
        )
        result shouldBe 0L
    }

    // ========================================================================
    // Locale Field Override Tests
    // ========================================================================

    test("resolveLocaleField returns override value when per-app override exists") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.target.app", "timezoneId", "Asia/Shanghai", configWithRules
        )
        result shouldBe "America/New_York"
    }

    test("resolveLocaleField returns override for language field") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.target.app", "language", "zh", configWithRules
        )
        result shouldBe "en"
    }

    test("resolveLocaleField returns override for country field") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.target.app", "country", "CN", configWithRules
        )
        result shouldBe "US"
    }

    test("resolveLocaleField returns global value when field not in override JSON") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.target.app", "timeFormat", "24", configWithRules
        )
        // timeFormat is not in the override JSON, so global value is returned
        result shouldBe "24"
    }

    test("resolveLocaleField returns global value when no per-app rule exists") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.unknown.app", "timezoneId", "Asia/Shanghai", configWithRules
        )
        result shouldBe "Asia/Shanghai"
    }

    test("resolveLocaleField returns global value when locale override JSON is empty") {
        val result = PerAppRuleResolver.resolveLocaleField(
            "com.default.app", "timezoneId", "Asia/Shanghai", configWithRules
        )
        result shouldBe "Asia/Shanghai"
    }

    // ========================================================================
    // Bulk Override Retrieval Tests
    // ========================================================================

    test("getAllDeviceOverrides returns all overrides from deviceOverrideJson") {
        val overrides = PerAppRuleResolver.getAllDeviceOverrides("com.target.app", configWithRules)
        overrides shouldHaveSize 3
        overrides shouldContainKey "brand"
        overrides shouldContainKey "model"
        overrides shouldContainKey "imei"
        overrides["brand"] shouldBe "Xiaomi"
        overrides["model"] shouldBe "Redmi Note 12"
        overrides["imei"] shouldBe "861234567890123"
    }

    test("getAllDeviceOverrides returns empty map when no per-app rule exists") {
        val overrides = PerAppRuleResolver.getAllDeviceOverrides("com.unknown.app", configWithRules)
        overrides.shouldBeEmpty()
    }

    test("getAllDeviceOverrides returns empty map when device category is disabled") {
        val overrides = PerAppRuleResolver.getAllDeviceOverrides("com.nodevice.app", configWithRules)
        overrides.shouldBeEmpty()
    }

    test("getAllDeviceOverrides returns empty map when override JSON is empty") {
        val overrides = PerAppRuleResolver.getAllDeviceOverrides("com.default.app", configWithRules)
        overrides.shouldBeEmpty()
    }

    test("getAllLocaleOverrides returns all overrides from localeOverrideJson") {
        val overrides = PerAppRuleResolver.getAllLocaleOverrides("com.target.app", configWithRules)
        overrides shouldHaveSize 3
        overrides shouldContainKey "timezoneId"
        overrides shouldContainKey "language"
        overrides shouldContainKey "country"
        overrides["timezoneId"] shouldBe "America/New_York"
    }

    test("getAllLocaleOverrides returns empty map when no per-app rule exists") {
        val overrides = PerAppRuleResolver.getAllLocaleOverrides("com.unknown.app", configWithRules)
        overrides.shouldBeEmpty()
    }

    // ========================================================================
    // Biometric Bypass Tests
    // ========================================================================

    test("getBiometricBypassMode returns per-app mode when configured") {
        PerAppRuleResolver.getBiometricBypassMode("com.target.app", configWithRules) shouldBe "pass"
    }

    test("getBiometricBypassMode returns 'off' when no per-app rule exists") {
        PerAppRuleResolver.getBiometricBypassMode("com.unknown.app", configWithRules) shouldBe "off"
    }

    // ========================================================================
    // Full Config Resolution Tests
    // ========================================================================

    test("resolveDeviceConfig applies overrides on top of global config") {
        val resolved = PerAppRuleResolver.resolveDeviceConfig("com.target.app", configWithRules)

        // Overridden fields
        resolved.brand shouldBe "Xiaomi"
        resolved.model shouldBe "Redmi Note 12"
        resolved.imei shouldBe "861234567890123"

        // Non-overridden fields remain global
        resolved.manufacturer shouldBe "Samsung"
        resolved.serial shouldBe "R5CT12345"
        resolved.androidId shouldBe "abcdef1234567890"
        resolved.macWifi shouldBe "9C:FC:01:AA:BB:CC"
        resolved.fingerprint shouldBe "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys"
    }

    test("resolveDeviceConfig returns global config when no per-app rule exists") {
        val resolved = PerAppRuleResolver.resolveDeviceConfig("com.unknown.app", configWithRules)
        resolved shouldBe globalDeviceConfig
    }

    test("resolveDeviceConfig returns global config when override JSON is empty") {
        val resolved = PerAppRuleResolver.resolveDeviceConfig("com.default.app", configWithRules)
        resolved shouldBe globalDeviceConfig
    }

    test("resolveLocaleConfig applies overrides on top of global config") {
        val resolved = PerAppRuleResolver.resolveLocaleConfig("com.target.app", configWithRules)

        // Overridden fields
        resolved.timezoneId shouldBe "America/New_York"
        resolved.language shouldBe "en"
        resolved.country shouldBe "US"

        // Non-overridden fields remain global
        resolved.timeFormat shouldBe "24"
    }

    test("resolveLocaleConfig returns global config when no per-app rule exists") {
        val resolved = PerAppRuleResolver.resolveLocaleConfig("com.unknown.app", configWithRules)
        resolved shouldBe globalLocaleConfig
    }

    // ========================================================================
    // Edge Cases
    // ========================================================================

    test("resolveDeviceField handles malformed JSON gracefully") {
        val configWithBadJson = ConfigBridge.ConfigPayload(
            device = globalDeviceConfig,
            perAppRules = mapOf(
                "com.bad.app" to ConfigBridge.PerAppConfig(
                    packageName = "com.bad.app",
                    deviceEnabled = true,
                    deviceOverrideJson = "not valid json {{{",
                )
            ),
        )

        // Should fall back to global value on parse failure
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.bad.app", "brand", "Samsung", configWithBadJson
        )
        result shouldBe "Samsung"
    }

    test("resolveDeviceField handles JSON with nested objects gracefully") {
        val configWithNestedJson = ConfigBridge.ConfigPayload(
            device = globalDeviceConfig,
            perAppRules = mapOf(
                "com.nested.app" to ConfigBridge.PerAppConfig(
                    packageName = "com.nested.app",
                    deviceEnabled = true,
                    deviceOverrideJson = """{"brand":"Pixel","nested":{"key":"value"},"model":"Pixel 8"}""",
                )
            ),
        )

        // Should extract top-level string values, skip nested objects
        val result = PerAppRuleResolver.resolveDeviceField(
            "com.nested.app", "brand", "Samsung", configWithNestedJson
        )
        result shouldBe "Pixel"

        val modelResult = PerAppRuleResolver.resolveDeviceField(
            "com.nested.app", "model", "SM-S918B", configWithNestedJson
        )
        modelResult shouldBe "Pixel 8"
    }

    test("resolveDeviceField handles empty string override values by falling back to global") {
        val configWithEmptyOverride = ConfigBridge.ConfigPayload(
            device = globalDeviceConfig,
            perAppRules = mapOf(
                "com.empty.app" to ConfigBridge.PerAppConfig(
                    packageName = "com.empty.app",
                    deviceEnabled = true,
                    deviceOverrideJson = """{"brand":"","model":"Pixel 8"}""",
                )
            ),
        )

        // Empty override value → fall back to global
        val brandResult = PerAppRuleResolver.resolveDeviceField(
            "com.empty.app", "brand", "Samsung", configWithEmptyOverride
        )
        brandResult shouldBe "Samsung"

        // Non-empty override value → use override
        val modelResult = PerAppRuleResolver.resolveDeviceField(
            "com.empty.app", "model", "SM-S918B", configWithEmptyOverride
        )
        modelResult shouldBe "Pixel 8"
    }

    test("HookCategory.fromString handles various input formats") {
        PerAppRuleResolver.HookCategory.fromString("device") shouldBe PerAppRuleResolver.HookCategory.DEVICE
        PerAppRuleResolver.HookCategory.fromString("DEVICE") shouldBe PerAppRuleResolver.HookCategory.DEVICE
        PerAppRuleResolver.HookCategory.fromString("app_hide") shouldBe PerAppRuleResolver.HookCategory.APP_HIDE
        PerAppRuleResolver.HookCategory.fromString("apphide") shouldBe PerAppRuleResolver.HookCategory.APP_HIDE
        PerAppRuleResolver.HookCategory.fromString("app-hide") shouldBe PerAppRuleResolver.HookCategory.APP_HIDE
        PerAppRuleResolver.HookCategory.fromString("nonexistent") shouldBe null
    }
})
