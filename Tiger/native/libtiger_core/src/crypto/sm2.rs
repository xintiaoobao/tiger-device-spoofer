//! SM2 digital signature (国密).
//!
//! Provides sign/verify operations using the Chinese national standard SM2
//! elliptic curve algorithm (GB/T 32918-2016). SM2 is used in Chinese
//! cryptographic mode for digital signatures, replacing Ed25519 from
//! international mode.
//!
//! # Key Formats
//! - **Private key**: 32 bytes (256-bit scalar on the SM2 curve)
//! - **Public key**: 64 bytes (uncompressed point without the "04" prefix,
//!   i.e., 32 bytes X-coordinate + 32 bytes Y-coordinate)
//!
//! # Security Properties
//! - 256-bit elliptic curve (equivalent security to ~128-bit symmetric)
//! - Deterministic signature generation (per SM2 standard with random k)
//! - Signature includes message hash with signer ID (default: "1234567812345678")
//!
//! # Implementation Notes
//! This module wraps the `smcrypto` crate which uses hex-encoded strings
//! internally. We provide a byte-oriented API for consistency with the rest
//! of the crypto module.

use anyhow::{anyhow, Result};
use smcrypto::sm2;

/// Sign a message with an SM2 private key.
///
/// Computes an SM2 digital signature over the given message using the
/// provided 32-byte private key. The signature includes the standard
/// SM2 Z-value computation with default signer ID.
///
/// # Arguments
/// - `private_key`: 32-byte SM2 private key (scalar)
/// - `message`: Message bytes to sign (arbitrary length)
///
/// # Returns
/// The signature as a variable-length byte vector (DER-encoded or raw,
/// depending on the underlying implementation — typically 64 bytes for
/// raw r||s format, or variable for DER).
///
/// # Errors
/// Returns an error if:
/// - The private key is not a valid SM2 scalar
/// - Signature computation fails
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm2::{sm2_sign, sm2_verify, sm2_generate_keypair};
///
/// let (private_key, public_key) = sm2_generate_keypair();
/// let message = b"Hello, SM2!";
/// let signature = sm2_sign(
///     private_key.as_slice().try_into().unwrap(),
///     message,
/// ).unwrap();
/// ```
pub fn sm2_sign(private_key: &[u8; 32], message: &[u8]) -> Result<Vec<u8>> {
    // Convert 32-byte private key to hex string for smcrypto API
    let sk_hex = hex_encode(private_key);

    // Validate the private key
    if !sm2::privkey_valid(&sk_hex) {
        return Err(anyhow!("Invalid SM2 private key"));
    }

    // Create signing context and sign the message
    let sign_ctx = sm2::Sign::new(&sk_hex);
    let signature_hex = sign_ctx.sign(message);

    // Convert hex signature to bytes
    hex_decode(&signature_hex)
        .map_err(|e| anyhow!("Failed to decode SM2 signature hex: {}", e))
}

/// Verify an SM2 signature over a message.
///
/// Verifies that the given signature was produced by the holder of the
/// private key corresponding to the provided 64-byte public key.
///
/// # Arguments
/// - `public_key`: 64-byte SM2 public key (uncompressed point without "04" prefix)
/// - `message`: The original message that was signed
/// - `signature`: The signature bytes to verify
///
/// # Returns
/// `true` if the signature is valid, `false` otherwise.
///
/// # Errors
/// Returns an error if:
/// - The public key format is invalid
/// - The signature format is invalid
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm2::{sm2_sign, sm2_verify, sm2_generate_keypair};
///
/// let (private_key, public_key) = sm2_generate_keypair();
/// let message = b"Hello, SM2!";
/// let signature = sm2_sign(
///     private_key.as_slice().try_into().unwrap(),
///     message,
/// ).unwrap();
/// let valid = sm2_verify(
///     public_key.as_slice().try_into().unwrap(),
///     message,
///     &signature,
/// ).unwrap();
/// assert!(valid);
/// ```
pub fn sm2_verify(public_key: &[u8; 64], message: &[u8], signature: &[u8]) -> Result<bool> {
    // Convert 64-byte public key to hex string (without "04" prefix)
    let pk_hex = hex_encode(public_key);

    // Validate the public key
    if !sm2::pubkey_valid(&pk_hex) {
        return Err(anyhow!("Invalid SM2 public key"));
    }

    // Convert signature bytes to hex string
    let sig_hex = hex_encode(signature);

    // Create verification context and verify
    let verify_ctx = sm2::Verify::new(&pk_hex);
    Ok(verify_ctx.verify(message, &sig_hex))
}

/// Generate a new SM2 key pair.
///
/// Generates a cryptographically secure random SM2 key pair suitable for
/// digital signatures and key exchange.
///
/// # Returns
/// A tuple of `(private_key, public_key)` where:
/// - `private_key`: 32-byte Vec (256-bit scalar)
/// - `public_key`: 64-byte Vec (uncompressed point without "04" prefix)
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm2::sm2_generate_keypair;
///
/// let (sk, pk) = sm2_generate_keypair();
/// assert_eq!(sk.len(), 32);
/// assert_eq!(pk.len(), 64);
/// ```
pub fn sm2_generate_keypair() -> (Vec<u8>, Vec<u8>) {
    let (sk_hex, pk_hex) = sm2::gen_keypair();

    // Convert hex strings to byte vectors
    let sk_bytes = hex_decode(&sk_hex)
        .expect("smcrypto gen_keypair should produce valid hex private key");
    let pk_bytes = hex_decode(&pk_hex)
        .expect("smcrypto gen_keypair should produce valid hex public key");

    (sk_bytes, pk_bytes)
}

