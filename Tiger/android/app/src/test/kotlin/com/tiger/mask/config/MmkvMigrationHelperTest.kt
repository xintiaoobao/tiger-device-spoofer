package com.tiger.mask.config

import android.content.Context
import android.content.SharedPreferences
import com.tencent.mmkv.MMKV
import io.mockk.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Unit tests for [MmkvMigrationHelper].
 *
 * Tests cover:
 * - Full migration of all SP value types (String, Int, Long, Float, Boolean, StringSet)
 * - Migration completeness verification (entry count comparison)
 * - Migration marked complete only after successful verification
 * - Partial migration handling (retry on next launch)
 * - Fallback to SharedPreferences if MMKV initialization fails
 * - Routing of SP files to correct MMKV stores
 *
 * **Validates: Requirements 6.2, 6.3, 6.6**
 */
class MmkvMigrationHelperTest {

    private lateinit var mockContext: Context
    private lateinit var mockMainStore: MMKV
    private lateinit var mockProfileStore: MMKV
    private lateinit var mockCacheStore: MMKV

    // SharedPreferences mocks for each SP file
    private lateinit var mockSpConfig: SharedPreferences
    private lateinit var mockSpProfiles: SharedPreferences
    private lateinit var mockSpPerApp: SharedPreferences

    @BeforeEach
    fun setup() {
        mockContext = mockk(relaxed = true)
        mockMainStore = mockk(relaxed = true)
        mockProfileStore = mockk(relaxed = true)
        mockCacheStore = mockk(relaxed = true)

        mockSpConfig = mockk(relaxed = true)
        mockSpProfiles = mockk(relaxed = true)
        mockSpPerApp = mockk(relaxed = true)

        // Wire context.getSharedPreferences to return appropriate mocks
        every { mockContext.getSharedPreferences("tiger_config", Context.MODE_PRIVATE) } returns mockSpConfig
        every { mockContext.getSharedPreferences("tiger_profiles", Context.MODE_PRIVATE) } returns mockSpProfiles
        every { mockContext.getSharedPreferences("tiger_per_app", Context.MODE_PRIVATE) } returns mockSpPerApp

        // Set MmkvConfigStore as initialized via reflection
        setMmkvConfigStoreInitialized(true)

        // Mock MMKV static for isMmkvAvailable
        mockkStatic(MMKV::class)
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(MMKV::class)
        setMmkvConfigStoreInitialized(false)
    }

    // ========================================================================
    // Migration Already Complete
    // ========================================================================

