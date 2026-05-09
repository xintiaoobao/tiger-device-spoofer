package com.tiger.mask.config

import android.content.Context
import com.tencent.mmkv.MMKV
import io.mockk.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [MmkvConfigStore].
 *
 * Tests cover:
 * - Initialization with MULTI_PROCESS_MODE for all stores
 * - Profile operations: get/set active profile, seed, version
 * - Risk score cache: caching, TTL expiration, version-code invalidation
 *
 * **Validates: Requirements 6.1, 6.4, 6.5, 6.7**
 */
class MmkvConfigStoreTest {

    private lateinit var mockContext: Context
    private lateinit var mockMainStore: MMKV
    private lateinit var mockProfileStore: MMKV
    private lateinit var mockCacheStore: MMKV

    @BeforeEach
    fun setup() {
        mockContext = mockk(relaxed = true)
        mockMainStore = mockk(relaxed = true)
        mockProfileStore = mockk(relaxed = true)
        mockCacheStore = mockk(relaxed = true)

        // Reset the singleton state via reflection for test isolation
        val initializedField = MmkvConfigStore::class.java.getDeclaredField("initialized")
        initializedField.isAccessible = true
        initializedField.setBoolean(MmkvConfigStore, false)

        val fallbackField = MmkvConfigStore::class.java.getDeclaredField("usingFallback")
        fallbackField.isAccessible = true
        fallbackField.setBoolean(MmkvConfigStore, false)

        // Mock MMKV static methods
        mockkStatic(MMKV::class)
        every { MMKV.initialize(any<Context>()) } returns "/data/data/com.tiger.mask/files/mmkv"
        every { MMKV.mmkvWithID("tiger_main", MMKV.MULTI_PROCESS_MODE) } returns mockMainStore
        every { MMKV.mmkvWithID("tiger_profile", MMKV.MULTI_PROCESS_MODE) } returns mockProfileStore
        every { MMKV.mmkvWithID("tiger_cache", MMKV.MULTI_PROCESS_MODE) } returns mockCacheStore

        // By default, mark migration as already complete so tests focus on their own concerns
        every { mockMainStore.decodeBool("migration_complete", false) } returns true
    }

    @Test
    fun `initialize creates all stores in MULTI_PROCESS_MODE`() {
        MmkvConfigStore.initialize(mockContext)

        verify { MMKV.initialize(mockContext) }
        verify { MMKV.mmkvWithID("tiger_main", MMKV.MULTI_PROCESS_MODE) }
        verify { MMKV.mmkvWithID("tiger_profile", MMKV.MULTI_PROCESS_MODE) }
        verify { MMKV.mmkvWithID("tiger_cache", MMKV.MULTI_PROCESS_MODE) }
        assertTrue(MmkvConfigStore.isInitialized())
    }

    @Test
    fun `initialize is idempotent - second call is no-op`() {
        MmkvConfigStore.initialize(mockContext)
        MmkvConfigStore.initialize(mockContext)

        // MMKV.initialize should only be called once
        verify(exactly = 1) { MMKV.initialize(any<Context>()) }
    }

    // ========================================================================
    // Profile Operations
    // ========================================================================

    @Test
    fun `getActiveProfileSeed returns stored seed bytes`() {
        val expectedSeed = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        every { mockProfileStore.getBytes("active_seed", any()) } returns expectedSeed

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getActiveProfileSeed()

        assertTrue(expectedSeed.contentEquals(result))
    }

