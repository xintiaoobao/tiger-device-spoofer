//! CryptoEngine facade with dual-mode switching.
//!
//! Provides a unified `CryptoEngineImpl` struct that dispatches all cryptographic
//! operations to the correct algorithm based on the configured `CryptoMode`:
//! - **International**: AES-256-GCM + HMAC-SHA256 + HKDF-SHA256 + Ed25519
//! - **Chinese (国密)**: SM4-GCM + HMAC-SM3 + KDF-SM3 + SM2
//!
//! Also implements the `.tiger` file format for encrypted profile export/import.
//!
//! # .tiger File Format
//! ```text
//! Offset  Size    Field
//! 0       4       Magic: "TIGR" (ASCII)
//! 4       2       Version: u16 (little-endian), currently 1
//! 6       2       Flags: u16 (little-endian), bit 0 = SM4 mode
//! 8       32      Salt: random salt for key derivation
//! 40      12      Nonce: GCM nonce
//! 52      var     Ciphertext: encrypted profile JSON (includes GCM auth tag)
//! -32     32      HMAC: HMAC over all preceding bytes (offset 0 to end of ciphertext)
//! ```
//!
//! # Security Properties
//! - Hardware-bound root key ensures profiles cannot be decrypted on other devices
//! - HMAC covers the entire file (magic + version + flags + salt + nonce + ciphertext)
//! - GCM auth tag provides ciphertext integrity; HMAC provides file-level integrity
//! - Random salt per export prevents key reuse across exports

use anyhow::{anyhow, bail, Result};
use rand::RngCore;

use super::aes_gcm::{decrypt_aes_gcm, encrypt_aes_gcm};
use super::argon2_kdf::{derive_key_argon2id, Argon2Config};
use super::hmac_impl::{hmac_sha256, hmac_sha256_verify, hmac_sm3, hmac_sm3_verify};
use super::key_hierarchy::{derive_full_key_set, derive_subkey, DerivedKeySet, KeyDerivationMode};
use super::sm4_gcm::{decrypt_sm4_gcm, encrypt_sm4_gcm};
use super::{CryptoEngine, CryptoMode, EncryptResult, SignResult};
use tiger_obfstr::obfstr;

/// .tiger file magic bytes.
const TIGER_MAGIC: &[u8; 4] = b"TIGR";

/// Current .tiger file format version.
const TIGER_VERSION: u16 = 1;

/// Flag bit indicating SM4/Chinese mode.
const FLAG_SM4_MODE: u16 = 0x0001;

/// Minimum .tiger file size: magic(4) + version(2) + flags(2) + salt(32) + nonce(12) + tag(16) + hmac(32) = 100
const TIGER_MIN_FILE_SIZE: usize = 4 + 2 + 2 + 32 + 12 + 16 + 32;

/// Header size before ciphertext: magic(4) + version(2) + flags(2) + salt(32) + nonce(12) = 52
const TIGER_HEADER_SIZE: usize = 4 + 2 + 2 + 32 + 12;

/// HMAC size at the end of the file.
const TIGER_HMAC_SIZE: usize = 32;

/// Concrete implementation of the `CryptoEngine` trait.
///
/// Holds the current cryptographic mode and a 32-byte root key derived from
/// device hardware. All sub-keys are derived on-demand from this root key
/// using the appropriate KDF for the current mode.
///
/// # Example
/// ```
/// use libtiger_core::crypto::engine::CryptoEngineImpl;
/// use libtiger_core::crypto::CryptoMode;
///
/// let hardware_key = [0x42u8; 32]; // In production, derived from device hardware
/// let engine = CryptoEngineImpl::new(CryptoMode::International, hardware_key);
///
/// let plaintext = b"Profile data";
/// let result = engine.encrypt(&[0xAA; 32], plaintext).unwrap();
/// let decrypted = engine.decrypt(&[0xAA; 32], &result.ciphertext, &result.nonce).unwrap();
/// assert_eq!(decrypted, plaintext);
/// ```
pub struct CryptoEngineImpl {
    /// Current cryptographic mode (International or Chinese).
    mode: CryptoMode,
    /// Hardware-bound 32-byte root key.
    root_key: [u8; 32],
}

impl CryptoEngineImpl {
    /// Create a new CryptoEngine with the specified mode and hardware-bound root key.
    ///
    /// # Arguments
    /// - `mode`: Initial cryptographic mode (International or Chinese)
    /// - `hardware_key`: 32-byte root key derived from device hardware
    ///   (typically via `argon2_kdf::derive_root_key`)
    ///
    /// # Returns
    /// A new `CryptoEngineImpl` instance ready for cryptographic operations.
    pub fn new(mode: CryptoMode, hardware_key: [u8; 32]) -> Self {
        Self {
            mode,
            root_key: hardware_key,
        }
    }

