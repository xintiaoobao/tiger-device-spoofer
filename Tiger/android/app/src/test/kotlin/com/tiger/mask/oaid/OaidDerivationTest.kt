package com.tiger.mask.oaid

import com.tiger.mask.native.RustBridge
import io.mockk.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Unit tests for [OaidDerivation] and [ByteArray.toUuidFormat].
 *
 * Tests cover:
 * - OAID derivation is deterministic (same seed + manufacturer = same OAID)
 * - Different manufacturers produce different OAIDs
 * - Different seeds produce different OAIDs
 * - Output is valid UUID format (8-4-4-4-12 hex pattern)
 * - All 7 manufacturers are supported
 * - Input validation (empty seed, unsupported manufacturer)
 *
 * **Validates: Requirement 1.10**
 */
class OaidDerivationTest {

    @BeforeEach
    fun setup() {
        mockkObject(RustBridge)
    }

    /**
     * Helper: mock RustBridge.hmacSha256WithKey to return a deterministic
     * HMAC based on key + data content (simulates real HMAC behavior).
     */
    private fun mockHmacDeterministic() {
        every { RustBridge.hmacSha256WithKey(any(), any()) } answers {
            val key = firstArg<ByteArray>()
            val data = secondArg<ByteArray>()
            // Simulate deterministic HMAC: simple XOR-based hash for testing
            // This produces unique 32-byte output for different (key, data) pairs
            val combined = key + data
            val result = ByteArray(32)
            for (i in combined.indices) {
                result[i % 32] = (result[i % 32].toInt() xor combined[i].toInt()).toByte()
            }
            // Ensure non-zero output for readability
            for (i in result.indices) {
                if (result[i] == 0.toByte()) {
                    result[i] = ((i + 1) * 17).toByte()
                }
            }
            result
        }
    }

    // ─── Determinism ────────────────────────────────────────────────────────────

    @Test
    fun `deriveOaid is deterministic - same seed and manufacturer produce same OAID`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { it.toByte() }
        val oaid1 = OaidDerivation.deriveOaid(seed, "huawei")
        val oaid2 = OaidDerivation.deriveOaid(seed, "huawei")

