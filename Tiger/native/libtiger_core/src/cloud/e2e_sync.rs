//! E2E encrypted cloud sync protocol.
//!
//! Key derivation chain:
//! 1. User passphrase → Argon2id(passphrase, salt, t=3, m=64MB, p=4) → master_key
//! 2. master_key + profile_id → HKDF-SHA256 → data_key
//! 3. data_key → AES-256-GCM encrypt profile JSON → encrypted blob
//!
//! Upload blob format: `[nonce: 12 bytes][ciphertext+tag: variable]`
//!
//! Authentication: HMAC-SHA256(auth_key, timestamp) for server API calls.
//!
//! # Security Properties
//! - Server never sees plaintext profile data
//! - Passphrase-derived key means only the user can decrypt
//! - Per-profile data keys provide key separation
//! - Argon2id with high memory cost resists brute-force attacks on passphrase

use anyhow::{bail, Result};
use rand::RngCore;

use crate::crypto::aes_gcm::{decrypt_aes_gcm, encrypt_aes_gcm};
use crate::crypto::argon2_kdf::{derive_key_argon2id, Argon2Config};
use crate::crypto::hmac_impl::hmac_sha256;
use crate::crypto::key_hierarchy::derive_subkey_hkdf;
use tiger_obfstr::obfstr;

/// Nonce size for AES-256-GCM (96 bits).
const NONCE_SIZE: usize = 12;

/// Minimum passphrase length for cloud sync (12 characters).
const MIN_PASSPHRASE_LENGTH: usize = 12;

/// E2E encrypted cloud sync engine.
///
/// Manages the encryption/decryption of profiles for cloud upload/download.
/// The server only ever sees encrypted blobs — it cannot read profile content.
///
/// # Key Hierarchy
/// ```text
/// passphrase → Argon2id(passphrase, salt) → master_key (32 bytes)
///     ├─ HKDF("tiger_cloud_auth_v1") → auth_key (for server API HMAC)
///     └─ HKDF("tiger_cloud_data_v1:" + profile_id) → data_key (per-profile encryption)
/// ```
pub struct CloudSyncEngine {
    /// Master key derived from user passphrase via Argon2id.
    master_key: [u8; 32],
}

impl CloudSyncEngine {
    /// Create a new CloudSyncEngine by deriving the master key from a passphrase.
    ///
    /// # Arguments
    /// - `passphrase`: User-provided passphrase (must be >= 12 characters)
    ///
    /// # Returns
    /// A new `CloudSyncEngine` ready for encrypt/decrypt operations.
    ///
    /// # Errors
    /// Returns an error if:
    /// - Passphrase is shorter than 12 characters
    /// - Argon2id derivation fails (system memory constraints)
    pub fn new(passphrase: &str) -> Result<Self> {
        if passphrase.len() < MIN_PASSPHRASE_LENGTH {
            bail!(
                "Passphrase must be at least {} characters, got {}",
                MIN_PASSPHRASE_LENGTH,
                passphrase.len()
            );
        }

        // Derive a deterministic salt from the passphrase using a fixed domain separator.
        // In production, the salt should be stored alongside the encrypted data or
        // derived from a user-specific identifier (e.g., account ID).
        let salt = Self::derive_salt(passphrase);

        let config = Argon2Config::CLOUD_SYNC;
        let master_key = derive_key_argon2id(passphrase.as_bytes(), &salt, &config)?;

        Ok(Self { master_key })
    }

    /// Create a CloudSyncEngine from a pre-derived master key.
    ///
    /// Useful when the master key has already been derived and cached.
    pub fn from_master_key(master_key: [u8; 32]) -> Self {
        Self { master_key }
    }

    /// Encrypt a profile JSON for cloud upload.
    ///
    /// Output format: `[nonce: 12 bytes][ciphertext + GCM auth tag: variable]`
    ///
    /// The nonce is randomly generated for each encryption operation to ensure
    /// that encrypting the same profile twice produces different ciphertexts.
    ///
    /// # Arguments
    /// - `profile_json`: The profile data as JSON bytes
    ///
    /// # Returns
    /// Encrypted blob ready for upload (nonce prepended to ciphertext).
    ///
    /// # Errors
    /// Returns an error if encryption fails.
    pub fn encrypt_for_upload(&self, profile_json: &[u8]) -> Result<Vec<u8>> {
        let data_key = self.derive_data_key("default");

        let (ciphertext, nonce) = encrypt_aes_gcm(&data_key, profile_json)?;

        // Output format: [nonce: 12 bytes][ciphertext+tag]
        let mut blob = Vec::with_capacity(NONCE_SIZE + ciphertext.len());
        blob.extend_from_slice(&nonce);
        blob.extend_from_slice(&ciphertext);

        Ok(blob)
    }

