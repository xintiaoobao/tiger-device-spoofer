package com.tiger.mask.oaid

import com.tiger.mask.native.RustBridge

/**
 * OAID (Open Anonymous Device Identifier) derivation utilities.
 *
 * Provides deterministic OAID generation from a profile seed and manufacturer string.
 * The derivation uses HMAC-SHA256(seed, "oaid:<manufacturer>") and formats the first
 * 16 bytes of the result as a UUID string (8-4-4-4-12 hex format).
 *
 * **Validates: Requirement 1.10** — OAID derived deterministically from Profile seed
 * using HMAC-SHA256 so that the same Profile always produces the same OAID.
 */
object OaidDerivation {

    /**
     * All supported manufacturer strings for OAID derivation.
     *
     * Each manufacturer corresponds to a specific OAID SDK:
     * - huawei: Huawei HMS OAID (IOpenDeviceIdentifierService)
     * - oppo: OPPO/OnePlus/Realme (IOpenID)
     * - oplus: Oplus standard ID (IOpenID variant)
     * - vivo: Vivo (ContentProvider-based)
     * - samsung: Samsung (IDeviceIdService)
     * - msa: MSA / Mobile Security Alliance (IMsaService)
     * - honor: Honor (IHonorIdService)
     */
    val SUPPORTED_MANUFACTURERS: Set<String> = setOf(
        "huawei", "oppo", "oplus", "vivo", "samsung", "msa", "honor"
    )

    /**
     * Derive a deterministic OAID for the given manufacturer from a profile seed.
     *
     * The derivation is:
     * 1. Compute HMAC-SHA256(seed, "oaid:<manufacturer>")
     * 2. Take the first 16 bytes of the 32-byte HMAC output
     * 3. Format as UUID string: xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx
     *
     * @param seed the profile seed bytes (typically 32 bytes from MMKV)
     * @param manufacturer one of the supported manufacturer strings
     * @return UUID-formatted OAID string (e.g., "a1b2c3d4-e5f6-7890-abcd-ef1234567890")
     * @throws IllegalArgumentException if manufacturer is not in [SUPPORTED_MANUFACTURERS]
     * @throws IllegalArgumentException if seed is empty
     */
    fun deriveOaid(seed: ByteArray, manufacturer: String): String {
        require(seed.isNotEmpty()) { "Seed must not be empty" }
        require(manufacturer in SUPPORTED_MANUFACTURERS) {
            "Unsupported manufacturer: '$manufacturer'. Supported: $SUPPORTED_MANUFACTURERS"
        }

        val data = "oaid:$manufacturer".toByteArray(Charsets.UTF_8)
        val hmac = RustBridge.hmacSha256WithKey(seed, data)
        return hmac.toUuidFormat()
    }

    /**
     * Check if a manufacturer string is supported for OAID derivation.
     *
     * @param manufacturer the manufacturer string to check
     * @return true if the manufacturer is supported
     */
    fun isManufacturerSupported(manufacturer: String): Boolean {
        return manufacturer in SUPPORTED_MANUFACTURERS
    }
}

/**
 * Convert a byte array (at least 16 bytes) to a UUID-formatted string.
 *
 * Takes the first 16 bytes and formats them as:
 * `xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx` (8-4-4-4-12 hex characters)
 *
 * This matches the standard UUID string representation (RFC 4122) in terms of
 * format, though the bytes are used directly without setting version/variant bits.
 *
 * @return UUID-formatted hex string
 * @throws IllegalArgumentException if the byte array has fewer than 16 bytes
 */
fun ByteArray.toUuidFormat(): String {
    require(this.size >= 16) {
        "ByteArray must have at least 16 bytes for UUID format, got ${this.size}"
    }

    val hex = StringBuilder(36)
    for (i in 0 until 16) {
        if (i == 4 || i == 6 || i == 8 || i == 10) {
            hex.append('-')
        }
        hex.append(String.format("%02x", this[i]))
    }
    return hex.toString()
}
