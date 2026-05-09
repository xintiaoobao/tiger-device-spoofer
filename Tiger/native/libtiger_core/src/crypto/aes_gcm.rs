//! AES-256-GCM encryption/decryption.
//!
//! Provides authenticated encryption with 12-byte nonce and 16-byte auth tag.
//! Key derivation for sub-keys uses HKDF-SHA256.
//!
//! # Security Properties
//! - 256-bit key provides 128-bit security level
//! - 12-byte random nonce (96-bit) — safe for up to ~2^32 encryptions per key
//! - 16-byte authentication tag ensures ciphertext integrity
//! - HKDF-SHA256 derives independent sub-keys from a single root key
//!
//! # Sub-key Purposes
//! - `profile_enc`: Encrypts profile data at rest
//! - `profile_mac`: HMAC authentication of profile data
//! - `export_enc`: Encrypts `.tiger` export files
//! - `config_ipc`: Encrypts IPC payloads between processes

use aes_gcm::{
    aead::{Aead, KeyInit, OsRng},
    Aes256Gcm, AeadCore, Nonce,
};
use hkdf::Hkdf;
use sha2::Sha256;
use tiger_obfstr::obfstr;

/// Encrypts plaintext using AES-256-GCM.
///
/// Generates a random 12-byte nonce internally. The returned ciphertext
/// includes the 16-byte GCM authentication tag appended at the end.
///
/// # Arguments
/// - `key`: 32-byte (256-bit) encryption key
/// - `plaintext`: Data to encrypt (arbitrary length)
///
/// # Returns
/// A tuple of `(ciphertext_with_tag, nonce)` where:
/// - `ciphertext_with_tag`: encrypted data + 16-byte auth tag
/// - `nonce`: the 12-byte nonce used (must be stored alongside ciphertext for decryption)
///
/// # Errors
/// Returns an error if encryption fails (should not happen with valid inputs).
pub fn encrypt_aes_gcm(key: &[u8; 32], plaintext: &[u8]) -> anyhow::Result<(Vec<u8>, [u8; 12])> {
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("Failed to create AES-256-GCM cipher"), e))?;

    // Generate a cryptographically secure random 12-byte nonce
    let nonce = Aes256Gcm::generate_nonce(&mut OsRng);

    // Encrypt plaintext — the resulting ciphertext includes the 16-byte auth tag appended
    let ciphertext = cipher
        .encrypt(&nonce, plaintext)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("AES-256-GCM encryption failed"), e))?;

    let mut nonce_bytes = [0u8; 12];
    nonce_bytes.copy_from_slice(nonce.as_slice());

    Ok((ciphertext, nonce_bytes))
}

/// Decrypts ciphertext using AES-256-GCM.
///
/// Verifies the 16-byte authentication tag embedded in the ciphertext.
/// Returns an error if the tag verification fails (data was tampered with).
///
/// # Arguments
/// - `key`: 32-byte (256-bit) encryption key (must match the key used for encryption)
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
pub fn decrypt_aes_gcm(key: &[u8; 32], ciphertext: &[u8], nonce: &[u8; 12]) -> anyhow::Result<Vec<u8>> {
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("Failed to create AES-256-GCM cipher"), e))?;

    let nonce = Nonce::from_slice(nonce);

    let plaintext = cipher
        .decrypt(nonce, ciphertext)
        .map_err(|e| anyhow::anyhow!("{}: {}", &*obfstr!("AES-256-GCM decryption failed"), e))?;

    Ok(plaintext)
}