    /// Get the derived key set for the current mode.
    ///
    /// Derives all purpose-specific sub-keys from the root key using the
    /// appropriate KDF for the current mode.
    pub fn key_set(&self) -> DerivedKeySet {
        let kdf_mode = match self.mode {
            CryptoMode::International => KeyDerivationMode::International,
            CryptoMode::Chinese => KeyDerivationMode::Chinese,
        };
        derive_full_key_set(&self.root_key, kdf_mode)
    }

    /// Get the root key reference (for advanced use cases).
    pub fn root_key(&self) -> &[u8; 32] {
        &self.root_key
    }

    /// Export a profile JSON to the encrypted `.tiger` file format.
    ///
    /// The .tiger file format provides:
    /// - Authenticated encryption (AES-256-GCM or SM4-GCM)
    /// - File-level integrity (HMAC-SHA256 or HMAC-SM3)
    /// - Mode identification (flags field)
    /// - Key derivation salt (unique per export)
    ///
    /// # Arguments
    /// - `profile_json`: The profile data as JSON bytes to encrypt
    ///
    /// # Returns
    /// The complete `.tiger` file as a byte vector.
    ///
    /// # Errors
    /// Returns an error if encryption fails.
    pub fn export_to_tiger_file(&self, profile_json: &[u8]) -> Result<Vec<u8>> {
        let key_set = self.key_set();

        // Generate random salt for this export
        let mut salt = [0u8; 32];
        rand::thread_rng().fill_bytes(&mut salt);

        // Derive export-specific encryption key from export_enc key + salt
        let kdf_mode = match self.mode {
            CryptoMode::International => KeyDerivationMode::International,
            CryptoMode::Chinese => KeyDerivationMode::Chinese,
        };
        let export_key = derive_subkey(
            &key_set.export_enc,
            &format!("{}{}", &*obfstr!("tiger_export_"), hex_encode_short(&salt[..8])),
            kdf_mode,
        );

        // Encrypt the profile JSON
        let (ciphertext, nonce) = match self.mode {
            CryptoMode::International => {
                encrypt_aes_gcm(&export_key, profile_json)?
            }
            CryptoMode::Chinese => {
                // For SM4, use first 16 bytes of the 32-byte derived key
                let mut sm4_key = [0u8; 16];
                sm4_key.copy_from_slice(&export_key[..16]);
                encrypt_sm4_gcm(&sm4_key, profile_json)?
            }
        };

        // Build flags
        let flags: u16 = match self.mode {
            CryptoMode::International => 0,
            CryptoMode::Chinese => FLAG_SM4_MODE,
        };

        // Assemble the file (without HMAC)
        let mut file_data = Vec::with_capacity(TIGER_HEADER_SIZE + ciphertext.len() + TIGER_HMAC_SIZE);

        // Magic
        file_data.extend_from_slice(TIGER_MAGIC);
        // Version (little-endian)
        file_data.extend_from_slice(&TIGER_VERSION.to_le_bytes());
        // Flags (little-endian)
        file_data.extend_from_slice(&flags.to_le_bytes());
        // Salt
        file_data.extend_from_slice(&salt);
        // Nonce
        file_data.extend_from_slice(&nonce);
        // Ciphertext (includes GCM auth tag)
        file_data.extend_from_slice(&ciphertext);

        // Compute HMAC over all preceding bytes
        let hmac_tag = match self.mode {
            CryptoMode::International => hmac_sha256(&key_set.profile_mac, &file_data),
            CryptoMode::Chinese => hmac_sm3(&key_set.profile_mac, &file_data),
        };

        // Append HMAC
        file_data.extend_from_slice(&hmac_tag);

        Ok(file_data)
    }

