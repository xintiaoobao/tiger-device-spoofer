//! SM3 hash function (国密).
//!
//! Provides cryptographic hashing using the Chinese national standard SM3 algorithm.
//! Output is 256 bits (32 bytes), equivalent in purpose to SHA-256 in international mode.
//!
//! # Security Properties
//! - 256-bit (32-byte) digest output
//! - Collision resistance: ~2^128 operations
//! - Preimage resistance: ~2^256 operations
//! - Deterministic: same input always produces same output
//!
//! # Usage
//! ```
//! use libtiger_core::crypto::sm3::{sm3_hash, sm3_hash_hex};
//!
//! let data = b"Hello, SM3!";
//! let hash = sm3_hash(data);
//! assert_eq!(hash.len(), 32);
//!
//! let hex = sm3_hash_hex(data);
//! assert_eq!(hex.len(), 64);
//! ```

use smcrypto::sm3 as sm3_impl;

/// Compute SM3 hash of the given data, returning raw 32-byte digest.
///
/// SM3 is the Chinese national standard hash function (GB/T 32905-2016),
/// producing a 256-bit (32-byte) digest. It is used in Chinese cryptographic
/// mode for HMAC-SM3, KDF-SM3, and integrity verification.
///
/// # Arguments
/// - `data`: Input data of arbitrary length
///
/// # Returns
/// A 32-byte array containing the SM3 digest.
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm3::sm3_hash;
///
/// let hash = sm3_hash(b"abc");
/// assert_eq!(hash.len(), 32);
/// ```
pub fn sm3_hash(data: &[u8]) -> [u8; 32] {
    let raw = sm3_impl::sm3_hash_raw(data);
    let mut output = [0u8; 32];
    output.copy_from_slice(&raw[..32]);
    output
}

/// Compute SM3 hash of the given data, returning a lowercase hex string.
///
/// This is a convenience wrapper that returns the hash as a 64-character
/// hexadecimal string, useful for display, logging, and comparison purposes.
///
/// # Arguments
/// - `data`: Input data of arbitrary length
///
/// # Returns
/// A 64-character lowercase hex string representing the 32-byte SM3 digest.
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm3::sm3_hash_hex;
///
/// let hex = sm3_hash_hex(b"abc");
/// assert_eq!(hex.len(), 64);
/// assert_eq!(hex, "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0");
/// ```
pub fn sm3_hash_hex(data: &[u8]) -> String {
    sm3_impl::sm3_hash(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sm3_hash_determinism() {
        // Same input must always produce the same hash
        let data = b"deterministic test data";
        let hash1 = sm3_hash(data);
        let hash2 = sm3_hash(data);
        assert_eq!(hash1, hash2, "SM3 hash must be deterministic");
    }

    #[test]
    fn test_sm3_hash_produces_32_bytes() {
        let data = b"test";
        let hash = sm3_hash(data);
        assert_eq!(hash.len(), 32, "SM3 hash must produce exactly 32 bytes");
    }

    #[test]
    fn test_sm3_hash_empty_input() {
        let hash = sm3_hash(b"");
        assert_eq!(hash.len(), 32, "SM3 hash of empty input must still be 32 bytes");
        // Verify determinism for empty input
        let hash2 = sm3_hash(b"");
        assert_eq!(hash, hash2, "SM3 hash of empty input must be deterministic");
    }

    #[test]
    fn test_sm3_hash_known_vector() {
        // Known test vector: SM3("abc") from the GB/T 32905-2016 standard
        let hash_hex = sm3_hash_hex(b"abc");
        assert_eq!(hash_hex, "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0");
    }

    #[test]
    fn test_sm3_hash_hex_is_64_chars() {
        let hex = sm3_hash_hex(b"any data");
        assert_eq!(hex.len(), 64, "SM3 hex hash must be exactly 64 characters");
        // Verify it's valid lowercase hex
        assert!(hex.chars().all(|c| c.is_ascii_hexdigit()),
            "SM3 hex hash must contain only hex characters");
    }

    #[test]
    fn test_sm3_hash_hex_is_lowercase() {
        let hex = sm3_hash_hex(b"test lowercase");
        assert_eq!(hex, hex.to_lowercase(),
            "SM3 hex hash must be lowercase");
    }

    #[test]
    fn test_sm3_hash_different_inputs_produce_different_hashes() {
        let hash1 = sm3_hash(b"input one");
        let hash2 = sm3_hash(b"input two");
        assert_ne!(hash1, hash2, "Different inputs should produce different hashes");
    }

    #[test]
    fn test_sm3_hash_consistency_between_raw_and_hex() {
        let data = b"consistency check";
        let raw = sm3_hash(data);
        let hex = sm3_hash_hex(data);

        // Convert raw to hex and compare
        let raw_as_hex: String = raw.iter().map(|b| format!("{:02x}", b)).collect();
        assert_eq!(raw_as_hex, hex,
            "Raw hash converted to hex must match hex hash output");
    }

    #[test]
    fn test_sm3_hash_large_input() {
        // Test with a large input (10KB)
        let data = vec![0xABu8; 10_000];
        let hash = sm3_hash(&data);
        assert_eq!(hash.len(), 32);

        // Verify determinism with large input
        let hash2 = sm3_hash(&data);
        assert_eq!(hash, hash2);
    }

    #[test]
    fn test_sm3_hash_single_bit_difference() {
        // Changing a single bit should produce a completely different hash (avalanche effect)
        let data1 = vec![0u8; 64];
        let mut data2 = vec![0u8; 64];
        data2[0] = 1; // Flip one bit

        let hash1 = sm3_hash(&data1);
        let hash2 = sm3_hash(&data2);
        assert_ne!(hash1, hash2, "Single bit change should produce different hash");

        // Count differing bits (should be roughly 50% for a good hash)
        let differing_bits: u32 = hash1.iter().zip(hash2.iter())
            .map(|(a, b)| (a ^ b).count_ones())
            .sum();
        // With 256 bits total, expect roughly 128 bits to differ (±40 is reasonable)
        assert!(differing_bits > 80, "Avalanche effect: expected many bits to differ, got {}", differing_bits);
    }
}
