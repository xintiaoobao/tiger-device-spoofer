package com.tiger.mask.profile

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Unit tests for [CanvasNoiseSeedDerivation].
 *
 * Covers:
 *  - Determinism: same profile ID always yields the same seed.
 *  - Distinctness: different profile IDs yield different seeds (a basic smoke
 *    check; task 10.2 adds a full property-based collision analysis).
 *  - Snapshot vector: freezes the SHA-256-big-endian contract so any future
 *    change to the derivation (byte order, digest algorithm, truncation point)
 *    fails loudly. Computed via Python reference:
 *
 *        python -c "import hashlib,struct;\
 *                   print(hex(struct.unpack('>q', \
 *                   hashlib.sha256(b'profile-abc-001').digest()[:8])[0]))"
 *
 *    → -0x3c7b8be78cc92318 (signed) = 0xc38474187336dce8 (unsigned u64 bits)
 *
 *  - Input validation: empty profileId is rejected.
 *
 * **Validates: Requirement 6.2**
 */
class CanvasNoiseSeedDerivationTest {

    @Test
    fun `same profileId produces identical seed across calls`() {
        val a = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("profile-42")
        val b = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("profile-42")
        assertEquals(a, b)
    }

    @Test
    fun `different profileIds produce different seeds`() {
        val a = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("profile-a")
        val b = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("profile-b")
        assertNotEquals(a, b)
    }

    @Test
    fun `UUID-style profileIds produce different seeds`() {
        val a = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed(
            "11111111-2222-3333-4444-555555555555"
        )
        val b = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed(
            "11111111-2222-3333-4444-555555555556"
        )
        // One-byte differing input must avalanche through SHA-256.
        assertNotEquals(a, b)
    }

    @Test
    fun `snapshot vector locks the SHA-256 big-endian contract`() {
        // Computed by reference implementation (Python stdlib hashlib + struct).
        // If this test fails, the derivation contract has drifted and every
        // previously-activated Profile would get a different Canvas seed on
        // upgrade. Do NOT update this value without an explicit migration plan.
        val expected = -0x3c7b8be78cc92318L
        val actual = CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("profile-abc-001")
        assertEquals(expected, actual)
    }

    @Test
    fun `empty profileId is rejected`() {
        assertThrows<IllegalArgumentException> {
            CanvasNoiseSeedDerivation.deriveCanvasNoiseSeed("")
        }
    }
}
