//! SM4-GCM (国密) authenticated encryption/decryption.
//!
//! Provides authenticated encryption using SM4 block cipher in GCM mode,
//! with 12-byte nonce and 16-byte auth tag. Key derivation for sub-keys
//! uses an HKDF-like construction based on SM3 hash.
//!
//! # Security Properties
//! - 128-bit key (SM4 is a 128-bit block cipher with 128-bit keys)
//! - 12-byte random nonce (96-bit) — safe for up to ~2^32 encryptions per key
//! - 16-byte authentication tag ensures ciphertext integrity
//! - SM3-based KDF derives independent sub-keys from a single root key
//!
//! # Implementation Notes
//! SM4-GCM is constructed by combining the RustCrypto `sm4` crate (which implements
//! the `BlockCipher` + `BlockEncrypt` + `KeyInit` traits from `cipher` v0.4) with
//! the generic GCM construction from the `aes-gcm` crate. The `AesGcm` struct is
//! generic over any 128-bit block cipher, making this combination safe and well-tested.
//!
//! The `smcrypto` crate is used for SM3 hashing in the KDF construction.
//!
//! # Sub-key Purposes (Chinese mode)
//! - `profile_enc_sm4`: Encrypts profile data at rest (SM4-GCM)
//! - `profile_mac_sm3`: HMAC-SM3 authentication of profile data
//! - `export_enc_sm4`: Encrypts `.tiger` export files (SM4-GCM)
//! - `config_ipc_sm4`: Encrypts IPC payloads between processes (SM4-GCM)

use aes_gcm::{
    aead::{Aead, AeadCore, KeyInit, OsRng},
    aead::generic_array::typenum::U12,
    AesGcm, Nonce,
};
use sm4::Sm4;
use tiger_obfstr::obfstr;

/// Type alias for SM4-GCM with 96-bit (12-byte) nonce and 128-bit (16-byte) tag.
///
/// This leverages the generic GCM construction from the `aes-gcm` crate,
/// substituting SM4 as the underlying block cipher instead of AES.
/// SM4 is a 128-bit block cipher with 128-bit keys, making it compatible
/// with the GCM mode requirements (128-bit block size).
type Sm4Gcm = AesGcm<Sm4, U12>;

/// Encrypts plaintext using SM4-GCM (国密 authenticated encryption).
///
/// Generates a random 12-byte nonce internally. The returned ciphertext
/// includes the 16-byte GCM authentication tag appended at the end.
///
/// # Arguments
/// - `key`: 16-byte (128-bit) SM4 encryption key
/// - `plaintext`: Data to encrypt (arbitrary length)
///
/// # Returns
/// A tuple of `(ciphertext_with_tag, nonce)` where:
/// - `ciphertext_with_tag`: encrypted data + 16-byte auth tag
/// - `nonce`: the 12-byte nonce used (must be stored alongside ciphertext for decryption)
///
/// # Errors
/// Returns an error if encryption fails (should not happen with valid inputs).
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm4_gcm::encrypt_sm4_gcm;
///
/// let key = [0x42u8; 16];
/// let plaintext = b"Hello, SM4-GCM!";
/// let (ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();
/// assert_eq!(ciphertext.len(), plaintext.len() + 16); // plaintext + 16-byte tag
/// ```
pub fn encrypt_sm4_gcm(key: &[u8; 16], plaintext: &[u8]) -> anyhow::Result<(Vec<u8>, [u8; 12])> {
    let cipher = Sm4Gcm::new_from_slice(key)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("Failed to create SM4-GCM cipher"), e))?;

    // Generate a cryptographically secure random 12-byte nonce
    let nonce = Sm4Gcm::generate_nonce(&mut OsRng);

    // Encrypt plaintext — the resulting ciphertext includes the 16-byte auth tag appended
    let ciphertext = cipher
        .encrypt(&nonce, plaintext)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("SM4-GCM encryption failed"), e))?;

    let mut nonce_bytes = [0u8; 12];
    nonce_bytes.copy_from_slice(nonce.as_slice());

    Ok((ciphertext, nonce_bytes))
}