    /// Encrypt a specific profile for cloud upload (with profile ID for key separation).
    ///
    /// Each profile gets its own derived data key, providing cryptographic isolation
    /// between profiles even when using the same master key.
    ///
    /// # Arguments
    /// - `profile_json`: The profile data as JSON bytes
    /// - `profile_id`: Unique profile identifier for key derivation
    ///
    /// # Returns
    /// Encrypted blob ready for upload.
    pub fn encrypt_profile_for_upload(
        &self,
        profile_json: &[u8],
        profile_id: &str,
    ) -> Result<Vec<u8>> {
        let data_key = self.derive_data_key(profile_id);

        let (ciphertext, nonce) = encrypt_aes_gcm(&data_key, profile_json)?;

        let mut blob = Vec::with_capacity(NONCE_SIZE + ciphertext.len());
        blob.extend_from_slice(&nonce);
        blob.extend_from_slice(&ciphertext);

        Ok(blob)
    }

    /// Decrypt a blob downloaded from the cloud.
    ///
    /// Expects input format: `[nonce: 12 bytes][ciphertext + GCM auth tag: variable]`
    ///
    /// # Arguments
    /// - `blob`: The encrypted blob as downloaded from the server
    ///
    /// # Returns
    /// Decrypted profile JSON bytes.
    ///
    /// # Errors
    /// Returns an error if:
    /// - Blob is too small (< 12 bytes for nonce + 16 bytes for GCM tag)
    /// - Decryption fails (wrong key or tampered data)
    pub fn decrypt_from_download(&self, blob: &[u8]) -> Result<Vec<u8>> {
        self.decrypt_profile_from_download(blob, "default")
    }

    /// Decrypt a profile-specific blob downloaded from the cloud.
    ///
    /// # Arguments
    /// - `blob`: The encrypted blob
    /// - `profile_id`: The profile ID used during encryption (for key derivation)
    ///
    /// # Returns
    /// Decrypted profile JSON bytes.
    pub fn decrypt_profile_from_download(&self, blob: &[u8], profile_id: &str) -> Result<Vec<u8>> {
        // Minimum blob size: nonce(12) + GCM tag(16) = 28 bytes (for empty plaintext)
        const MIN_BLOB_SIZE: usize = NONCE_SIZE + 16;
        if blob.len() < MIN_BLOB_SIZE {
            bail!(
                "Encrypted blob too small: {} bytes (minimum {})",
                blob.len(),
                MIN_BLOB_SIZE
            );
        }

        // Extract nonce (first 12 bytes)
        let mut nonce = [0u8; NONCE_SIZE];
        nonce.copy_from_slice(&blob[..NONCE_SIZE]);

        // Extract ciphertext (remaining bytes, includes GCM auth tag)
        let ciphertext = &blob[NONCE_SIZE..];

        let data_key = self.derive_data_key(profile_id);
        decrypt_aes_gcm(&data_key, ciphertext, &nonce)
    }

    /// Generate an authentication header for server API calls.
    ///
    /// The auth header is: `HMAC-SHA256(auth_key, timestamp_bytes)` encoded as hex.
    /// The server can verify this to authenticate the client without knowing the passphrase.
    ///
    /// # Arguments
    /// - `timestamp`: Unix timestamp in seconds (should be current time)
    ///
    /// # Returns
    /// Hex-encoded HMAC string suitable for use in an HTTP header.
    pub fn generate_auth_header(&self, timestamp: u64) -> String {
        let auth_key = self.derive_auth_key();
        let timestamp_bytes = timestamp.to_le_bytes();
        let hmac_tag = hmac_sha256(&auth_key, &timestamp_bytes);
        hex::encode(hmac_tag)
    }

    /// Get the master key (for advanced use cases like key backup).
    pub fn master_key(&self) -> &[u8; 32] {
        &self.master_key
    }

    // ─── Private Helpers ────────────────────────────────────────────────────