    /// Import and decrypt a `.tiger` file.
    ///
    /// Validates the file format, verifies the HMAC integrity, and decrypts
    /// the profile JSON payload.
    ///
    /// # Arguments
    /// - `file_bytes`: The complete `.tiger` file bytes
    ///
    /// # Returns
    /// The decrypted profile JSON bytes.
    ///
    /// # Errors
    /// Returns an error if:
    /// - The file is too small or has invalid magic
    /// - The version is unsupported
    /// - The HMAC verification fails (file was tampered)
    /// - Decryption fails (wrong key or corrupted ciphertext)
    pub fn import_from_tiger_file(&self, file_bytes: &[u8]) -> Result<Vec<u8>> {
        // Validate minimum size
        if file_bytes.len() < TIGER_MIN_FILE_SIZE {
            bail!("Invalid .tiger file: too small ({} bytes, minimum {})",
                file_bytes.len(), TIGER_MIN_FILE_SIZE);
        }

        // Validate magic
        if &file_bytes[0..4] != TIGER_MAGIC {
            bail!("Invalid .tiger file: bad magic (expected 'TIGR', got {:?})",
                &file_bytes[0..4]);
        }

        // Parse version
        let version = u16::from_le_bytes([file_bytes[4], file_bytes[5]]);
        if version != TIGER_VERSION {
            bail!("Unsupported .tiger file version: {} (expected {})",
                version, TIGER_VERSION);
        }

        // Parse flags
        let flags = u16::from_le_bytes([file_bytes[6], file_bytes[7]]);
        let file_mode = if flags & FLAG_SM4_MODE != 0 {
            CryptoMode::Chinese
        } else {
            CryptoMode::International
        };

        // Verify the file mode matches our current mode
        if file_mode != self.mode {
            bail!("CryptoMode mismatch: file uses {:?} but engine is in {:?} mode",
                file_mode, self.mode);
        }

        // Extract salt (32 bytes at offset 8)
        let mut salt = [0u8; 32];
        salt.copy_from_slice(&file_bytes[8..40]);

        // Extract nonce (12 bytes at offset 40)
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&file_bytes[40..52]);

        // Split: data_with_hmac = [header + ciphertext] + [hmac]
        let data_end = file_bytes.len() - TIGER_HMAC_SIZE;
        let file_data = &file_bytes[..data_end];
        let stored_hmac: &[u8] = &file_bytes[data_end..];

        // Get key set for verification
        let key_set = self.key_set();

        // Verify HMAC
        let mut stored_hmac_arr = [0u8; 32];
        stored_hmac_arr.copy_from_slice(stored_hmac);

        let hmac_valid = match self.mode {
            CryptoMode::International => {
                hmac_sha256_verify(&key_set.profile_mac, file_data, &stored_hmac_arr)
            }
            CryptoMode::Chinese => {
                hmac_sm3_verify(&key_set.profile_mac, file_data, &stored_hmac_arr)
            }
        };

        if !hmac_valid {
            bail!("{}", &*obfstr!("HMAC verification failed: .tiger file has been tampered with or wrong key"));
        }

        // Extract ciphertext (from offset 52 to data_end)
        let ciphertext = &file_bytes[TIGER_HEADER_SIZE..data_end];

        // Derive the same export-specific encryption key
        let kdf_mode = match self.mode {
            CryptoMode::International => KeyDerivationMode::International,
            CryptoMode::Chinese => KeyDerivationMode::Chinese,
        };
        let export_key = derive_subkey(
            &key_set.export_enc,
            &format!("{}{}", &*obfstr!("tiger_export_"), hex_encode_short(&salt[..8])),
            kdf_mode,
        );

        // Decrypt
        let plaintext = match self.mode {
            CryptoMode::International => {
                decrypt_aes_gcm(&export_key, ciphertext, &nonce)?
            }
            CryptoMode::Chinese => {
                let mut sm4_key = [0u8; 16];
                sm4_key.copy_from_slice(&export_key[..16]);
                decrypt_sm4_gcm(&sm4_key, ciphertext, &nonce)?
            }
        };

        Ok(plaintext)
    }
}

/// Helper: encode first N bytes as hex for key derivation info strings.
fn hex_encode_short(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{:02x}", b)).collect()
}

impl CryptoEngine for CryptoEngineImpl {
    fn mode(&self) -> CryptoMode {
        self.mode
    }

    fn set_mode(&mut self, mode: CryptoMode) {
        self.mode = mode;
    }

    fn encrypt(&self, key: &[u8], plaintext: &[u8]) -> Result<EncryptResult> {
        match self.mode {
            CryptoMode::International => {
                if key.len() != 32 {
                    bail!("{} {} {}", &*obfstr!("AES-256-GCM requires a 32-byte key, got"), key.len(), &*obfstr!("bytes"));
                }
                let key_arr: &[u8; 32] = key.try_into().unwrap();
                let (ciphertext, nonce) = encrypt_aes_gcm(key_arr, plaintext)?;
                Ok(EncryptResult {
                    ciphertext,
                    nonce: nonce.to_vec(),
                })
            }
            CryptoMode::Chinese => {
                if key.len() < 16 {
                    bail!("{} {} {}", &*obfstr!("SM4-GCM requires at least a 16-byte key, got"), key.len(), &*obfstr!("bytes"));
                }
                // Use first 16 bytes of the key for SM4 (128-bit)
                let mut sm4_key = [0u8; 16];
                sm4_key.copy_from_slice(&key[..16]);
                let (ciphertext, nonce) = encrypt_sm4_gcm(&sm4_key, plaintext)?;
                Ok(EncryptResult {
                    ciphertext,
                    nonce: nonce.to_vec(),
                })
            }
        }
    }