    @Test
    fun `getActiveProfileSeed returns empty array when no seed stored`() {
        every { mockProfileStore.getBytes("active_seed", any()) } returns byteArrayOf()

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getActiveProfileSeed()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `getActiveProfileSeed returns empty array when store returns null`() {
        every { mockProfileStore.getBytes("active_seed", any()) } returns null

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getActiveProfileSeed()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `getActiveProfileJson returns stored profile JSON`() {
        val expectedJson = """{"brand":"Samsung","model":"Galaxy S24"}"""
        every { mockProfileStore.getString("active_profile", null) } returns expectedJson

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getActiveProfileJson()

        assertEquals(expectedJson, result)
    }

    @Test
    fun `getActiveProfileJson returns null when no profile stored`() {
        every { mockProfileStore.getString("active_profile", null) } returns null

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getActiveProfileJson()

        assertNull(result)
    }

    @Test
    fun `setActiveProfile stores JSON, seed, and increments version`() {
        val profileJson = """{"brand":"Pixel","model":"Pixel 8"}"""
        val seed = byteArrayOf(10, 20, 30, 40)
        every { mockProfileStore.getLong("profile_version", 0) } returns 5L
        every { mockProfileStore.putString(any(), any()) } returns true
        every { mockProfileStore.putBytes(any(), any()) } returns true
        every { mockProfileStore.putLong(any(), any()) } returns true

        MmkvConfigStore.initialize(mockContext)
        MmkvConfigStore.setActiveProfile(profileJson, seed)

        verify { mockProfileStore.putString("active_profile", profileJson) }
        verify { mockProfileStore.putBytes("active_seed", seed) }
        verify { mockProfileStore.putLong("profile_version", 6L) }
    }

    @Test
    fun `incrementProfileVersion increments from current value`() {
        every { mockProfileStore.getLong("profile_version", 0) } returns 42L
        every { mockProfileStore.putLong(any(), any()) } returns true

        MmkvConfigStore.initialize(mockContext)
        MmkvConfigStore.incrementProfileVersion()

        verify { mockProfileStore.putLong("profile_version", 43L) }
    }

    @Test
    fun `incrementProfileVersion starts from 0 when no version exists`() {
        every { mockProfileStore.getLong("profile_version", 0) } returns 0L
        every { mockProfileStore.putLong(any(), any()) } returns true

        MmkvConfigStore.initialize(mockContext)
        MmkvConfigStore.incrementProfileVersion()

        verify { mockProfileStore.putLong("profile_version", 1L) }
    }

    @Test
    fun `getProfileVersion returns current version`() {
        every { mockProfileStore.getLong("profile_version", 0) } returns 99L

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getProfileVersion()

        assertEquals(99L, result)
    }

    // ========================================================================
    // Risk Score Cache Operations
    // ========================================================================

    @Test
    fun `cacheRiskScore stores score, version code, and timestamp`() {
        every { mockCacheStore.putInt(any(), any()) } returns true
        every { mockCacheStore.putLong(any(), any()) } returns true

        MmkvConfigStore.initialize(mockContext)
        MmkvConfigStore.cacheRiskScore("com.example.app", 75, 123L)

        verify { mockCacheStore.putInt("risk_com.example.app", 75) }
        verify { mockCacheStore.putLong("risk_ver_com.example.app", 123L) }
        verify { mockCacheStore.putLong("risk_ts_com.example.app", any()) }
    }

    @Test
    fun `getCachedRiskScore returns score when version matches and within TTL`() {
        val now = System.currentTimeMillis()
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns 100L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns now - 1000 // 1 second ago
        every { mockCacheStore.getInt("risk_com.example.app", -1) } returns 65

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertEquals(65, result)
    }

    @Test
    fun `getCachedRiskScore returns null when version code differs`() {
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns 99L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns System.currentTimeMillis()

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertNull(result)
    }

    @Test
    fun `getCachedRiskScore returns null when TTL expired`() {
        val eightDaysAgo = System.currentTimeMillis() - (8L * 24 * 60 * 60 * 1000)
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns 100L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns eightDaysAgo

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertNull(result)
    }

    @Test
    fun `getCachedRiskScore returns null when no cached entry exists`() {
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns -1L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns 0L

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertNull(result)
    }

    @Test
    fun `getCachedRiskScore returns null when cached score is negative`() {
        val now = System.currentTimeMillis()
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns 100L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns now - 1000
        every { mockCacheStore.getInt("risk_com.example.app", -1) } returns -1

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertNull(result)
    }

    @Test
    fun `getCachedRiskScore returns score at exactly 7 days boundary`() {
        // Exactly 7 days minus 1ms — should still be valid
        val justUnderTtl = System.currentTimeMillis() - (7L * 24 * 60 * 60 * 1000) + 1
        every { mockCacheStore.getLong("risk_ver_com.example.app", -1) } returns 100L
        every { mockCacheStore.getLong("risk_ts_com.example.app", 0) } returns justUnderTtl
        every { mockCacheStore.getInt("risk_com.example.app", -1) } returns 50

        MmkvConfigStore.initialize(mockContext)
        val result = MmkvConfigStore.getCachedRiskScore("com.example.app", 100L)

        assertEquals(50, result)
    }

    // ========================================================================
    // Store Access
    // ========================================================================

    @Test
    fun `getMainStore throws when not initialized`() {
        assertThrows<IllegalStateException> {
            MmkvConfigStore.getMainStore()
        }
    }

    @Test
    fun `getMainStore returns store after initialization`() {
        MmkvConfigStore.initialize(mockContext)
        val store = MmkvConfigStore.getMainStore()
        assertEquals(mockMainStore, store)
    }
}
