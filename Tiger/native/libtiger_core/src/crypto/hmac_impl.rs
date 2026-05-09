//! HMAC implementation supporting dual mode:
//! - HMAC-SHA256 for International mode
//! - HMAC-SM3 for Chinese mode (国密)
//!
//! Provides `hmac(key, data) -> tag` and `hmac_verify(key, data, tag) -> bool`.
//!
//! # Security Properties
//! - HMAC-SHA256: 256-bit tag, 128-bit security against forgery
//! - HMAC-SM3: 256-bit tag, manual HMAC construction using SM3 hash
//! - Constant-time comparison for tag verification (prevents timing attacks)
//!
//! # HMAC-SM3 Construction
//! Implements RFC 2104 HMAC using SM3 as the underlying hash:
//! ```text
//! HMAC(K, m) = H((K' ⊕ opad) || H((K' ⊕ ipad) || m))
//! ```
//! Where:
//! - K' = K if len(K) <= block_size, else K' = H(K)
//! - ipad = 0x36 repeated to block_size (64 bytes for SM3)
//! - opad = 0x5C repeated to block_size (64 bytes for SM3)

use hmac::{Hmac, Mac};
use sha2::Sha256;

use super::sm3::sm3_hash;

/// SM3 block size in bytes (512 bits = 64 bytes, same as SHA-256).
const SM3_BLOCK_SIZE: usize = 64;

/// HMAC inner padding byte.
const IPAD: u8 = 0x36;

/// HMAC outer padding byte.
const OPAD: u8 = 0x5C;

// ─── HMAC-SHA256 ────────────────────────────────────────────────────────────────

/// Compute HMAC-SHA256 over data with the given key.
///
/// Uses the `hmac` crate's constant-time implementation backed by SHA-256.
///
/// # Arguments
/// - `key`: HMAC key of arbitrary length (will be hashed if > 64 bytes)
/// - `data`: Message data to authenticate
///
/// # Returns
/// A 32-byte HMAC-SHA256 tag.
///
/// # Example
/// ```
/// use libtiger_core::crypto::hmac_impl::hmac_sha256;
///
/// let key = b"secret key";
/// let data = b"message to authenticate";
/// let tag = hmac_sha256(key, data);
/// assert_eq!(tag.len(), 32);
/// ```
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <Hmac<Sha256>>::new_from_slice(key)
        .unwrap(); // HMAC accepts keys of any length — infallible
    mac.update(data);
    let result = mac.finalize();
    let mut output = [0u8; 32];
    output.copy_from_slice(&result.into_bytes());
    output
}

/// Verify an HMAC-SHA256 tag over data.
///
/// Uses constant-time comparison to prevent timing side-channel attacks.
///
/// # Arguments
/// - `key`: HMAC key (must match the key used to compute the tag)
/// - `data`: Original message data
/// - `tag`: The 32-byte HMAC tag to verify
///
/// # Returns
/// `true` if the tag is valid, `false` otherwise.
///
/// # Security
/// This function uses constant-time comparison internally (via the `hmac` crate's
/// `verify_slice`), making it resistant to timing attacks.
pub fn hmac_sha256_verify(key: &[u8], data: &[u8], tag: &[u8; 32]) -> bool {
    let mut mac = <Hmac<Sha256>>::new_from_slice(key)
        .unwrap(); // HMAC accepts keys of any length — infallible
    mac.update(data);
    mac.verify_slice(tag).is_ok()
}

// ─── HMAC-SM3 ───────────────────────────────────────────────────────────────────

/// Compute HMAC-SM3 over data with the given key.
///
/// Implements the HMAC construction (RFC 2104) manually using SM3 as the
/// underlying hash function:
/// ```text
/// HMAC(K, m) = SM3((K' ⊕ opad) || SM3((K' ⊕ ipad) || m))
/// ```
///
/// # Arguments
/// - `key`: HMAC key of arbitrary length (will be hashed with SM3 if > 64 bytes)
/// - `data`: Message data to authenticate
///
/// # Returns
/// A 32-byte HMAC-SM3 tag.
///
/// # Example
/// ```
/// use libtiger_core::crypto::hmac_impl::hmac_sm3;
///
/// let key = b"secret key";
/// let data = b"message to authenticate";
/// let tag = hmac_sm3(key, data);
/// assert_eq!(tag.len(), 32);
/// ```
pub fn hmac_sm3(key: &[u8], data: &[u8]) -> [u8; 32] {
    // Step 1: Derive K' (key padded/hashed to block size)
    let k_prime = derive_key_prime(key);

    // Step 2: Compute inner hash = SM3((K' ⊕ ipad) || m)
    let mut inner_input = Vec::with_capacity(SM3_BLOCK_SIZE + data.len());
    for i in 0..SM3_BLOCK_SIZE {
        inner_input.push(k_prime[i] ^ IPAD);
    }
    inner_input.extend_from_slice(data);
    let inner_hash = sm3_hash(&inner_input);

    // Step 3: Compute outer hash = SM3((K' ⊕ opad) || inner_hash)
    let mut outer_input = Vec::with_capacity(SM3_BLOCK_SIZE + 32);
    for i in 0..SM3_BLOCK_SIZE {
        outer_input.push(k_prime[i] ^ OPAD);
    }
    outer_input.extend_from_slice(&inner_hash);
    sm3_hash(&outer_input)
}