    fn decrypt(&self, key: &[u8], ciphertext: &[u8], nonce: &[u8]) -> Result<Vec<u8>> {
        match self.mode {
            CryptoMode::International => {
                if key.len() != 32 {
                    bail!("{} {} {}", &*obfstr!("AES-256-GCM requires a 32-byte key, got"), key.len(), &*obfstr!("bytes"));
                }
                if nonce.len() != 12 {
                    bail!("{} {} {}", &*obfstr!("AES-256-GCM requires a 12-byte nonce, got"), nonce.len(), &*obfstr!("bytes"));
                }
                let key_arr: &[u8; 32] = key.try_into().unwrap();
                let nonce_arr: &[u8; 12] = nonce.try_into().unwrap();
                decrypt_aes_gcm(key_arr, ciphertext, nonce_arr)
            }
            CryptoMode::Chinese => {
                if key.len() < 16 {
                    bail!("{} {} {}", &*obfstr!("SM4-GCM requires at least a 16-byte key, got"), key.len(), &*obfstr!("bytes"));
                }
                if nonce.len() != 12 {
                    bail!("{} {} {}", &*obfstr!("SM4-GCM requires a 12-byte nonce, got"), nonce.len(), &*obfstr!("bytes"));
                }
                let mut sm4_key = [0u8; 16];
                sm4_key.copy_from_slice(&key[..16]);
                let nonce_arr: &[u8; 12] = nonce.try_into().unwrap();
                decrypt_sm4_gcm(&sm4_key, ciphertext, nonce_arr)
            }
        }
    }

    fn hmac(&self, key: &[u8], data: &[u8]) -> Result<Vec<u8>> {
        match self.mode {
            CryptoMode::International => {
                Ok(hmac_sha256(key, data).to_vec())
            }
            CryptoMode::Chinese => {
                Ok(hmac_sm3(key, data).to_vec())
            }
        }
    }

    fn hmac_verify(&self, key: &[u8], data: &[u8], tag: &[u8]) -> Result<bool> {
        if tag.len() != 32 {
            bail!("{} {} {}", &*obfstr!("HMAC tag must be 32 bytes, got"), tag.len(), &*obfstr!("bytes"));
        }
        let tag_arr: &[u8; 32] = tag.try_into().unwrap();
        match self.mode {
            CryptoMode::International => {
                Ok(hmac_sha256_verify(key, data, tag_arr))
            }
            CryptoMode::Chinese => {
                Ok(hmac_sm3_verify(key, data, tag_arr))
            }
        }
    }

    fn sign(&self, private_key: &[u8], data: &[u8]) -> Result<SignResult> {
        match self.mode {
            CryptoMode::International => {
                use ed25519_dalek::{Signer, SigningKey};
                if private_key.len() != 32 {
                    bail!("{} {} {}", &*obfstr!("Ed25519 requires a 32-byte private key, got"), private_key.len(), &*obfstr!("bytes"));
                }
                let key_bytes: [u8; 32] = private_key.try_into().unwrap();
                let signing_key = SigningKey::from_bytes(&key_bytes);
                let signature = signing_key.sign(data);
                Ok(SignResult {
                    signature: signature.to_bytes().to_vec(),
                })
            }
            CryptoMode::Chinese => {
                use super::sm2::sm2_sign;
                if private_key.len() != 32 {
                    bail!("{} {} {}", &*obfstr!("SM2 requires a 32-byte private key, got"), private_key.len(), &*obfstr!("bytes"));
                }
                let key_arr: &[u8; 32] = private_key.try_into().unwrap();
                let sig = sm2_sign(key_arr, data)?;
                Ok(SignResult { signature: sig })
            }
        }
    }

    fn verify(&self, public_key: &[u8], data: &[u8], signature: &[u8]) -> Result<bool> {
        match self.mode {
            CryptoMode::International => {
                use ed25519_dalek::{Signature, Verifier, VerifyingKey};
                if public_key.len() != 32 {
                    bail!("{} {} {}", &*obfstr!("Ed25519 requires a 32-byte public key, got"), public_key.len(), &*obfstr!("bytes"));
                }
                if signature.len() != 64 {
                    bail!("{} {} {}", &*obfstr!("Ed25519 signature must be 64 bytes, got"), signature.len(), &*obfstr!("bytes"));
                }
                let key_bytes: [u8; 32] = public_key.try_into().unwrap();
                let verifying_key = VerifyingKey::from_bytes(&key_bytes)
                    .map_err(|e| anyhow!("{}: {}", &*obfstr!("Invalid Ed25519 public key"), e))?;
                let sig_bytes: [u8; 64] = signature.try_into().unwrap();
                let sig = Signature::from_bytes(&sig_bytes);
                Ok(verifying_key.verify(data, &sig).is_ok())
            }
            CryptoMode::Chinese => {
                use super::sm2::sm2_verify;
                if public_key.len() != 64 {
                    bail!("{} {} {}", &*obfstr!("SM2 requires a 64-byte public key, got"), public_key.len(), &*obfstr!("bytes"));
                }
                let key_arr: &[u8; 64] = public_key.try_into().unwrap();
                sm2_verify(key_arr, data, signature)
            }
        }
    }