/// Encode a byte slice as a lowercase hex string.
fn hex_encode(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

/// Decode a hex string into bytes.
fn hex_decode(hex: &str) -> Result<Vec<u8>> {
    if hex.len() % 2 != 0 {
        return Err(anyhow!("Hex string has odd length: {}", hex.len()));
    }

    (0..hex.len())
        .step_by(2)
        .map(|i| {
            u8::from_str_radix(&hex[i..i + 2], 16)
                .map_err(|e| anyhow!("Invalid hex character at position {}: {}", i, e))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sign_and_verify_roundtrip() {
        let (sk, pk) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk_arr: &[u8; 64] = pk.as_slice().try_into().unwrap();

        let message = b"Hello, SM2 signature roundtrip!";
        let signature = sm2_sign(sk_arr, message).unwrap();

        let valid = sm2_verify(pk_arr, message, &signature).unwrap();
        assert!(valid, "Signature should verify with correct key and message");
    }

    #[test]
    fn test_verify_fails_with_wrong_key() {
        let (sk, _pk) = sm2_generate_keypair();
        let (_sk2, pk2) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk2_arr: &[u8; 64] = pk2.as_slice().try_into().unwrap();

        let message = b"signed with key 1";
        let signature = sm2_sign(sk_arr, message).unwrap();

        // Verify with a different public key should fail
        let valid = sm2_verify(pk2_arr, message, &signature).unwrap();
        assert!(!valid, "Signature should NOT verify with wrong public key");
    }

    #[test]
    fn test_verify_fails_with_tampered_message() {
        let (sk, pk) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk_arr: &[u8; 64] = pk.as_slice().try_into().unwrap();

        let message = b"original message";
        let signature = sm2_sign(sk_arr, message).unwrap();

        // Verify with a different message should fail
        let tampered_message = b"tampered message";
        let valid = sm2_verify(pk_arr, tampered_message, &signature).unwrap();
        assert!(!valid, "Signature should NOT verify with tampered message");
    }

    #[test]
    fn test_generate_keypair_produces_correct_lengths() {
        let (sk, pk) = sm2_generate_keypair();
        assert_eq!(sk.len(), 32, "Private key must be 32 bytes");
        assert_eq!(pk.len(), 64, "Public key must be 64 bytes (uncompressed without 04 prefix)");
    }

    #[test]
    fn test_generate_keypair_produces_unique_keys() {
        let (sk1, pk1) = sm2_generate_keypair();
        let (sk2, pk2) = sm2_generate_keypair();

        assert_ne!(sk1, sk2, "Two generated private keys should differ");
        assert_ne!(pk1, pk2, "Two generated public keys should differ");
    }

    #[test]
    fn test_sign_empty_message() {
        let (sk, pk) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk_arr: &[u8; 64] = pk.as_slice().try_into().unwrap();

        let message = b"";
        let signature = sm2_sign(sk_arr, message).unwrap();

        let valid = sm2_verify(pk_arr, message, &signature).unwrap();
        assert!(valid, "Signature of empty message should verify");
    }

    #[test]
    fn test_sign_large_message() {
        let (sk, pk) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk_arr: &[u8; 64] = pk.as_slice().try_into().unwrap();

        // 10KB message
        let message = vec![0xABu8; 10_000];
        let signature = sm2_sign(sk_arr, &message).unwrap();

        let valid = sm2_verify(pk_arr, &message, &signature).unwrap();
        assert!(valid, "Signature of large message should verify");
    }

    #[test]
    fn test_sign_with_invalid_private_key_fails() {
        // All zeros is not a valid SM2 private key
        let invalid_sk = [0u8; 32];
        let message = b"test";

        let result = sm2_sign(&invalid_sk, message);
        assert!(result.is_err(), "Signing with invalid private key should fail");
    }

    #[test]
    fn test_verify_with_tampered_signature() {
        let (sk, pk) = sm2_generate_keypair();
        let sk_arr: &[u8; 32] = sk.as_slice().try_into().unwrap();
        let pk_arr: &[u8; 64] = pk.as_slice().try_into().unwrap();

        let message = b"test message";
        let mut signature = sm2_sign(sk_arr, message).unwrap();

        // Tamper with the signature
        if !signature.is_empty() {
            signature[0] ^= 0xFF;
        }

        let valid = sm2_verify(pk_arr, message, &signature).unwrap();
        assert!(!valid, "Tampered signature should not verify");
    }

    #[test]
    fn test_hex_encode_decode_roundtrip() {
        let data = [0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF];
        let hex = hex_encode(&data);
        assert_eq!(hex, "0123456789abcdef");

        let decoded = hex_decode(&hex).unwrap();
        assert_eq!(decoded, data);
    }

    #[test]
    fn test_hex_decode_invalid() {
        // Odd length
        assert!(hex_decode("abc").is_err());
        // Invalid characters
        assert!(hex_decode("zz").is_err());
    }
}