/// Verify an HMAC-SM3 tag over data.
///
/// Uses constant-time comparison to prevent timing side-channel attacks.
///
/// # Arguments
/// - `key`: HMAC key (must match the key used to compute the tag)
/// - `data`: Original message data
/// - `tag`: The 32-byte HMAC-SM3 tag to verify
///
/// # Returns
/// `true` if the tag is valid, `false` otherwise.
///
/// # Security
/// This function uses constant-time byte comparison to prevent timing attacks.
pub fn hmac_sm3_verify(key: &[u8], data: &[u8], tag: &[u8; 32]) -> bool {
    let computed = hmac_sm3(key, data);
    constant_time_eq(&computed, tag)
}

/// Derive K' from the HMAC key according to RFC 2104:
/// - If key length <= block_size: pad with zeros to block_size
/// - If key length > block_size: hash the key with SM3, then pad to block_size
fn derive_key_prime(key: &[u8]) -> [u8; SM3_BLOCK_SIZE] {
    let mut k_prime = [0u8; SM3_BLOCK_SIZE];

    if key.len() <= SM3_BLOCK_SIZE {
        // Key fits in one block — copy and zero-pad
        k_prime[..key.len()].copy_from_slice(key);
    } else {
        // Key is too long — hash it first to get 32 bytes, then zero-pad
        let hashed_key = sm3_hash(key);
        k_prime[..32].copy_from_slice(&hashed_key);
    }

    k_prime
}