    fn derive_subkey(&self, master_key: &[u8], info: &[u8], length: usize) -> Result<Vec<u8>> {
        if master_key.len() != 32 {
            bail!("{} {} {}", &*obfstr!("Master key must be 32 bytes, got"), master_key.len(), &*obfstr!("bytes"));
        }
        if length != 32 {
            bail!("{} {} {}", &*obfstr!("Only 32-byte output is supported, got"), length, &*obfstr!("requested"));
        }
        let master_arr: &[u8; 32] = master_key.try_into().unwrap();
        let info_str = std::str::from_utf8(info)
            .map_err(|e| anyhow!("{}: {}", &*obfstr!("Info must be valid UTF-8"), e))?;

        let kdf_mode = match self.mode {
            CryptoMode::International => KeyDerivationMode::International,
            CryptoMode::Chinese => KeyDerivationMode::Chinese,
        };
        let derived = derive_subkey(master_arr, info_str, kdf_mode);
        Ok(derived.to_vec())
    }

    fn derive_key_from_password(
        &self,
        password: &[u8],
        salt: &[u8],
        time_cost: u32,
        memory_cost_kb: u32,
        parallelism: u32,
    ) -> Result<Vec<u8>> {
        let config = Argon2Config {
            time_cost,
            memory_cost: memory_cost_kb,
            parallelism,
        };
        let key = derive_key_argon2id(password, salt, &config)?;
        Ok(key.to_vec())
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    fn make_engine(mode: CryptoMode) -> CryptoEngineImpl {
        let hardware_key = [0x42u8; 32];
        CryptoEngineImpl::new(mode, hardware_key)
    }

    // ─── Construction and Mode Switching ────────────────────────────────────────

    #[test]
    fn test_new_creates_engine_with_correct_mode() {
        let engine = make_engine(CryptoMode::International);
        assert_eq!(engine.mode(), CryptoMode::International);

        let engine = make_engine(CryptoMode::Chinese);
        assert_eq!(engine.mode(), CryptoMode::Chinese);
    }

    #[test]
    fn test_set_mode_switches_mode() {
        let mut engine = make_engine(CryptoMode::International);
        assert_eq!(engine.mode(), CryptoMode::International);

        engine.set_mode(CryptoMode::Chinese);
        assert_eq!(engine.mode(), CryptoMode::Chinese);

        engine.set_mode(CryptoMode::International);
        assert_eq!(engine.mode(), CryptoMode::International);
    }

    // ─── Encrypt/Decrypt (International) ────────────────────────────────────────

    #[test]
    fn test_encrypt_decrypt_roundtrip_international() {
        let engine = make_engine(CryptoMode::International);
        let key = [0xAA; 32];
        let plaintext = b"Hello, Tiger CryptoEngine!";

        let result = engine.encrypt(&key, plaintext).unwrap();
        assert_eq!(result.nonce.len(), 12);
        assert_eq!(result.ciphertext.len(), plaintext.len() + 16); // + GCM tag

        let decrypted = engine.decrypt(&key, &result.ciphertext, &result.nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_empty_plaintext_international() {
        let engine = make_engine(CryptoMode::International);
        let key = [0xBB; 32];
        let plaintext = b"";

        let result = engine.encrypt(&key, plaintext).unwrap();
        let decrypted = engine.decrypt(&key, &result.ciphertext, &result.nonce).unwrap();
        assert_eq!(decrypted, plaintext.to_vec());
    }

    #[test]
    fn test_decrypt_fails_with_wrong_key_international() {
        let engine = make_engine(CryptoMode::International);
        let key = [0xAA; 32];
        let wrong_key = [0xBB; 32];
        let plaintext = b"secret";

        let result = engine.encrypt(&key, plaintext).unwrap();
        let decrypted = engine.decrypt(&wrong_key, &result.ciphertext, &result.nonce);
        assert!(decrypted.is_err());
    }

    // ─── Encrypt/Decrypt (Chinese) ──────────────────────────────────────────────

    #[test]
    fn test_encrypt_decrypt_roundtrip_chinese() {
        let engine = make_engine(CryptoMode::Chinese);
        let key = [0xCC; 32]; // Will use first 16 bytes for SM4

        let plaintext = b"Hello, SM4-GCM CryptoEngine!";

        let result = engine.encrypt(&key, plaintext).unwrap();
        assert_eq!(result.nonce.len(), 12);
        assert_eq!(result.ciphertext.len(), plaintext.len() + 16);

        let decrypted = engine.decrypt(&key, &result.ciphertext, &result.nonce).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_empty_plaintext_chinese() {
        let engine = make_engine(CryptoMode::Chinese);
        let key = [0xDD; 32];
        let plaintext = b"";

        let result = engine.encrypt(&key, plaintext).unwrap();
        let decrypted = engine.decrypt(&key, &result.ciphertext, &result.nonce).unwrap();
        assert_eq!(decrypted, plaintext.to_vec());
    }

    #[test]
    fn test_decrypt_fails_with_wrong_key_chinese() {
        let engine = make_engine(CryptoMode::Chinese);
        let key = [0xCC; 32];
        let wrong_key = [0xDD; 32];
        let plaintext = b"secret sm4";

        let result = engine.encrypt(&key, plaintext).unwrap();
        let decrypted = engine.decrypt(&wrong_key, &result.ciphertext, &result.nonce);
        assert!(decrypted.is_err());
    }

    // ─── HMAC ───────────────────────────────────────────────────────────────────

    #[test]
    fn test_hmac_compute_verify_international() {
        let engine = make_engine(CryptoMode::International);
        let key = b"hmac-key-for-test";
        let data = b"data to authenticate";

        let tag = engine.hmac(key, data).unwrap();
        assert_eq!(tag.len(), 32);

        let valid = engine.hmac_verify(key, data, &tag).unwrap();
        assert!(valid);
    }

    #[test]
    fn test_hmac_compute_verify_chinese() {
        let engine = make_engine(CryptoMode::Chinese);
        let key = b"hmac-sm3-key-for-test";
        let data = b"data to authenticate with sm3";

        let tag = engine.hmac(key, data).unwrap();
        assert_eq!(tag.len(), 32);

        let valid = engine.hmac_verify(key, data, &tag).unwrap();
        assert!(valid);
    }

    #[test]
    fn test_hmac_verify_fails_with_tampered_data() {
        let engine = make_engine(CryptoMode::International);
        let key = b"hmac-key";
        let data = b"original data";

        let tag = engine.hmac(key, data).unwrap();
        let valid = engine.hmac_verify(key, b"tampered data", &tag).unwrap();
        assert!(!valid);
    }

    #[test]
    fn test_hmac_modes_produce_different_tags() {
        let mut engine = make_engine(CryptoMode::International);
        let key = b"same-key";
        let data = b"same-data";

        let tag_intl = engine.hmac(key, data).unwrap();
        engine.set_mode(CryptoMode::Chinese);
        let tag_cn = engine.hmac(key, data).unwrap();

        assert_ne!(tag_intl, tag_cn, "Different modes must produce different HMAC tags");
    }

    // ─── Sign/Verify (International - Ed25519) ──────────────────────────────────

    #[test]
    fn test_sign_verify_international_ed25519() {
        let engine = make_engine(CryptoMode::International);

        // Generate Ed25519 keypair
        use ed25519_dalek::SigningKey;
        use rand::rngs::OsRng;
        let signing_key = SigningKey::generate(&mut OsRng);
        let private_key = signing_key.to_bytes();
        let public_key = signing_key.verifying_key().to_bytes();

        let message = b"message to sign with Ed25519";
        let sig_result = engine.sign(&private_key, message).unwrap();
        assert_eq!(sig_result.signature.len(), 64);

        let valid = engine.verify(&public_key, message, &sig_result.signature).unwrap();
        assert!(valid);
    }

    #[test]
    fn test_sign_verify_fails_with_wrong_message_ed25519() {
        let engine = make_engine(CryptoMode::International);

        use ed25519_dalek::SigningKey;
        use rand::rngs::OsRng;
        let signing_key = SigningKey::generate(&mut OsRng);
        let private_key = signing_key.to_bytes();
        let public_key = signing_key.verifying_key().to_bytes();

        let message = b"original message";
        let sig_result = engine.sign(&private_key, message).unwrap();

        let valid = engine.verify(&public_key, b"tampered message", &sig_result.signature).unwrap();
        assert!(!valid);
    }

    // ─── Sign/Verify (Chinese - SM2) ────────────────────────────────────────────

    #[test]
    fn test_sign_verify_chinese_sm2() {
        let engine = make_engine(CryptoMode::Chinese);

        use super::super::sm2::sm2_generate_keypair;
        let (sk, pk) = sm2_generate_keypair();

        let message = b"message to sign with SM2";
        let sig_result = engine.sign(&sk, message).unwrap();

        let valid = engine.verify(&pk, message, &sig_result.signature).unwrap();
        assert!(valid);
    }

    // ─── Derive Subkey ──────────────────────────────────────────────────────────

    #[test]
    fn test_derive_subkey_international() {
        let engine = make_engine(CryptoMode::International);
        let master = [0x42u8; 32];

        let key = engine.derive_subkey(&master, b"test_purpose", 32).unwrap();
        assert_eq!(key.len(), 32);

        // Deterministic
        let key2 = engine.derive_subkey(&master, b"test_purpose", 32).unwrap();
        assert_eq!(key, key2);
    }

    #[test]
    fn test_derive_subkey_different_purposes() {
        let engine = make_engine(CryptoMode::International);
        let master = [0x42u8; 32];

        let key1 = engine.derive_subkey(&master, b"purpose_a", 32).unwrap();
        let key2 = engine.derive_subkey(&master, b"purpose_b", 32).unwrap();
        assert_ne!(key1, key2);
    }

    // ─── Derive Key from Password ───────────────────────────────────────────────

    #[test]
    fn test_derive_key_from_password() {
        let engine = make_engine(CryptoMode::International);
        let password = b"strong-passphrase";
        let salt = b"random-salt-value";

        let key = engine.derive_key_from_password(password, salt, 1, 1024, 1).unwrap();
        assert_eq!(key.len(), 32);

        // Deterministic
        let key2 = engine.derive_key_from_password(password, salt, 1, 1024, 1).unwrap();
        assert_eq!(key, key2);
    }

    // ─── .tiger File Export/Import ──────────────────────────────────────────────

    #[test]
    fn test_tiger_file_export_import_roundtrip_international() {
        let engine = make_engine(CryptoMode::International);
        let profile_json = br#"{"name":"test","brand":"Samsung","model":"SM-S918B"}"#;

        let file_bytes = engine.export_to_tiger_file(profile_json).unwrap();

        // Verify file structure
        assert!(file_bytes.len() >= TIGER_MIN_FILE_SIZE);
        assert_eq!(&file_bytes[0..4], TIGER_MAGIC);
        assert_eq!(u16::from_le_bytes([file_bytes[4], file_bytes[5]]), TIGER_VERSION);
        assert_eq!(u16::from_le_bytes([file_bytes[6], file_bytes[7]]), 0); // No SM4 flag

        // Import should recover the original JSON
        let decrypted = engine.import_from_tiger_file(&file_bytes).unwrap();
        assert_eq!(decrypted, profile_json);
    }

    #[test]
    fn test_tiger_file_export_import_roundtrip_chinese() {
        let engine = make_engine(CryptoMode::Chinese);
        let profile_json = br#"{"name":"测试","brand":"Xiaomi","model":"2304FPN6DC"}"#;

        let file_bytes = engine.export_to_tiger_file(profile_json).unwrap();

        // Verify SM4 flag is set
        let flags = u16::from_le_bytes([file_bytes[6], file_bytes[7]]);
        assert_eq!(flags & FLAG_SM4_MODE, FLAG_SM4_MODE);

        let decrypted = engine.import_from_tiger_file(&file_bytes).unwrap();
        assert_eq!(decrypted, profile_json);
    }

    #[test]
    fn test_tiger_file_import_fails_with_bad_magic() {
        let engine = make_engine(CryptoMode::International);
        let profile_json = b"test";

        let mut file_bytes = engine.export_to_tiger_file(profile_json).unwrap();
        // Corrupt magic
        file_bytes[0] = b'X';

        let result = engine.import_from_tiger_file(&file_bytes);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("bad magic"));
    }

    #[test]
    fn test_tiger_file_import_fails_with_tampered_ciphertext() {
        let engine = make_engine(CryptoMode::International);
        let profile_json = b"sensitive profile data";

        let mut file_bytes = engine.export_to_tiger_file(profile_json).unwrap();
        // Tamper with ciphertext (byte in the middle of the file)
        let mid = TIGER_HEADER_SIZE + 5;
        if mid < file_bytes.len() - TIGER_HMAC_SIZE {
            file_bytes[mid] ^= 0xFF;
        }

        let result = engine.import_from_tiger_file(&file_bytes);
        assert!(result.is_err(), "Tampered ciphertext should fail HMAC or decryption");
    }

    #[test]
    fn test_tiger_file_import_fails_with_tampered_hmac() {
        let engine = make_engine(CryptoMode::International);
        let profile_json = b"profile data";

        let mut file_bytes = engine.export_to_tiger_file(profile_json).unwrap();
        // Tamper with HMAC (last 32 bytes)
        let hmac_start = file_bytes.len() - TIGER_HMAC_SIZE;
        file_bytes[hmac_start] ^= 0x01;

        let result = engine.import_from_tiger_file(&file_bytes);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("HMAC verification failed"));
    }

    #[test]
    fn test_tiger_file_import_fails_with_wrong_engine_key() {
        let engine1 = CryptoEngineImpl::new(CryptoMode::International, [0x42u8; 32]);
        let engine2 = CryptoEngineImpl::new(CryptoMode::International, [0x43u8; 32]);

        let profile_json = b"profile encrypted with key 1";
        let file_bytes = engine1.export_to_tiger_file(profile_json).unwrap();

        // Different root key should fail HMAC verification
        let result = engine2.import_from_tiger_file(&file_bytes);
        assert!(result.is_err());
    }

    #[test]
    fn test_tiger_file_import_fails_with_mode_mismatch() {
        let engine_intl = make_engine(CryptoMode::International);
        let engine_cn = make_engine(CryptoMode::Chinese);

        let profile_json = b"international profile";
        let file_bytes = engine_intl.export_to_tiger_file(profile_json).unwrap();

        // Chinese engine should reject international file
        let result = engine_cn.import_from_tiger_file(&file_bytes);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("mismatch"));
    }

    #[test]
    fn test_tiger_file_import_fails_with_too_small_file() {
        let engine = make_engine(CryptoMode::International);
        let small_file = vec![0u8; 50]; // Less than minimum

        let result = engine.import_from_tiger_file(&small_file);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("too small"));
    }