/// Derives a 32-byte sub-key from a root key using HKDF-SHA256.
///
/// Uses HKDF (RFC 5869) with SHA-256 as the underlying hash function.
/// The `info` parameter determines the purpose of the derived key, ensuring
/// that different sub-keys are cryptographically independent even when derived
/// from the same root key.
///
/// # Arguments
/// - `root_key`: 32-byte root/master key
/// - `info`: Purpose string identifying the sub-key. Standard values:
///   - `"profile_enc"` — Profile data encryption
///   - `"profile_mac"` — Profile HMAC authentication
///   - `"export_enc"` — .tiger file export encryption
///   - `"config_ipc"` — IPC transport encryption
///
/// # Returns
/// A 32-byte derived sub-key.
///
/// # Security Notes
/// - Empty salt is used (HKDF handles this by using a zero-filled salt internally)
/// - Different `info` values produce cryptographically independent keys
/// - The output is indistinguishable from random to an attacker without the root key
pub fn derive_subkey(root_key: &[u8; 32], info: &str) -> [u8; 32] {
    // HKDF with empty salt — per RFC 5869, this uses a zero-filled salt of HashLen bytes
    let hk = Hkdf::<Sha256>::new(None, root_key);

    let mut output = [0u8; 32];
    // expand() with info as the context/purpose identifier
    hk.expand(info.as_bytes(), &mut output)
        .expect("HKDF-SHA256 expand should never fail for 32-byte output");

    output
}