/// Constant-time byte array comparison.
///
/// Compares two byte slices in constant time to prevent timing side-channel attacks.
/// Returns `true` if and only if both slices have the same length and identical contents.
fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }

    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    // ─── HMAC-SHA256 Tests ──────────────────────────────────────────────────────

    #[test]
    fn test_hmac_sha256_compute_verify_roundtrip() {
        let key = b"test-hmac-key-for-tiger";
        let data = b"Profile data to authenticate";

        let tag = hmac_sha256(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sha256_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sha256_verify_fails_with_wrong_key() {
        let key = b"correct-key";
        let wrong_key = b"wrong-key-here";
        let data = b"some important data";

        let tag = hmac_sha256(key, data);
        assert!(!hmac_sha256_verify(wrong_key, data, &tag));
    }

    #[test]
    fn test_hmac_sha256_verify_fails_with_tampered_data() {
        let key = b"hmac-key";
        let data = b"original data";
        let tampered_data = b"tampered data";

        let tag = hmac_sha256(key, data);
        assert!(!hmac_sha256_verify(key, tampered_data, &tag));
    }

    #[test]
    fn test_hmac_sha256_verify_fails_with_tampered_tag() {
        let key = b"hmac-key";
        let data = b"some data";

        let mut tag = hmac_sha256(key, data);
        // Flip one bit in the tag
        tag[0] ^= 0x01;
        assert!(!hmac_sha256_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sha256_deterministic() {
        let key = b"deterministic-key";
        let data = b"deterministic-data";

        let tag1 = hmac_sha256(key, data);
        let tag2 = hmac_sha256(key, data);
        assert_eq!(tag1, tag2, "HMAC-SHA256 must be deterministic");
    }

    #[test]
    fn test_hmac_sha256_different_keys_produce_different_tags() {
        let key1 = b"key-one";
        let key2 = b"key-two";
        let data = b"same data";

        let tag1 = hmac_sha256(key1, data);
        let tag2 = hmac_sha256(key2, data);
        assert_ne!(tag1, tag2);
    }

    #[test]
    fn test_hmac_sha256_different_data_produce_different_tags() {
        let key = b"same-key";
        let data1 = b"data one";
        let data2 = b"data two";

        let tag1 = hmac_sha256(key, data1);
        let tag2 = hmac_sha256(key, data2);
        assert_ne!(tag1, tag2);
    }

    #[test]
    fn test_hmac_sha256_empty_data() {
        let key = b"key-for-empty";
        let data = b"";

        let tag = hmac_sha256(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sha256_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sha256_empty_key() {
        let key = b"";
        let data = b"data with empty key";

        let tag = hmac_sha256(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sha256_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sha256_long_key() {
        // Key longer than SHA-256 block size (64 bytes) — should be hashed internally
        let key = vec![0xABu8; 128];
        let data = b"data with long key";

        let tag = hmac_sha256(&key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sha256_verify(&key, data, &tag));
    }

    // ─── HMAC-SM3 Tests ─────────────────────────────────────────────────────────

    #[test]
    fn test_hmac_sm3_compute_verify_roundtrip() {
        let key = b"test-hmac-sm3-key-for-tiger";
        let data = b"Profile data to authenticate with SM3";

        let tag = hmac_sm3(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sm3_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_verify_fails_with_wrong_key() {
        let key = b"correct-sm3-key";
        let wrong_key = b"wrong-sm3-key";
        let data = b"some important data for SM3";

        let tag = hmac_sm3(key, data);
        assert!(!hmac_sm3_verify(wrong_key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_verify_fails_with_tampered_data() {
        let key = b"sm3-hmac-key";
        let data = b"original sm3 data";
        let tampered_data = b"tampered sm3 data";

        let tag = hmac_sm3(key, data);
        assert!(!hmac_sm3_verify(key, tampered_data, &tag));
    }

    #[test]
    fn test_hmac_sm3_verify_fails_with_tampered_tag() {
        let key = b"sm3-hmac-key";
        let data = b"some sm3 data";

        let mut tag = hmac_sm3(key, data);
        // Flip one bit in the tag
        tag[15] ^= 0x80;
        assert!(!hmac_sm3_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_deterministic() {
        let key = b"deterministic-sm3-key";
        let data = b"deterministic-sm3-data";

        let tag1 = hmac_sm3(key, data);
        let tag2 = hmac_sm3(key, data);
        assert_eq!(tag1, tag2, "HMAC-SM3 must be deterministic");
    }

    #[test]
    fn test_hmac_sm3_different_keys_produce_different_tags() {
        let key1 = b"sm3-key-one";
        let key2 = b"sm3-key-two";
        let data = b"same data for sm3";

        let tag1 = hmac_sm3(key1, data);
        let tag2 = hmac_sm3(key2, data);
        assert_ne!(tag1, tag2);
    }

    #[test]
    fn test_hmac_sm3_different_data_produce_different_tags() {
        let key = b"same-sm3-key";
        let data1 = b"sm3 data one";
        let data2 = b"sm3 data two";

        let tag1 = hmac_sm3(key, data1);
        let tag2 = hmac_sm3(key, data2);
        assert_ne!(tag1, tag2);
    }

    #[test]
    fn test_hmac_sm3_empty_data() {
        let key = b"sm3-key-for-empty";
        let data = b"";

        let tag = hmac_sm3(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sm3_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_empty_key() {
        let key = b"";
        let data = b"sm3 data with empty key";

        let tag = hmac_sm3(key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sm3_verify(key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_long_key() {
        // Key longer than SM3 block size (64 bytes) — should be hashed to 32 bytes
        let key = vec![0xCDu8; 128];
        let data = b"sm3 data with long key";

        let tag = hmac_sm3(&key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sm3_verify(&key, data, &tag));
    }

    #[test]
    fn test_hmac_sm3_key_exactly_block_size() {
        // Key exactly 64 bytes — should be used as-is without hashing
        let key = vec![0x42u8; SM3_BLOCK_SIZE];
        let data = b"data with block-size key";

        let tag = hmac_sm3(&key, data);
        assert_eq!(tag.len(), 32);
        assert!(hmac_sm3_verify(&key, data, &tag));
    }

    // ─── Cross-mode Tests ───────────────────────────────────────────────────────

    #[test]
    fn test_hmac_sha256_and_sm3_produce_different_tags() {
        // Same key and data should produce different tags with different algorithms
        let key = b"cross-mode-key";
        let data = b"cross-mode-data";

        let sha256_tag = hmac_sha256(key, data);
        let sm3_tag = hmac_sm3(key, data);

        assert_ne!(sha256_tag, sm3_tag,
            "HMAC-SHA256 and HMAC-SM3 must produce different tags for same input");
    }

    // ─── Constant-time comparison Tests ─────────────────────────────────────────

    #[test]
    fn test_constant_time_eq_equal() {
        let a = [1u8, 2, 3, 4, 5];
        let b = [1u8, 2, 3, 4, 5];
        assert!(constant_time_eq(&a, &b));
    }

    #[test]
    fn test_constant_time_eq_not_equal() {
        let a = [1u8, 2, 3, 4, 5];
        let b = [1u8, 2, 3, 4, 6];
        assert!(!constant_time_eq(&a, &b));
    }

    #[test]
    fn test_constant_time_eq_different_lengths() {
        let a = [1u8, 2, 3];
        let b = [1u8, 2, 3, 4];
        assert!(!constant_time_eq(&a, &b));
    }

    #[test]
    fn test_constant_time_eq_empty() {
        let a: [u8; 0] = [];
        let b: [u8; 0] = [];
        assert!(constant_time_eq(&a, &b));
    }
}