    #[test]
    fn test_tiger_file_export_large_profile() {
        let engine = make_engine(CryptoMode::International);
        // Simulate a large profile JSON (10KB)
        let profile_json = vec![0x41u8; 10_000]; // 'A' repeated

        let file_bytes = engine.export_to_tiger_file(&profile_json).unwrap();
        let decrypted = engine.import_from_tiger_file(&file_bytes).unwrap();
        assert_eq!(decrypted, profile_json);
    }

    #[test]
    fn test_tiger_file_each_export_has_unique_salt() {
        let engine = make_engine(CryptoMode::International);
        let profile_json = b"same profile";

        let file1 = engine.export_to_tiger_file(profile_json).unwrap();
        let file2 = engine.export_to_tiger_file(profile_json).unwrap();

        // Salt is at offset 8..40
        let salt1 = &file1[8..40];
        let salt2 = &file2[8..40];
        assert_ne!(salt1, salt2, "Each export should use a unique random salt");
    }

    // ─── Key Set Derivation ─────────────────────────────────────────────────────

    #[test]
    fn test_key_set_produces_different_keys_per_purpose() {
        let engine = make_engine(CryptoMode::International);
        let ks = engine.key_set();

        assert_ne!(ks.profile_enc, ks.profile_mac);
        assert_ne!(ks.profile_enc, ks.export_enc);
        assert_ne!(ks.profile_enc, ks.config_ipc);
        assert_ne!(ks.profile_mac, ks.export_enc);
        assert_ne!(ks.profile_mac, ks.config_ipc);
        assert_ne!(ks.export_enc, ks.config_ipc);
    }