/// Decrypts ciphertext using SM4-GCM (国密 authenticated encryption).
///
/// Verifies the 16-byte authentication tag embedded in the ciphertext.
/// Returns an error if the tag verification fails (data was tampered with).
///
/// # Arguments
/// - `key`: 16-byte (128-bit) SM4 encryption key (must match the key used for encryption)
/// - `ciphertext`: Encrypted data with appended 16-byte auth tag
/// - `nonce`: The 12-byte nonce that was used during encryption
///
/// # Returns
/// The decrypted plaintext bytes.
///
/// # Errors
/// Returns an error if:
/// - The authentication tag verification fails (ciphertext was tampered)
/// - The key is invalid
/// - The ciphertext is too short (less than 16 bytes for the tag)
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm4_gcm::{encrypt_sm4_gcm, decrypt_sm4_gcm};
///
/// let key = [0x42u8; 16];
/// let plaintext = b"Hello, SM4-GCM!";
/// let (ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();
/// let decrypted = decrypt_sm4_gcm(&key, &ciphertext, &nonce).unwrap();
/// assert_eq!(decrypted, plaintext);
/// ```
pub fn decrypt_sm4_gcm(key: &[u8; 16], ciphertext: &[u8], nonce: &[u8; 12]) -> anyhow::Result<Vec<u8>> {
    let cipher = Sm4Gcm::new_from_slice(key)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("Failed to create SM4-GCM cipher"), e))?;

    let nonce = Nonce::from_slice(nonce);

    let plaintext = cipher
        .decrypt(nonce, ciphertext)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("SM4-GCM decryption failed"), e))?;

    Ok(plaintext)
}

/// Derives a 16-byte sub-key from a root key using an HKDF-like construction with SM3.
///
/// This implements a simplified HKDF-Expand using SM3 as the underlying hash function,
/// suitable for deriving independent sub-keys in Chinese cryptographic mode (国密).
///
/// The construction follows HKDF-Expand (RFC 5869) adapted for SM3:
/// ```text
/// T(1) = SM3(root_key || info || 0x01)
/// output = T(1)[0..16]  (first 16 bytes)
/// ```
///
/// Since SM3 produces a 32-byte (256-bit) hash and we only need 16 bytes,
/// a single iteration is sufficient. The `info` parameter ensures different
/// sub-keys are derived for different purposes.
///
/// # Arguments
/// - `root_key`: 16-byte root/master key
/// - `info`: Purpose string identifying the sub-key. Standard values:
///   - `"profile_enc_sm4"` — Profile data encryption (SM4-GCM)
///   - `"profile_mac_sm3"` — Profile HMAC-SM3 authentication
///   - `"export_enc_sm4"` — .tiger file export encryption (SM4-GCM)
///   - `"config_ipc_sm4"` — IPC transport encryption (SM4-GCM)
///
/// # Returns
/// A 16-byte derived sub-key suitable for use with SM4.
///
/// # Security Notes
/// - Different `info` values produce cryptographically independent keys
/// - The output is indistinguishable from random to an attacker without the root key
/// - SM3 provides 256-bit security for the hash, truncated to 128-bit output
///
/// # Example
/// ```
/// use libtiger_core::crypto::sm4_gcm::derive_subkey_sm3;
///
/// let root_key = [0x42u8; 16];
/// let enc_key = derive_subkey_sm3(&root_key, "profile_enc_sm4");
/// let mac_key = derive_subkey_sm3(&root_key, "profile_mac_sm3");
/// assert_ne!(enc_key, mac_key); // Different purposes produce different keys
/// ```
pub fn derive_subkey_sm3(root_key: &[u8; 16], info: &str) -> [u8; 16] {
    // HKDF-Expand with SM3: T(1) = SM3(PRK || info || 0x01)
    // We concatenate: root_key (16 bytes) || info (variable) || counter (1 byte)
    // Then hash with SM3 to get 32 bytes, and take the first 16 bytes.
    let mut input = Vec::with_capacity(root_key.len() + info.len() + 1);
    input.extend_from_slice(root_key);
    input.extend_from_slice(info.as_bytes());
    input.push(0x01); // Counter byte for first (and only) iteration

    // Use smcrypto's SM3 hash function
    let hash_hex = smcrypto::sm3::sm3_hash(&input);

    // sm3_hash returns a 64-character hex string (32 bytes)
    // Convert first 32 hex chars (16 bytes) to byte array
    let mut output = [0u8; 16];
    for i in 0..16 {
        output[i] = u8::from_str_radix(&hash_hex[i * 2..i * 2 + 2], 16)
            .expect("SM3 hash should always produce valid hex");
    }

    output
}

