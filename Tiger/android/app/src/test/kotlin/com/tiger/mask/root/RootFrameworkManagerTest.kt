package com.tiger.mask.root

import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [RootFrameworkManager] detection priority chain.
 *
 * Tests verify:
 * - Detection priority order: Magisk → KernelSU → KernelPatch → APatch
 * - NoRootException when no framework is found
 * - getActiveFramework() behavior before/after detect()
 * - isDetected() and reset() state management
 */
class RootFrameworkManagerTest {

    private lateinit var manager: RootFrameworkManager

    @BeforeEach
    fun setUp() {
        manager = RootFrameworkManager()
        mockkConstructor(File::class)
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `detect returns MagiskAdapter when magisk path exists`() {
        mockFilePaths(magisk = true, ksu = false, kpatch = false, apatch = false)

        val adapter = manager.detect()

        assertEquals(FrameworkType.MAGISK, adapter.frameworkType)
        assertIs<MagiskAdapter>(adapter)
    }

    @Test
    fun `detect returns KernelSUAdapter when ksu path exists and magisk does not`() {
        mockFilePaths(magisk = false, ksu = true, kpatch = false, apatch = false)

        val adapter = manager.detect()

        assertEquals(FrameworkType.KERNELSU, adapter.frameworkType)
        assertIs<KernelSUAdapter>(adapter)
    }

    @Test
    fun `detect returns KernelPatchAdapter when kpatch path exists and higher priority absent`() {
        mockFilePaths(magisk = false, ksu = false, kpatch = true, apatch = false)

        val adapter = manager.detect()

        assertEquals(FrameworkType.KERNELPATCH, adapter.frameworkType)
        assertIs<KernelPatchAdapter>(adapter)
    }

    @Test
    fun `detect returns APatchAdapter when apatch path exists and higher priority absent`() {
        mockFilePaths(magisk = false, ksu = false, kpatch = false, apatch = true)

        val adapter = manager.detect()

        assertEquals(FrameworkType.APATCH, adapter.frameworkType)
        assertIs<APatchAdapter>(adapter)
    }

    @Test
    fun `detect throws NoRootException when no framework paths exist`() {
        mockFilePaths(magisk = false, ksu = false, kpatch = false, apatch = false)

        val exception = assertThrows<NoRootException> {
            manager.detect()
        }

        assertTrue(exception.message!!.contains("No supported root framework detected"))
    }

    @Test
    fun `detect prioritizes Magisk over KernelSU when both exist`() {
        mockFilePaths(magisk = true, ksu = true, kpatch = true, apatch = true)

        val adapter = manager.detect()

        assertEquals(FrameworkType.MAGISK, adapter.frameworkType)
    }

    @Test
    fun `detect prioritizes KernelSU over KernelPatch when both exist`() {
        mockFilePaths(magisk = false, ksu = true, kpatch = true, apatch = true)

        val adapter = manager.detect()

        assertEquals(FrameworkType.KERNELSU, adapter.frameworkType)
    }

    @Test
    fun `detect prioritizes KernelPatch over APatch when both exist`() {
        mockFilePaths(magisk = false, ksu = false, kpatch = true, apatch = true)

        val adapter = manager.detect()

        assertEquals(FrameworkType.KERNELPATCH, adapter.frameworkType)
    }

    @Test
    fun `getActiveFramework throws IllegalStateException before detect is called`() {
        val exception = assertThrows<IllegalStateException> {
            manager.getActiveFramework()
        }

        assertTrue(exception.message!!.contains("detect()"))
    }

    @Test
    fun `getActiveFramework returns adapter after detect is called`() {
        mockFilePaths(magisk = true, ksu = false, kpatch = false, apatch = false)

        manager.detect()
        val adapter = manager.getActiveFramework()

        assertNotNull(adapter)
        assertEquals(FrameworkType.MAGISK, adapter.frameworkType)
    }

    @Test
    fun `isDetected returns false before detect is called`() {
        assertFalse(manager.isDetected())
    }

    @Test
    fun `isDetected returns true after detect is called`() {
        mockFilePaths(magisk = true, ksu = false, kpatch = false, apatch = false)

        manager.detect()

        assertTrue(manager.isDetected())
    }

    @Test
    fun `reset clears the active adapter`() {
        mockFilePaths(magisk = true, ksu = false, kpatch = false, apatch = false)

        manager.detect()
        assertTrue(manager.isDetected())

        manager.reset()
        assertFalse(manager.isDetected())

        assertThrows<IllegalStateException> {
            manager.getActiveFramework()
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun mockFilePaths(
        magisk: Boolean,
        ksu: Boolean,
        kpatch: Boolean,
        apatch: Boolean
    ) {
        every { constructedWith<File>(match<String> { it == RootFrameworkManager.MAGISK_PATH }).exists() } returns magisk
        every { constructedWith<File>(match<String> { it == RootFrameworkManager.KERNELSU_PATH }).exists() } returns ksu
        every { constructedWith<File>(match<String> { it == RootFrameworkManager.KERNELPATCH_PATH }).exists() } returns kpatch
        every { constructedWith<File>(match<String> { it == RootFrameworkManager.APATCH_PATH }).exists() } returns apatch
    }
}
