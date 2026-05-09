//! Cryptography module supporting dual-mode operation:
//! - **International mode**: AES-256-GCM + HMAC-SHA256 + Ed25519 + Argon2id + HKDF-SHA256
//! - **Chinese mode (国密)**: SM4-GCM + HMAC-SM3 + SM2 + Argon2id + KDF-SM3
//!
//! The `CryptoEngine` facade provides a unified interface that dispatches to the
//! correct algorithm based on the configured `CryptoMode`.
//!
//! Sub-modules:
//! - `aes_gcm`: AES-256-GCM encryption/decryption
//! - `sm4_gcm`: SM4-GCM encryption/decryption (国密)
//! - `sm2`: SM2 digital signature
//! - `sm3`: SM3 hash function
//! - `hmac_impl`: HMAC-SHA256 and HMAC-SM3
//! - `argon2_kdf`: Argon2id key derivation
//! - `key_hierarchy`: Key derivation hierarchy and management
//! - `engine`: CryptoEngine facade implementation with mode switching

pub mod aes_gcm;
pub mod sm4_gcm;
pub mod sm2;
pub mod sm3;
pub mod hmac_impl;
pub mod argon2_kdf;
pub mod key_hierarchy;
pub mod engine;

use serde::{Deserialize, Serialize};

/// Cryptographic operation mode.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CryptoMode {
    /// AES-256-GCM + HMAC-SHA256 + Ed25519
    International,
    /// SM4-GCM + HMAC-SM3 + SM2 (国密)
    Chinese,
}

impl Default for CryptoMode {
    fn default() -> Self {
        CryptoMode::International
    }
}

/// Result of an encryption operation.
#[derive(Debug, Clone)]
pub struct EncryptResult {
    /// The encrypted ciphertext (includes GCM auth tag appended).
    pub ciphertext: Vec<u8>,
    /// The nonce/IV used for encryption (12 bytes for GCM).
    pub nonce: Vec<u8>,
}

/// Result of a signing operation.
#[derive(Debug, Clone)]
pub struct SignResult {
    /// The digital signature bytes.
    pub signature: Vec<u8>,
}

/// Core trait for cryptographic operations with mode switching.
///
/// Implementations dispatch to the correct algorithm (International or Chinese)
/// based on the configured `CryptoMode`.
///
/// # Security Properties
/// - Encryption is authenticated (GCM mode provides confidentiality + integrity)
/// - HMAC provides message authentication
/// - Key derivation uses Argon2id (memory-hard, resistant to GPU/ASIC attacks)
/// - All nonces are randomly generated (never reused)
pub trait CryptoEngine: Send + Sync {
    /// Get the current cryptographic mode.
    fn mode(&self) -> CryptoMode;

    /// Switch the cryptographic mode.
    fn set_mode(&mut self, mode: CryptoMode);

    /// Encrypt plaintext with the given key.
    /// Returns ciphertext with appended auth tag and the nonce used.
    fn encrypt(&self, key: &[u8], plaintext: &[u8]) -> anyhow::Result<EncryptResult>;

    /// Decrypt ciphertext with the given key and nonce.
    /// Verifies the authentication tag; returns error if tampered.
    fn decrypt(&self, key: &[u8], ciphertext: &[u8], nonce: &[u8]) -> anyhow::Result<Vec<u8>>;

    /// Compute HMAC over data with the given key.
    /// Uses HMAC-SHA256 (International) or HMAC-SM3 (Chinese).
    fn hmac(&self, key: &[u8], data: &[u8]) -> anyhow::Result<Vec<u8>>;

    /// Verify HMAC tag over data.
    /// Returns true if the tag is valid, false otherwise.
    fn hmac_verify(&self, key: &[u8], data: &[u8], tag: &[u8]) -> anyhow::Result<bool>;

    /// Sign data with the given private key.
    /// Uses Ed25519 (International) or SM2 (Chinese).
    fn sign(&self, private_key: &[u8], data: &[u8]) -> anyhow::Result<SignResult>;

    /// Verify a signature over data with the given public key.
    /// Uses Ed25519 (International) or SM2 (Chinese).
    fn verify(&self, public_key: &[u8], data: &[u8], signature: &[u8]) -> anyhow::Result<bool>;

    /// Derive a sub-key from a master key using HKDF (International) or KDF-SM3 (Chinese).
    fn derive_subkey(&self, master_key: &[u8], info: &[u8], length: usize) -> anyhow::Result<Vec<u8>>;

    /// Derive a key from a password using Argon2id.
    /// This is mode-independent (Argon2id is used in both modes).
    fn derive_key_from_password(
        &self,
        password: &[u8],
        salt: &[u8],
        time_cost: u32,
        memory_cost_kb: u32,
        parallelism: u32,
    ) -> anyhow::Result<Vec<u8>>;
}

// Re-export the concrete implementation for convenience.
pub use engine::CryptoEngineImpl;