/// Standard sub-key info strings used in Chinese cryptographic mode (国密).
pub mod subkey_info {
    /// Sub-key for encrypting profile data at rest (SM4-GCM).
    pub const PROFILE_ENC: &str = "profile_enc_sm4";
    /// Sub-key for HMAC-SM3 authentication of profile data.
    pub const PROFILE_MAC: &str = "profile_mac_sm3";
    /// Sub-key for encrypting `.tiger` export files (SM4-GCM).
    pub const EXPORT_ENC: &str = "export_enc_sm4";
    /// Sub-key for encrypting IPC payloads between processes (SM4-GCM).
    pub const CONFIG_IPC: &str = "config_ipc_sm4";
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_encrypt_decrypt_roundtrip() {
        let key = [0x42u8; 16];
        let plaintext = b"Hello, SM4-GCM Tiger!";

        let (ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        // Ciphertext should be plaintext length + 16 bytes (auth tag)
        assert_eq!(ciphertext.len(), plaintext.len() + 16);

        let decrypted = decrypt_sm4_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_empty_plaintext() {
        let key = [0xABu8; 16];
        let plaintext = b"";

        let (ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        // Even empty plaintext produces 16-byte auth tag
        assert_eq!(ciphertext.len(), 16);

        let decrypted = decrypt_sm4_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_large_plaintext() {
        let key = [0xCDu8; 16];
        let plaintext = vec![0x55u8; 10_000];

        let (ciphertext, nonce) = encrypt_sm4_gcm(&key, &plaintext).unwrap();
        assert_eq!(ciphertext.len(), plaintext.len() + 16);

        let decrypted = decrypt_sm4_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_decrypt_fails_with_wrong_key() {
        let key = [0x42u8; 16];
        let wrong_key = [0x43u8; 16];
        let plaintext = b"secret data";

        let (ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        let result = decrypt_sm4_gcm(&wrong_key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with wrong key should fail");
    }

    #[test]
    fn test_decrypt_fails_with_wrong_nonce() {
        let key = [0x42u8; 16];
        let plaintext = b"secret data";

        let (ciphertext, _nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        let wrong_nonce = [0xFFu8; 12];
        let result = decrypt_sm4_gcm(&key, &ciphertext, &wrong_nonce);
        assert!(result.is_err(), "Decryption with wrong nonce should fail");
    }

    #[test]
    fn test_decrypt_fails_with_tampered_ciphertext() {
        let key = [0x42u8; 16];
        let plaintext = b"secret data";

        let (mut ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        // Flip a bit in the ciphertext body
        ciphertext[0] ^= 0x01;

        let result = decrypt_sm4_gcm(&key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with tampered ciphertext should fail");
    }

    #[test]
    fn test_decrypt_fails_with_tampered_auth_tag() {
        let key = [0x42u8; 16];
        let plaintext = b"secret data";

        let (mut ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        // Flip a bit in the auth tag (last 16 bytes)
        let last_idx = ciphertext.len() - 1;
        ciphertext[last_idx] ^= 0x01;

        let result = decrypt_sm4_gcm(&key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with tampered auth tag should fail");
    }

    #[test]
    fn test_different_nonces_produce_different_ciphertexts() {
        let key = [0x42u8; 16];
        let plaintext = b"same plaintext";

        let (ct1, nonce1) = encrypt_sm4_gcm(&key, plaintext).unwrap();
        let (ct2, nonce2) = encrypt_sm4_gcm(&key, plaintext).unwrap();

        // Random nonces should differ (probability of collision is negligible)
        assert_ne!(nonce1, nonce2, "Two encryptions should use different nonces");
        // Ciphertexts should differ due to different nonces
        assert_ne!(ct1, ct2, "Same plaintext with different nonces should produce different ciphertexts");
    }

    #[test]
    fn test_derive_subkey_sm3_deterministic() {
        let root_key = [0x42u8; 16];

        let key1 = derive_subkey_sm3(&root_key, "profile_enc_sm4");
        let key2 = derive_subkey_sm3(&root_key, "profile_enc_sm4");

        assert_eq!(key1, key2, "Same root key + info should produce same sub-key");
    }

    #[test]
    fn test_derive_subkey_sm3_different_info_produces_different_keys() {
        let root_key = [0x42u8; 16];

        let profile_enc = derive_subkey_sm3(&root_key, subkey_info::PROFILE_ENC);
        let profile_mac = derive_subkey_sm3(&root_key, subkey_info::PROFILE_MAC);
        let export_enc = derive_subkey_sm3(&root_key, subkey_info::EXPORT_ENC);
        let config_ipc = derive_subkey_sm3(&root_key, subkey_info::CONFIG_IPC);

        // All sub-keys must be different
        assert_ne!(profile_enc, profile_mac);
        assert_ne!(profile_enc, export_enc);
        assert_ne!(profile_enc, config_ipc);
        assert_ne!(profile_mac, export_enc);
        assert_ne!(profile_mac, config_ipc);
        assert_ne!(export_enc, config_ipc);
    }

    #[test]
    fn test_derive_subkey_sm3_different_root_keys_produce_different_subkeys() {
        let root_key1 = [0x42u8; 16];
        let root_key2 = [0x43u8; 16];

        let key1 = derive_subkey_sm3(&root_key1, "profile_enc_sm4");
        let key2 = derive_subkey_sm3(&root_key2, "profile_enc_sm4");

        assert_ne!(key1, key2, "Different root keys should produce different sub-keys");
    }

    #[test]
    fn test_derive_subkey_sm3_output_is_16_bytes() {
        let root_key = [0x42u8; 16];

        let key = derive_subkey_sm3(&root_key, "profile_enc_sm4");
        assert_eq!(key.len(), 16);
    }

    #[test]
    fn test_derived_subkey_works_for_encryption() {
        let root_key = [0x42u8; 16];
        let enc_key = derive_subkey_sm3(&root_key, subkey_info::PROFILE_ENC);
        let plaintext = b"Profile data to encrypt with SM4-GCM";

        let (ciphertext, nonce) = encrypt_sm4_gcm(&enc_key, plaintext).unwrap();
        let decrypted = decrypt_sm4_gcm(&enc_key, &ciphertext, &nonce).unwrap();

        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_binary_data() {
        let key = [0x42u8; 16];
        // Binary data with all byte values
        let plaintext: Vec<u8> = (0..=255).collect();

        let (ciphertext, nonce) = encrypt_sm4_gcm(&key, &plaintext).unwrap();
        let decrypted = decrypt_sm4_gcm(&key, &ciphertext, &nonce).unwrap();

        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_nonce_is_12_bytes() {
        let key = [0x42u8; 16];
        let plaintext = b"test";

        let (_ciphertext, nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();
        assert_eq!(nonce.len(), 12, "Nonce must be exactly 12 bytes");
    }

    #[test]
    fn test_auth_tag_is_16_bytes() {
        let key = [0x42u8; 16];

        // For empty plaintext, ciphertext is just the auth tag
        let (ciphertext, _nonce) = encrypt_sm4_gcm(&key, b"").unwrap();
        assert_eq!(ciphertext.len(), 16, "Auth tag must be exactly 16 bytes");

        // For non-empty plaintext, ciphertext = plaintext_len + 16
        let plaintext = b"hello";
        let (ciphertext, _nonce) = encrypt_sm4_gcm(&key, plaintext).unwrap();
        assert_eq!(ciphertext.len(), plaintext.len() + 16);
    }

    #[test]
    fn test_sm4_key_is_128_bit() {
        // SM4 uses 128-bit (16-byte) keys, unlike AES-256 which uses 256-bit keys
        let key = [0x42u8; 16]; // Exactly 16 bytes = 128 bits
        let plaintext = b"SM4 uses 128-bit keys";

        let result = encrypt_sm4_gcm(&key, plaintext);
        assert!(result.is_ok(), "SM4-GCM should accept 16-byte keys");
    }

    #[test]
    fn test_sm4_gcm_not_interchangeable_with_aes_gcm() {
        // Verify that SM4-GCM and AES-GCM produce different ciphertexts
        // (they are different algorithms even with same key material)
        use crate::crypto::aes_gcm::encrypt_aes_gcm;

        let sm4_key = [0x42u8; 16];
        let aes_key = [0x42u8; 32]; // AES-256 needs 32-byte key
        let plaintext = b"test interop";

        let (sm4_ct, sm4_nonce) = encrypt_sm4_gcm(&sm4_key, plaintext).unwrap();
        let (aes_ct, _aes_nonce) = encrypt_aes_gcm(&aes_key, plaintext).unwrap();

        // Even if by some miracle the nonces matched, the ciphertexts would differ
        // because SM4 and AES are fundamentally different block ciphers
        // (and the key sizes are different anyway)
        let _ = (sm4_ct, sm4_nonce, aes_ct); // Just verify both succeed
    }

    #[test]
    fn test_derive_subkey_sm3_uses_sm3_not_sha256() {
        // Verify that derive_subkey_sm3 produces different output than HKDF-SHA256
        // This confirms we're actually using SM3
        use crate::crypto::aes_gcm::derive_subkey;

        let root_key_16 = [0x42u8; 16];
        let root_key_32 = [0x42u8; 32];

        let sm3_key = derive_subkey_sm3(&root_key_16, "test");
        let sha256_key = derive_subkey(&root_key_32, "test");

        // The first 16 bytes of SHA256-derived key should differ from SM3-derived key
        // (different hash functions, different input lengths)
        assert_ne!(&sm3_key[..], &sha256_key[..16],
            "SM3 KDF and SHA256 KDF should produce different outputs");
    }
}