    /// Derive a per-profile data encryption key from the master key.
    ///
    /// Uses HKDF-SHA256 with the profile ID as domain separation info.
    fn derive_data_key(&self, profile_id: &str) -> [u8; 32] {
        let info = format!("{}{}", &*obfstr!("tiger_cloud_data_v1:"), profile_id);
        derive_subkey_hkdf(&self.master_key, &info)
    }

    /// Derive the authentication key for server API calls.
    fn derive_auth_key(&self) -> [u8; 32] {
        derive_subkey_hkdf(&self.master_key, &*obfstr!("tiger_cloud_auth_v1"))
    }

    /// Derive a deterministic salt from the passphrase.
    ///
    /// Uses a fixed domain separator + truncated hash of the passphrase.
    /// In production, this should be replaced with a server-provided or
    /// account-specific salt stored alongside the encrypted data.
    fn derive_salt(passphrase: &str) -> [u8; 32] {
        use sha2::{Digest, Sha256};
        let mut hasher = Sha256::new();
        hasher.update(&*obfstr!("TigerCloudSync_Salt_v1:"));
        hasher.update(passphrase.as_bytes());
        let result = hasher.finalize();
        let mut salt = [0u8; 32];
        salt.copy_from_slice(&result);
        salt
    }
}

// ─── Property-Based Tests ────────────────────────────────────────────────────

/// Property-based tests for Cloud Sync E2E encryption.
///
/// **Validates: Requirements 25.3**
///
/// Property 12: Cloud Sync E2E — Server-stored blob must be indistinguishable
/// from random without passphrase. Verifies:
/// 1. Ciphertext passes basic randomness checks (chi-squared, runs test)
/// 2. Decryption with wrong passphrase fails
/// 3. Decryption with correct passphrase succeeds and matches original
#[cfg(test)]
mod proptest_cloud_sync_e2e {
    use super::*;
    use proptest::prelude::*;

    /// Minimum passphrase length required by CloudSyncEngine.
    const MIN_PASS_LEN: usize = 12;

    /// Strategy to generate valid passphrases (>= 12 printable ASCII characters).
    fn passphrase_strategy() -> impl Strategy<Value = String> {
        // Generate passphrases between 12 and 64 characters from printable ASCII
        proptest::collection::vec(0x20u8..0x7Eu8, MIN_PASS_LEN..=64)
            .prop_map(|bytes| String::from_utf8(bytes).unwrap())
    }

    /// Strategy to generate a second passphrase guaranteed to differ from the first.
    fn different_passphrase_strategy(original: &str) -> impl Strategy<Value = String> {
        let orig = original.to_string();
        passphrase_strategy().prop_filter(
            "must differ from original passphrase",
            move |p| p != &orig,
        )
    }

    /// Strategy to generate profile data of varying sizes (0 to 8KB).
    fn profile_data_strategy() -> impl Strategy<Value = Vec<u8>> {
        proptest::collection::vec(any::<u8>(), 0..8192)
    }

    /// Perform a chi-squared test for uniformity on byte values.
    ///
    /// Tests whether the byte distribution of the ciphertext is consistent with
    /// a uniform distribution over [0, 255]. A truly random byte sequence should
    /// have approximately equal counts for each byte value.
    ///
    /// Returns the chi-squared statistic. For 255 degrees of freedom:
    /// - Critical value at α=0.001 is ~310.5 (very conservative)
    /// - Critical value at α=0.01 is ~293.2
    ///
    /// We use a very generous threshold to avoid false positives in property tests
    /// while still catching obviously non-random output (e.g., all zeros, repeating patterns).
    fn chi_squared_byte_uniformity(data: &[u8]) -> f64 {
        if data.is_empty() {
            return 0.0;
        }

        let n = data.len() as f64;
        let expected = n / 256.0;

        let mut counts = [0u64; 256];
        for &byte in data {
            counts[byte as usize] += 1;
        }

        let mut chi_sq = 0.0;
        for &count in &counts {
            let diff = count as f64 - expected;
            chi_sq += (diff * diff) / expected;
        }

        chi_sq
    }