    #[test]
    fn test_key_set_differs_between_modes() {
        let engine_intl = make_engine(CryptoMode::International);
        let engine_cn = make_engine(CryptoMode::Chinese);

        let ks_intl = engine_intl.key_set();
        let ks_cn = engine_cn.key_set();

        assert_ne!(ks_intl.profile_enc, ks_cn.profile_enc);
        assert_ne!(ks_intl.profile_mac, ks_cn.profile_mac);
    }

    // ─── Error Cases ────────────────────────────────────────────────────────────

    #[test]
    fn test_encrypt_rejects_wrong_key_size_international() {
        let engine = make_engine(CryptoMode::International);
        let short_key = [0u8; 16]; // Too short for AES-256

        let result = engine.encrypt(&short_key, b"test");
        assert!(result.is_err());
    }

    #[test]
    fn test_decrypt_rejects_wrong_nonce_size() {
        let engine = make_engine(CryptoMode::International);
        let key = [0xAA; 32];
        let bad_nonce = [0u8; 8]; // Wrong size

        let result = engine.decrypt(&key, b"ciphertext", &bad_nonce);
        assert!(result.is_err());
    }

    #[test]
    fn test_hmac_verify_rejects_wrong_tag_size() {
        let engine = make_engine(CryptoMode::International);
        let short_tag = [0u8; 16]; // Should be 32

        let result = engine.hmac_verify(b"key", b"data", &short_tag);
        assert!(result.is_err());
    }
}