    @Test
    fun `returns AlreadyComplete when migration flag is set`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.AlreadyComplete>(result)
    }

    // ========================================================================
    // MMKV Unavailable — Fallback
    // ========================================================================

    @Test
    fun `returns MmkvUnavailable when MmkvConfigStore is not initialized`() {
        setMmkvConfigStoreInitialized(false)

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.MmkvUnavailable>(result)
    }

    // ========================================================================
    // Successful Migration — All Types
    // ========================================================================

    @Test
    fun `migrates String values from SP to MMKV`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_str" to "hello")
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_str")
        every { mockMainStore.encode("key_str", "hello") } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        assertEquals(1, result.totalEntries)
        verify { mockMainStore.encode("key_str", "hello") }
    }

    @Test
    fun `migrates Int values from SP to MMKV`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_int" to 42)
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_int")
        every { mockMainStore.encode("key_int", 42) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("key_int", 42) }
    }

    @Test
    fun `migrates Long values from SP to MMKV`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_long" to 123456789L)
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_long")
        every { mockMainStore.encode("key_long", 123456789L) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("key_long", 123456789L) }
    }

    @Test
    fun `migrates Float values from SP to MMKV`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_float" to 3.14f)
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_float")
        every { mockMainStore.encode("key_float", 3.14f) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("key_float", 3.14f) }
    }

    @Test
    fun `migrates Boolean values from SP to MMKV`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_bool" to true)
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_bool")
        every { mockMainStore.encode("key_bool", true) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("key_bool", true) }
    }

    @Test
    fun `migrates StringSet values from SP to MMKV`() {
        val stringSet: Set<String> = setOf("a", "b", "c")
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key_set" to stringSet)
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("key_set")
        every { mockMainStore.encode("key_set", stringSet) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("key_set", stringSet) }
    }

    @Test
    fun `migrates all types in a single SP file`() {
        val mixedEntries: Map<String, Any> = mapOf(
            "str" to "value",
            "num" to 99,
            "big" to 9999999999L,
            "dec" to 2.5f,
            "flag" to false,
            "tags" to setOf("x", "y")
        )
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mixedEntries
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.allKeys() } returns arrayOf("str", "num", "big", "dec", "flag", "tags")
        every { mockMainStore.encode(any<String>(), any<String>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Int>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Long>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Float>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Boolean>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Set<String>>()) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        assertEquals(6, result.totalEntries)
    }

    // ========================================================================
    // Store Routing
    // ========================================================================

    @Test
    fun `routes tiger_profiles entries to profileStore`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns emptyMap<String, Any>()
        every { mockSpProfiles.all } returns mapOf("profile_data" to "json_here")
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockProfileStore.allKeys() } returns arrayOf("profile_data")
        every { mockProfileStore.encode("profile_data", "json_here") } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockProfileStore.encode("profile_data", "json_here") }
        verify(exactly = 0) { mockMainStore.encode("profile_data", any<String>()) }
    }

    @Test
    fun `routes tiger_config and tiger_per_app entries to mainStore`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("config_key" to "config_val")
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns mapOf("per_app_key" to 1)
        every { mockMainStore.allKeys() } returns arrayOf("config_key", "per_app_key")
        every { mockMainStore.encode("config_key", "config_val") } returns true
        every { mockMainStore.encode("per_app_key", 1) } returns true
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("config_key", "config_val") }
        verify { mockMainStore.encode("per_app_key", 1) }
    }

    // ========================================================================
    // Verification and Completeness
    // ========================================================================

    @Test
    fun `marks migration complete only after all SP files verified`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("a" to "1")
        every { mockSpProfiles.all } returns mapOf("b" to "2")
        every { mockSpPerApp.all } returns mapOf("c" to "3")
        every { mockMainStore.allKeys() } returns arrayOf("a", "c")
        every { mockProfileStore.allKeys() } returns arrayOf("b")
        every { mockMainStore.encode(any<String>(), any<String>()) } returns true
        every { mockMainStore.encode(any<String>(), any<Boolean>()) } returns true
        every { mockProfileStore.encode(any<String>(), any<String>()) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        verify { mockMainStore.encode("migration_complete", true) }
    }

    @Test
    fun `returns Incomplete when verification fails - missing keys`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("key1" to "val1", "key2" to "val2")
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        // Only one key present after migration (simulating partial failure)
        every { mockMainStore.allKeys() } returns arrayOf("key1")
        every { mockMainStore.encode(any<String>(), any<String>()) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Incomplete>(result)
        assertEquals("tiger_config", result.spName)
        assertEquals(2, result.expected)
        assertEquals(1, result.actual)
        // Should NOT mark migration complete
        verify(exactly = 0) { mockMainStore.encode("migration_complete", true) }
    }

    @Test
    fun `does not mark complete when second SP file fails verification`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns mapOf("a" to "1")
        every { mockSpProfiles.all } returns mapOf("b" to "2", "c" to "3")
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        // mainStore verification passes
        every { mockMainStore.allKeys() } returns arrayOf("a")
        every { mockMainStore.encode(any<String>(), any<String>()) } returns true
        // profileStore verification fails (only 1 of 2 keys present)
        every { mockProfileStore.allKeys() } returns arrayOf("b")
        every { mockProfileStore.encode(any<String>(), any<String>()) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Incomplete>(result)
        assertEquals("tiger_profiles", result.spName)
        verify(exactly = 0) { mockMainStore.encode("migration_complete", true) }
    }

    // ========================================================================
    // Empty SP Files
    // ========================================================================

    @Test
    fun `handles all empty SP files gracefully`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false
        every { mockSpConfig.all } returns emptyMap<String, Any>()
        every { mockSpProfiles.all } returns emptyMap<String, Any>()
        every { mockSpPerApp.all } returns emptyMap<String, Any>()
        every { mockMainStore.encode("migration_complete", true) } returns true

        val result = MmkvMigrationHelper.migrateFromSharedPreferences(
            mockContext, mockMainStore, mockProfileStore
        )

        assertIs<MmkvMigrationHelper.MigrationResult.Success>(result)
        assertEquals(0, result.totalEntries)
        verify { mockMainStore.encode("migration_complete", true) }
    }

    // ========================================================================
    // Fallback Mechanism
    // ========================================================================

    @Test
    fun `isMmkvAvailable returns true when MMKV initializes successfully`() {
        every { MMKV.initialize(any<Context>()) } returns "/data/mmkv"

        val result = MmkvMigrationHelper.isMmkvAvailable(mockContext)

        assertTrue(result)
    }

    @Test
    fun `isMmkvAvailable returns false when MMKV throws exception`() {
        every { MMKV.initialize(any<Context>()) } throws RuntimeException("Storage full")

        val result = MmkvMigrationHelper.isMmkvAvailable(mockContext)

        assertEquals(false, result)
    }

    @Test
    fun `getFallbackSharedPreferences returns SP instance for given name`() {
        val mockFallbackSp = mockk<SharedPreferences>(relaxed = true)
        every { mockContext.getSharedPreferences("tiger_config", Context.MODE_PRIVATE) } returns mockFallbackSp

        val result = MmkvMigrationHelper.getFallbackSharedPreferences(mockContext, "tiger_config")

        assertEquals(mockFallbackSp, result)
    }

    // ========================================================================
    // isMigrationComplete
    // ========================================================================

    @Test
    fun `isMigrationComplete returns true when flag is set`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns true

        val result = MmkvMigrationHelper.isMigrationComplete(mockMainStore)

        assertTrue(result)
    }

    @Test
    fun `isMigrationComplete returns false when flag is not set`() {
        every { mockMainStore.decodeBool("migration_complete", false) } returns false

        val result = MmkvMigrationHelper.isMigrationComplete(mockMainStore)

        assertEquals(false, result)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun setMmkvConfigStoreInitialized(value: Boolean) {
        val field = MmkvConfigStore::class.java.getDeclaredField("initialized")
        field.isAccessible = true
        field.setBoolean(MmkvConfigStore, value)
    }
}