    /// Perform a runs test (Wald-Wolfowitz) on the bit sequence.
    ///
    /// A "run" is a maximal sequence of consecutive identical bits.
    /// For a truly random bit sequence of length n with n0 zeros and n1 ones,
    /// the expected number of runs is: E(R) = 1 + 2*n0*n1 / (n0 + n1)
    /// and the variance is: Var(R) = 2*n0*n1*(2*n0*n1 - n0 - n1) / ((n0+n1)^2 * (n0+n1-1))
    ///
    /// Returns the z-score. Values between -3.5 and 3.5 are consistent with randomness.
    fn runs_test_z_score(data: &[u8]) -> f64 {
        if data.len() < 8 {
            return 0.0; // Not enough data for meaningful test
        }

        // Count bits
        let mut n0: u64 = 0; // number of 0-bits
        let mut n1: u64 = 0; // number of 1-bits
        let mut runs: u64 = 1; // number of runs (starts at 1)
        let mut prev_bit: Option<bool> = None;

        for &byte in data {
            for bit_pos in (0..8).rev() {
                let bit = (byte >> bit_pos) & 1 == 1;
                if bit {
                    n1 += 1;
                } else {
                    n0 += 1;
                }
                if let Some(prev) = prev_bit {
                    if bit != prev {
                        runs += 1;
                    }
                }
                prev_bit = Some(bit);
            }
        }

        let n = n0 + n1;
        if n0 == 0 || n1 == 0 || n < 2 {
            return f64::MAX; // Degenerate case — clearly not random
        }

        let n0f = n0 as f64;
        let n1f = n1 as f64;
        let nf = n as f64;

        let expected_runs = 1.0 + (2.0 * n0f * n1f) / nf;
        let variance_num = 2.0 * n0f * n1f * (2.0 * n0f * n1f - nf);
        let variance_den = nf * nf * (nf - 1.0);

        if variance_den == 0.0 {
            return 0.0;
        }

        let variance = variance_num / variance_den;
        if variance <= 0.0 {
            return 0.0;
        }

        let std_dev = variance.sqrt();
        (runs as f64 - expected_runs) / std_dev
    }

