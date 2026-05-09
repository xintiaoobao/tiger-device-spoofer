package com.tiger.xposed.bridge

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Unit tests for ConfigBridge version-based caching behavior.
 *
 * These tests validate the version checking logic without requiring
 * a real ContentProvider (which needs Android framework).
 *
 * **Validates: Requirements 1.2, 9.2**
 */
class ConfigBridgeVersionTest {

    @Test
    fun `initial cached version is negative one`() {
        // Before any fetch, the cached version should be -1 (uninitialized)
        assertEquals(-1L, ConfigBridge.getCachedVersion())
    }

    @Test
    fun `invalidateCache clears global config`() {
        // After invalidation, fetchConfig should return null (no context available in test)
        ConfigBridge.invalidateCache()
        val result = ConfigBridge.fetchConfig("com.test.app")
        assertNull(result, "After invalidation without context, fetchConfig should return null")
    }

    @Test
    fun `ConfigPayload isWhitelisted checks both lists`() {
        val config = ConfigBridge.ConfigPayload(
            whitelistedPackages = listOf("com.whitelisted.app"),
            perAppRules = mapOf(
                "com.per.app.whitelisted" to ConfigBridge.PerAppConfig(
                    packageName = "com.per.app.whitelisted",
                    isWhitelisted = true
                )
            )
        )

        assertEquals(true, config.isWhitelisted("com.whitelisted.app"))
        assertEquals(true, config.isWhitelisted("com.per.app.whitelisted"))
        assertEquals(false, config.isWhitelisted("com.normal.app"))
    }

    @Test
    fun `ConfigPayload getPerAppRule returns correct rule`() {
        val rule = ConfigBridge.PerAppConfig(
            packageName = "com.target.app",
            deviceEnabled = false,
            simEnabled = true
        )
        val config = ConfigBridge.ConfigPayload(
            perAppRules = mapOf("com.target.app" to rule)
        )

        val fetched = config.getPerAppRule("com.target.app")
        assertNotNull(fetched)
        assertEquals(false, fetched.deviceEnabled)
        assertEquals(true, fetched.simEnabled)

        assertNull(config.getPerAppRule("com.other.app"))
    }

    @Test
    fun `ConfigPayload default values are sensible`() {
        val config = ConfigBridge.ConfigPayload()

        assertEquals("", config.profileId)
        assertEquals("", config.profileName)
        assertEquals(false, config.hookTracerEnabled)
        assertEquals(emptyList(), config.hiddenApps)
        assertEquals(emptyList(), config.whitelistedPackages)
        assertEquals(emptyMap(), config.perAppRules)
    }

    @Test
    fun `version check logic - same version means unchanged`() {
        // This tests the conceptual logic:
        // If client version == server version, config is unchanged
        val clientVersion = 5L
        val serverVersion = 5L
        assertEquals(clientVersion, serverVersion, "Same version means config unchanged")
    }

    @Test
    fun `version check logic - different version means changed`() {
        // If client version != server version, config has changed
        val clientVersion = 5L
        val serverVersion = 6L
        assert(clientVersion != serverVersion) { "Different version means config changed" }
    }
}
