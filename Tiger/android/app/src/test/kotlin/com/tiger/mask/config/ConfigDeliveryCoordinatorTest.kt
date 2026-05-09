package com.tiger.mask.config

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.tencent.mmkv.MMKV
import com.tiger.mask.data.db.ProfileDao
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit tests for [ConfigDeliveryCoordinator].
 *
 * Validates:
 * - Config version increments monotonically on activation
 * - ContentObserver notifications are dispatched on activation
 * - Version is persisted via MMKV across coordinator instances
 * - Active profile updates only trigger delivery for the active profile
 * - Profile deletion triggers notification when active profile is deleted
 *
 * **Validates: Requirements 1.2, 6.1, 9.2**
 */
class ConfigDeliveryCoordinatorTest {

    private lateinit var context: Context
    private lateinit var contentResolver: ContentResolver
    private lateinit var profileDao: ProfileDao
    private lateinit var mockMmkvStore: MMKV

    /** In-memory storage to simulate MMKV behavior */
    private val mmkvData = mutableMapOf<String, Any?>()

    @BeforeEach
    fun setup() {
        context = mockk(relaxed = true)
        contentResolver = mockk(relaxed = true)
        profileDao = mockk(relaxed = true)
        mockMmkvStore = mockk(relaxed = true)

        mmkvData.clear()

        every { context.applicationContext } returns context
        every { context.contentResolver } returns contentResolver

        // Mock MMKV static methods
        mockkStatic(MMKV::class)
        every { MMKV.mmkvWithID("tiger_config_delivery", MMKV.MULTI_PROCESS_MODE) } returns mockMmkvStore

        // Simulate MMKV getLong for config_version (starts at 0)
        every { mockMmkvStore.getLong("config_version", 0L) } answers {
            (mmkvData["config_version"] as? Long) ?: 0L
        }

        // Simulate MMKV getString for active_profile_id
        every { mockMmkvStore.getString("active_profile_id", null) } answers {
            mmkvData["active_profile_id"] as? String
        }

        // Simulate MMKV putLong
        every { mockMmkvStore.putLong(any(), any()) } answers {
            mmkvData[firstArg()] = secondArg<Long>()
            true
        }

        // Simulate MMKV putString
        every { mockMmkvStore.putString(any(), any()) } answers {
            mmkvData[firstArg()] = secondArg<String>()
            true
        }

        // Simulate MMKV removeValueForKey
        every { mockMmkvStore.removeValueForKey(any()) } answers {
            mmkvData.remove(firstArg())
        }

        // Reset singleton for test isolation
        resetCoordinatorSingleton()
    }

    private fun resetCoordinatorSingleton() {
        try {
            val instanceField = ConfigDeliveryCoordinator::class.java.getDeclaredField("instance")
            instanceField.isAccessible = true
            instanceField.set(null, null)
        } catch (_: Exception) {
            // Field may not exist in some configurations
        }
    }

    @Test
    fun `onProfileActivated increments version monotonically`() = runBlocking {
        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        val v1 = coordinator.onProfileActivated("profile-1")
        val v2 = coordinator.onProfileActivated("profile-2")
        val v3 = coordinator.onProfileActivated("profile-3")

        assertTrue(v2 > v1, "Version should increase: v2=$v2 > v1=$v1")
        assertTrue(v3 > v2, "Version should increase: v3=$v3 > v2=$v2")
    }

    @Test
    fun `onProfileActivated notifies ContentObservers`() = runBlocking {
        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        coordinator.onProfileActivated("profile-1")

        // Should notify profile URI, per_app URI, and version URI
        verify(atLeast = 3) { contentResolver.notifyChange(any<Uri>(), isNull()) }
    }

    @Test
    fun `onProfileActivated persists version and profile ID to MMKV`() = runBlocking {
        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        coordinator.onProfileActivated("test-profile-id")

        verify { mockMmkvStore.putString("active_profile_id", "test-profile-id") }
        verify { mockMmkvStore.putLong("config_version", any()) }
    }

    @Test
    fun `onActiveProfileUpdated skips delivery for non-active profile`() = runBlocking {
        mmkvData["active_profile_id"] = "active-id"

        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        val result = coordinator.onActiveProfileUpdated("different-id")

        assertEquals(-1L, result, "Should return -1 for non-active profile")
        // Should NOT notify observers for non-active profile update
        verify(exactly = 0) { contentResolver.notifyChange(any<Uri>(), isNull()) }
    }

    @Test
    fun `onActiveProfileUpdated triggers delivery for active profile`() = runBlocking {
        mmkvData["active_profile_id"] = "active-id"

        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        val result = coordinator.onActiveProfileUpdated("active-id")

        assertTrue(result > 0, "Should return positive version for active profile update")
        verify(atLeast = 3) { contentResolver.notifyChange(any<Uri>(), isNull()) }
    }

    @Test
    fun `onProfileDeleted notifies when active profile is deleted`() = runBlocking {
        mmkvData["active_profile_id"] = "to-delete-id"

        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        coordinator.onProfileDeleted("to-delete-id")

        verify(atLeast = 3) { contentResolver.notifyChange(any<Uri>(), isNull()) }
        verify { mockMmkvStore.removeValueForKey("active_profile_id") }
    }

    @Test
    fun `onProfileDeleted does nothing when non-active profile is deleted`() = runBlocking {
        mmkvData["active_profile_id"] = "active-id"

        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        coordinator.onProfileDeleted("other-id")

        // Should NOT notify observers
        verify(exactly = 0) { contentResolver.notifyChange(any<Uri>(), isNull()) }
    }

    @Test
    fun `getCurrentVersion returns latest version`() = runBlocking {
        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        val v1 = coordinator.onProfileActivated("p1")
        assertEquals(v1, coordinator.getCurrentVersion())

        val v2 = coordinator.onProfileActivated("p2")
        assertEquals(v2, coordinator.getCurrentVersion())
    }

    @Test
    fun `forceInvalidateAll increments version and notifies`() = runBlocking {
        val coordinator = ConfigDeliveryCoordinator.getInstance(context, profileDao)

        val vBefore = coordinator.getCurrentVersion()
        coordinator.forceInvalidateAll()
        val vAfter = coordinator.getCurrentVersion()

        assertTrue(vAfter > vBefore, "Version should increase after force invalidation")
        verify(atLeast = 3) { contentResolver.notifyChange(any<Uri>(), isNull()) }
    }
}