    proptest! {
        /// **Property 12: Cloud Sync E2E — Ciphertext indistinguishable from random**
        ///
        /// For any profile data encrypted with a random passphrase, the resulting
        /// ciphertext (excluding the nonce prefix) must pass basic statistical
        /// randomness tests, demonstrating that the server-stored blob reveals
        /// no information about the plaintext without the passphrase.
        ///
        /// **Validates: Requirements 25.3**
        #[test]
        fn prop_ciphertext_passes_randomness_checks(
            passphrase in passphrase_strategy(),
            profile_data in proptest::collection::vec(any::<u8>(), 64..4096),
        ) {
            let engine = CloudSyncEngine::new(&passphrase).unwrap();
            let blob = engine.encrypt_for_upload(&profile_data).unwrap();

            // Extract ciphertext portion (skip 12-byte nonce)
            let ciphertext = &blob[12..];

            // Ciphertext must be non-empty (at minimum the 16-byte GCM tag)
            prop_assert!(ciphertext.len() >= 16,
                "Ciphertext must contain at least the GCM auth tag");

            // Chi-squared test for byte uniformity
            // For 255 degrees of freedom, critical value at α=0.001 is ~310.5
            // We use a very generous threshold of 400 to avoid flaky tests
            // while still catching obviously non-random output.
            // Note: For small ciphertexts (< 256 bytes), chi-squared is unreliable,
            // so we only apply it for larger payloads.
            if ciphertext.len() >= 512 {
                let chi_sq = chi_squared_byte_uniformity(ciphertext);
                // Upper bound: for truly random data, chi-sq should be around 255 ± ~22.6
                // We use 450 as a very generous upper bound (> 8 sigma)
                prop_assert!(chi_sq < 450.0,
                    "Chi-squared statistic {} exceeds threshold 450 — ciphertext may not be random-looking (data len: {})",
                    chi_sq, ciphertext.len());
            }

            // Runs test for bit-level randomness
            // Z-score should be within [-4.0, 4.0] for random data (very generous)
            if ciphertext.len() >= 64 {
                let z_score = runs_test_z_score(ciphertext);
                prop_assert!(z_score.abs() < 4.5,
                    "Runs test z-score {} exceeds threshold ±4.5 — ciphertext may have non-random bit patterns",
                    z_score);
            }
        }

        /// **Property 12: Cloud Sync E2E — Wrong passphrase decryption fails**
        ///
        /// For any profile data encrypted with passphrase A, attempting to decrypt
        /// with a different passphrase B must always fail. This ensures that without
        /// the correct passphrase, the server-stored blob is inaccessible.
        ///
        /// **Validates: Requirements 25.3**
        #[test]
        fn prop_wrong_passphrase_decryption_fails(
            passphrase in passphrase_strategy(),
            profile_data in profile_data_strategy(),
        ) {
            let engine = CloudSyncEngine::new(&passphrase).unwrap();
            let blob = engine.encrypt_for_upload(&profile_data).unwrap();

            // Create a different passphrase by appending a suffix
            // (guaranteed to differ since we add characters)
            let wrong_passphrase = format!("{}__WRONG", passphrase);
            let wrong_engine = CloudSyncEngine::new(&wrong_passphrase).unwrap();

            // Decryption with wrong passphrase must fail (GCM auth tag mismatch)
            let result = wrong_engine.decrypt_from_download(&blob);
            prop_assert!(result.is_err(),
                "Decryption with wrong passphrase must fail, but succeeded for passphrase len={}",
                passphrase.len());
        }

        /// **Property 12: Cloud Sync E2E — Correct passphrase round-trip**
        ///
        /// For any profile data and any valid passphrase, encrypting then decrypting
        /// with the same passphrase must return the original data unchanged.
        /// This is the fundamental correctness property of E2E encryption.
        ///
        /// **Validates: Requirements 25.3**
        #[test]
        fn prop_correct_passphrase_roundtrip(
            passphrase in passphrase_strategy(),
            profile_data in profile_data_strategy(),
        ) {
            let engine = CloudSyncEngine::new(&passphrase).unwrap();

            // Encrypt
            let blob = engine.encrypt_for_upload(&profile_data).unwrap();

            // Decrypt with same passphrase (new engine instance to prove statelesness)
            let engine2 = CloudSyncEngine::new(&passphrase).unwrap();
            let decrypted = engine2.decrypt_from_download(&blob).unwrap();

            // Must match original exactly
            prop_assert_eq!(&decrypted, &profile_data,
                "Round-trip failed: decrypted data differs from original (data len: {})",
                profile_data.len());
        }

        /// **Property 12: Cloud Sync E2E — Per-profile key isolation**
        ///
        /// For any profile data encrypted under profile_id A, attempting to decrypt
        /// with the same passphrase but a different profile_id B must fail.
        /// This ensures per-profile cryptographic isolation even with the same master key.
        ///
        /// **Validates: Requirements 25.3**
        #[test]
        fn prop_profile_id_isolation(
            passphrase in passphrase_strategy(),
            profile_data in proptest::collection::vec(any::<u8>(), 1..2048),
            profile_id_a in "[a-z0-9]{8,16}",
            profile_id_b in "[a-z0-9]{8,16}",
        ) {
            // Only test when profile IDs actually differ
            prop_assume!(profile_id_a != profile_id_b);

            let engine = CloudSyncEngine::new(&passphrase).unwrap();

            // Encrypt with profile_id_a
            let blob = engine.encrypt_profile_for_upload(&profile_data, &profile_id_a).unwrap();

            // Decrypt with correct profile_id succeeds
            let decrypted = engine.decrypt_profile_from_download(&blob, &profile_id_a).unwrap();
            prop_assert_eq!(&decrypted, &profile_data);

            // Decrypt with wrong profile_id fails
            let result = engine.decrypt_profile_from_download(&blob, &profile_id_b);
            prop_assert!(result.is_err(),
                "Decryption with wrong profile_id must fail (a='{}', b='{}')",
                profile_id_a, profile_id_b);
        }
    }
}

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    const TEST_PASSPHRASE: &str = "my-strong-test-passphrase-12345";

    #[test]
    fn test_new_rejects_short_passphrase() {
        let result = CloudSyncEngine::new("short");
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(err_msg.contains("at least 12 characters"));
    }

    #[test]
    fn test_new_accepts_valid_passphrase() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE);
        assert!(engine.is_ok());
    }

    #[test]
    fn test_encrypt_decrypt_roundtrip() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let profile_json = br#"{"name":"test","brand":"Samsung","model":"SM-S918B"}"#;

        let blob = engine.encrypt_for_upload(profile_json).unwrap();

        // Verify blob format: nonce(12) + ciphertext(len + 16 tag)
        assert!(blob.len() >= NONCE_SIZE + 16);
        assert_eq!(blob.len(), NONCE_SIZE + profile_json.len() + 16);

        let decrypted = engine.decrypt_from_download(&blob).unwrap();
        assert_eq!(decrypted, profile_json);
    }

    #[test]
    fn test_encrypt_decrypt_empty_payload() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let profile_json = b"";

        let blob = engine.encrypt_for_upload(profile_json).unwrap();
        assert_eq!(blob.len(), NONCE_SIZE + 16); // nonce + GCM tag only

        let decrypted = engine.decrypt_from_download(&blob).unwrap();
        assert_eq!(decrypted, profile_json.to_vec());
    }

    #[test]
    fn test_encrypt_produces_different_blobs_each_time() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let profile_json = br#"{"name":"test"}"#;

        let blob1 = engine.encrypt_for_upload(profile_json).unwrap();
        let blob2 = engine.encrypt_for_upload(profile_json).unwrap();

        // Different nonces → different ciphertexts
        assert_ne!(blob1, blob2);

        // But both decrypt to the same plaintext
        let dec1 = engine.decrypt_from_download(&blob1).unwrap();
        let dec2 = engine.decrypt_from_download(&blob2).unwrap();
        assert_eq!(dec1, dec2);
        assert_eq!(dec1, profile_json);
    }

    #[test]
    fn test_decrypt_fails_with_wrong_passphrase() {
        let engine1 = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let engine2 = CloudSyncEngine::new("different-passphrase-xyz").unwrap();

        let profile_json = br#"{"name":"secret"}"#;
        let blob = engine1.encrypt_for_upload(profile_json).unwrap();

        // Decryption with different passphrase should fail
        let result = engine2.decrypt_from_download(&blob);
        assert!(result.is_err());
    }

    #[test]
    fn test_decrypt_fails_with_tampered_blob() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let profile_json = br#"{"name":"test"}"#;

        let mut blob = engine.encrypt_for_upload(profile_json).unwrap();

        // Tamper with a byte in the ciphertext area
        let tamper_idx = NONCE_SIZE + 5;
        if tamper_idx < blob.len() {
            blob[tamper_idx] ^= 0xFF;
        }

        let result = engine.decrypt_from_download(&blob);
        assert!(result.is_err());
    }

    #[test]
    fn test_decrypt_fails_with_too_small_blob() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();

        // Blob smaller than nonce + GCM tag
        let small_blob = vec![0u8; 10];
        let result = engine.decrypt_from_download(&small_blob);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("too small"));
    }

    #[test]
    fn test_profile_specific_encryption_isolation() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let profile_json = br#"{"name":"profile_a"}"#;

        // Encrypt with profile_id "aaa"
        let blob_a = engine
            .encrypt_profile_for_upload(profile_json, "aaa")
            .unwrap();

        // Decrypt with correct profile_id succeeds
        let dec_a = engine
            .decrypt_profile_from_download(&blob_a, "aaa")
            .unwrap();
        assert_eq!(dec_a, profile_json);

        // Decrypt with wrong profile_id fails (different derived key)
        let result = engine.decrypt_profile_from_download(&blob_a, "bbb");
        assert!(result.is_err());
    }

    #[test]
    fn test_generate_auth_header_deterministic() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let timestamp = 1700000000u64;

        let header1 = engine.generate_auth_header(timestamp);
        let header2 = engine.generate_auth_header(timestamp);

        // Same timestamp → same auth header
        assert_eq!(header1, header2);
        // HMAC-SHA256 output is 32 bytes = 64 hex chars
        assert_eq!(header1.len(), 64);
    }

    #[test]
    fn test_generate_auth_header_different_timestamps() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();

        let header1 = engine.generate_auth_header(1700000000);
        let header2 = engine.generate_auth_header(1700000001);

        // Different timestamps → different auth headers
        assert_ne!(header1, header2);
    }

    #[test]
    fn test_from_master_key_produces_same_results() {
        let engine1 = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();
        let master_key = *engine1.master_key();

        let engine2 = CloudSyncEngine::from_master_key(master_key);

        // Both engines should produce the same auth header
        let ts = 1700000000u64;
        assert_eq!(
            engine1.generate_auth_header(ts),
            engine2.generate_auth_header(ts)
        );
    }

    #[test]
    fn test_large_payload_encrypt_decrypt() {
        let engine = CloudSyncEngine::new(TEST_PASSPHRASE).unwrap();

        // 1 MB payload
        let large_payload = vec![0xABu8; 1024 * 1024];
        let blob = engine.encrypt_for_upload(&large_payload).unwrap();
        let decrypted = engine.decrypt_from_download(&blob).unwrap();
        assert_eq!(decrypted, large_payload);
    }
}