        assertEquals(oaid1, oaid2, "Same seed + manufacturer must produce identical OAID")
    }

    @Test
    fun `deriveOaid calls RustBridge with correct parameters`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0x42.toByte() }
        OaidDerivation.deriveOaid(seed, "oppo")

        verify {
            RustBridge.hmacSha256WithKey(
                seed,
                "oaid:oppo".toByteArray(Charsets.UTF_8)
            )
        }
    }

    // ─── Different manufacturers produce different OAIDs ────────────────────────

    @Test
    fun `different manufacturers produce different OAIDs with same seed`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { (it * 3).toByte() }
        val oaids = OaidDerivation.SUPPORTED_MANUFACTURERS.map { manufacturer ->
            manufacturer to OaidDerivation.deriveOaid(seed, manufacturer)
        }

        // All OAIDs should be unique
        val uniqueOaids = oaids.map { it.second }.toSet()
        assertEquals(
            oaids.size, uniqueOaids.size,
            "Each manufacturer must produce a unique OAID. Duplicates found in: $oaids"
        )
    }

    @Test
    fun `huawei and samsung produce different OAIDs`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0xAA.toByte() }
        val huaweiOaid = OaidDerivation.deriveOaid(seed, "huawei")
        val samsungOaid = OaidDerivation.deriveOaid(seed, "samsung")

        assertNotEquals(huaweiOaid, samsungOaid)
    }

    // ─── Different seeds produce different OAIDs ────────────────────────────────

    @Test
    fun `different seeds produce different OAIDs for same manufacturer`() {
        mockHmacDeterministic()

        val seed1 = ByteArray(32) { 0x11.toByte() }
        val seed2 = ByteArray(32) { 0x22.toByte() }

        val oaid1 = OaidDerivation.deriveOaid(seed1, "huawei")
        val oaid2 = OaidDerivation.deriveOaid(seed2, "huawei")

        assertNotEquals(oaid1, oaid2, "Different seeds must produce different OAIDs")
    }

    @Test
    fun `single byte difference in seed produces different OAID`() {
        mockHmacDeterministic()

        val seed1 = ByteArray(32) { 0x42.toByte() }
        val seed2 = seed1.copyOf()
        seed2[0] = 0x43.toByte()

        val oaid1 = OaidDerivation.deriveOaid(seed1, "vivo")
        val oaid2 = OaidDerivation.deriveOaid(seed2, "vivo")

        assertNotEquals(oaid1, oaid2)
    }

    // ─── UUID format validation ─────────────────────────────────────────────────

    @Test
    fun `deriveOaid output matches UUID format pattern`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { it.toByte() }
        val uuidPattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        for (manufacturer in OaidDerivation.SUPPORTED_MANUFACTURERS) {
            val oaid = OaidDerivation.deriveOaid(seed, manufacturer)
            assertTrue(
                uuidPattern.matches(oaid),
                "OAID for '$manufacturer' must match UUID format (8-4-4-4-12), got: $oaid"
            )
        }
    }

    @Test
    fun `UUID format has correct length of 36 characters`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0xFF.toByte() }
        val oaid = OaidDerivation.deriveOaid(seed, "msa")

        assertEquals(36, oaid.length, "UUID string must be exactly 36 characters")
    }

    @Test
    fun `UUID format has hyphens at correct positions`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0xBB.toByte() }
        val oaid = OaidDerivation.deriveOaid(seed, "honor")

        assertEquals('-', oaid[8], "Hyphen expected at position 8")
        assertEquals('-', oaid[13], "Hyphen expected at position 13")
        assertEquals('-', oaid[18], "Hyphen expected at position 18")
        assertEquals('-', oaid[23], "Hyphen expected at position 23")
    }

    // ─── All 7 manufacturers supported ──────────────────────────────────────────

    @Test
    fun `all 7 manufacturers are in SUPPORTED_MANUFACTURERS set`() {
        val expected = setOf("huawei", "oppo", "oplus", "vivo", "samsung", "msa", "honor")
        assertEquals(expected, OaidDerivation.SUPPORTED_MANUFACTURERS)
        assertEquals(7, OaidDerivation.SUPPORTED_MANUFACTURERS.size)
    }

    @Test
    fun `all 7 manufacturers can derive OAID without error`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { (it * 7).toByte() }
        for (manufacturer in OaidDerivation.SUPPORTED_MANUFACTURERS) {
            val oaid = OaidDerivation.deriveOaid(seed, manufacturer)
            assertTrue(oaid.isNotEmpty(), "OAID for '$manufacturer' must not be empty")
        }
    }

    @Test
    fun `isManufacturerSupported returns true for all supported manufacturers`() {
        for (manufacturer in listOf("huawei", "oppo", "oplus", "vivo", "samsung", "msa", "honor")) {
            assertTrue(
                OaidDerivation.isManufacturerSupported(manufacturer),
                "'$manufacturer' should be supported"
            )
        }
    }

    @Test
    fun `isManufacturerSupported returns false for unsupported manufacturers`() {
        for (manufacturer in listOf("xiaomi", "google", "apple", "unknown", "")) {
            assertEquals(
                false,
                OaidDerivation.isManufacturerSupported(manufacturer),
                "'$manufacturer' should not be supported"
            )
        }
    }

    // ─── Input validation ───────────────────────────────────────────────────────

    @Test
    fun `deriveOaid throws on empty seed`() {
        mockHmacDeterministic()

        val exception = assertThrows<IllegalArgumentException> {
            OaidDerivation.deriveOaid(ByteArray(0), "huawei")
        }
        assertTrue(exception.message!!.contains("Seed must not be empty"))
    }

    @Test
    fun `deriveOaid throws on unsupported manufacturer`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0x42.toByte() }
        val exception = assertThrows<IllegalArgumentException> {
            OaidDerivation.deriveOaid(seed, "xiaomi")
        }
        assertTrue(exception.message!!.contains("Unsupported manufacturer"))
    }

    @Test
    fun `deriveOaid throws on empty manufacturer string`() {
        mockHmacDeterministic()

        val seed = ByteArray(32) { 0x42.toByte() }
        assertThrows<IllegalArgumentException> {
            OaidDerivation.deriveOaid(seed, "")
        }
    }

    // ─── ByteArray.toUuidFormat extension tests ─────────────────────────────────

    @Test
    fun `toUuidFormat converts 16 bytes to correct UUID string`() {
        val bytes = byteArrayOf(
            0x01, 0x02, 0x03, 0x04,  // 01020304
            0x05, 0x06,              // 0506
            0x07, 0x08,              // 0708
            0x09, 0x0A,              // 090a
            0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10  // 0b0c0d0e0f10
        )
        val uuid = bytes.toUuidFormat()
        assertEquals("01020304-0506-0708-090a-0b0c0d0e0f10", uuid)
    }

    @Test
    fun `toUuidFormat uses only first 16 bytes of longer array`() {
        val bytes = ByteArray(32) { it.toByte() }
        val uuid = bytes.toUuidFormat()
        // First 16 bytes: 00 01 02 03 04 05 06 07 08 09 0a 0b 0c 0d 0e 0f
        assertEquals("00010203-0405-0607-0809-0a0b0c0d0e0f", uuid)
    }

    @Test
    fun `toUuidFormat handles all-zeros`() {
        val bytes = ByteArray(16) { 0 }
        val uuid = bytes.toUuidFormat()
        assertEquals("00000000-0000-0000-0000-000000000000", uuid)
    }

    @Test
    fun `toUuidFormat handles all-FF bytes`() {
        val bytes = ByteArray(16) { 0xFF.toByte() }
        val uuid = bytes.toUuidFormat()
        assertEquals("ffffffff-ffff-ffff-ffff-ffffffffffff", uuid)
    }

    @Test
    fun `toUuidFormat throws on array shorter than 16 bytes`() {
        val bytes = ByteArray(15) { it.toByte() }
        assertThrows<IllegalArgumentException> {
            bytes.toUuidFormat()
        }
    }

    @Test
    fun `toUuidFormat output uses lowercase hex`() {
        val bytes = byteArrayOf(
            0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(), 0x12,
            0x34, 0x56, 0x78, 0x9A.toByte(),
            0xBC.toByte(), 0xDE.toByte(), 0xF0.toByte(), 0x11,
            0x22, 0x33, 0x44, 0x55
        )
        val uuid = bytes.toUuidFormat()
        assertEquals(uuid, uuid.lowercase(), "UUID must use lowercase hex characters")
    }
}