/// Standard sub-key info strings used throughout the Tiger system.
pub mod subkey_info {
    /// Sub-key for encrypting profile data at rest.
    pub const PROFILE_ENC: &str = "profile_enc";
    /// Sub-key for HMAC authentication of profile data.
    pub const PROFILE_MAC: &str = "profile_mac";
    /// Sub-key for encrypting `.tiger` export files.
    pub const EXPORT_ENC: &str = "export_enc";
    /// Sub-key for encrypting IPC payloads between processes.
    pub const CONFIG_IPC: &str = "config_ipc";
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_encrypt_decrypt_roundtrip() {
        let key = [0x42u8; 32];
        let plaintext = b"Hello, Tiger Device Spoofer!";

        let (ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        // Ciphertext should be plaintext length + 16 bytes (auth tag)
        assert_eq!(ciphertext.len(), plaintext.len() + 16);

        let decrypted = decrypt_aes_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_empty_plaintext() {
        let key = [0xABu8; 32];
        let plaintext = b"";

        let (ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        // Even empty plaintext produces 16-byte auth tag
        assert_eq!(ciphertext.len(), 16);

        let decrypted = decrypt_aes_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_large_plaintext() {
        let key = [0xCDu8; 32];
        let plaintext = vec![0x55u8; 10_000];

        let (ciphertext, nonce) = encrypt_aes_gcm(&key, &plaintext).unwrap();
        assert_eq!(ciphertext.len(), plaintext.len() + 16);

        let decrypted = decrypt_aes_gcm(&key, &ciphertext, &nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_decrypt_fails_with_wrong_key() {
        let key = [0x42u8; 32];
        let wrong_key = [0x43u8; 32];
        let plaintext = b"secret data";

        let (ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        let result = decrypt_aes_gcm(&wrong_key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with wrong key should fail");
    }

    #[test]
    fn test_decrypt_fails_with_wrong_nonce() {
        let key = [0x42u8; 32];
        let plaintext = b"secret data";

        let (ciphertext, _nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        let wrong_nonce = [0xFFu8; 12];
        let result = decrypt_aes_gcm(&key, &ciphertext, &wrong_nonce);
        assert!(result.is_err(), "Decryption with wrong nonce should fail");
    }

    #[test]
    fn test_decrypt_fails_with_tampered_ciphertext() {
        let key = [0x42u8; 32];
        let plaintext = b"secret data";

        let (mut ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        // Flip a bit in the ciphertext
        ciphertext[0] ^= 0x01;

        let result = decrypt_aes_gcm(&key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with tampered ciphertext should fail");
    }

    #[test]
    fn test_decrypt_fails_with_tampered_auth_tag() {
        let key = [0x42u8; 32];
        let plaintext = b"secret data";

        let (mut ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();

        // Flip a bit in the auth tag (last 16 bytes)
        let last_idx = ciphertext.len() - 1;
        ciphertext[last_idx] ^= 0x01;

        let result = decrypt_aes_gcm(&key, &ciphertext, &nonce);
        assert!(result.is_err(), "Decryption with tampered auth tag should fail");
    }

    #[test]
    fn test_different_nonces_produce_different_ciphertexts() {
        let key = [0x42u8; 32];
        let plaintext = b"same plaintext";

        let (ct1, nonce1) = encrypt_aes_gcm(&key, plaintext).unwrap();
        let (ct2, nonce2) = encrypt_aes_gcm(&key, plaintext).unwrap();

        // Random nonces should differ (probability of collision is negligible)
        assert_ne!(nonce1, nonce2, "Two encryptions should use different nonces");
        // Ciphertexts should differ due to different nonces
        assert_ne!(ct1, ct2, "Same plaintext with different nonces should produce different ciphertexts");
    }

    #[test]
    fn test_derive_subkey_deterministic() {
        let root_key = [0x42u8; 32];

        let key1 = derive_subkey(&root_key, "profile_enc");
        let key2 = derive_subkey(&root_key, "profile_enc");

        assert_eq!(key1, key2, "Same root key + info should produce same sub-key");
    }

    #[test]
    fn test_derive_subkey_different_info_produces_different_keys() {
        let root_key = [0x42u8; 32];

        let profile_enc = derive_subkey(&root_key, subkey_info::PROFILE_ENC);
        let profile_mac = derive_subkey(&root_key, subkey_info::PROFILE_MAC);
        let export_enc = derive_subkey(&root_key, subkey_info::EXPORT_ENC);
        let config_ipc = derive_subkey(&root_key, subkey_info::CONFIG_IPC);

        // All sub-keys must be different
        assert_ne!(profile_enc, profile_mac);
        assert_ne!(profile_enc, export_enc);
        assert_ne!(profile_enc, config_ipc);
        assert_ne!(profile_mac, export_enc);
        assert_ne!(profile_mac, config_ipc);
        assert_ne!(export_enc, config_ipc);
    }

    #[test]
    fn test_derive_subkey_different_root_keys_produce_different_subkeys() {
        let root_key1 = [0x42u8; 32];
        let root_key2 = [0x43u8; 32];

        let key1 = derive_subkey(&root_key1, "profile_enc");
        let key2 = derive_subkey(&root_key2, "profile_enc");

        assert_ne!(key1, key2, "Different root keys should produce different sub-keys");
    }

    #[test]
    fn test_derive_subkey_output_is_32_bytes() {
        let root_key = [0x42u8; 32];

        let key = derive_subkey(&root_key, "profile_enc");
        assert_eq!(key.len(), 32);
    }

    #[test]
    fn test_derived_subkey_works_for_encryption() {
        let root_key = [0x42u8; 32];
        let enc_key = derive_subkey(&root_key, subkey_info::PROFILE_ENC);
        let plaintext = b"Profile data to encrypt";

        let (ciphertext, nonce) = encrypt_aes_gcm(&enc_key, plaintext).unwrap();
        let decrypted = decrypt_aes_gcm(&enc_key, &ciphertext, &nonce).unwrap();

        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_binary_data() {
        let key = [0x42u8; 32];
        // Binary data with all byte values
        let plaintext: Vec<u8> = (0..=255).collect();

        let (ciphertext, nonce) = encrypt_aes_gcm(&key, &plaintext).unwrap();
        let decrypted = decrypt_aes_gcm(&key, &ciphertext, &nonce).unwrap();

        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_nonce_is_12_bytes() {
        let key = [0x42u8; 32];
        let plaintext = b"test";

        let (_ciphertext, nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();
        assert_eq!(nonce.len(), 12, "Nonce must be exactly 12 bytes");
    }

    #[test]
    fn test_auth_tag_is_16_bytes() {
        let key = [0x42u8; 32];

        // For empty plaintext, ciphertext is just the auth tag
        let (ciphertext, _nonce) = encrypt_aes_gcm(&key, b"").unwrap();
        assert_eq!(ciphertext.len(), 16, "Auth tag must be exactly 16 bytes");

        // For non-empty plaintext, ciphertext = plaintext_len + 16
        let plaintext = b"hello";
        let (ciphertext, _nonce) = encrypt_aes_gcm(&key, plaintext).unwrap();
        assert_eq!(ciphertext.len(), plaintext.len() + 16);
    }
}
