//! Key derivation hierarchy and management.
//!
//! Derives purpose-specific sub-keys from the root key:
//! - `profile_enc`: Profile data encryption key
//! - `profile_mac`: Profile HMAC authentication key
//! - `export_enc`: .tiger file export encryption key
//! - `config_ipc`: IPC transport encryption key
//!
//! Uses HKDF-SHA256 (International) or KDF-SM3 (Chinese) for derivation.
//!
//! # Key Hierarchy
//! ```text
//! Hardware Info (Serial + Keystore)
//!     │
//!     ▼ Argon2id(hw_info, fixed_salt, t=1, m=4MB, p=1)
//! Root Key (32 bytes)
//!     │
//!     ├─ HKDF("profile_enc") → Profile Encryption Key
//!     ├─ HKDF("profile_mac") → Profile HMAC Key
//!     ├─ HKDF("export_enc")  → Export Encryption Key
//!     └─ HKDF("config_ipc")  → IPC Transport Key
//!
//! User Passphrase
//!     │
//!     ▼ Argon2id(passphrase, derived_salt, t=3, m=64MB, p=4)
//! Cloud Master Key (32 bytes)
//!     │
//!     └─ HKDF("cloud_data_" + profile_id) → Per-Profile Cloud Data Key
//! ```

use hkdf::Hkdf;
use sha2::Sha256;

use super::sm3::sm3_hash;

/// Cryptographic mode for key derivation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyDerivationMode {
    /// HKDF-SHA256 (International standard)
    International,
    /// KDF-SM3 (Chinese national standard)
    Chinese,
}

/// Standard sub-key purpose identifiers.
///
/// These strings are used as the `info` parameter in HKDF/KDF-SM3 to derive
/// cryptographically independent sub-keys from a single root key.
pub mod purposes {
    /// Sub-key for encrypting profile data at rest.
    pub const PROFILE_ENC: &str = "tiger_profile_enc_v1";
    /// Sub-key for HMAC authentication of profile data.
    pub const PROFILE_MAC: &str = "tiger_profile_mac_v1";
    /// Sub-key for encrypting `.tiger` export files.
    pub const EXPORT_ENC: &str = "tiger_export_enc_v1";
    /// Sub-key for encrypting IPC payloads between processes.
    pub const CONFIG_IPC: &str = "tiger_config_ipc_v1";
    /// Prefix for per-profile cloud data encryption keys.
    pub const CLOUD_DATA_PREFIX: &str = "tiger_cloud_data_v1:";
}

/// Derive a 32-byte sub-key using HKDF-SHA256 (International mode).
///
/// Uses HKDF (RFC 5869) with SHA-256 as the PRF. The `info` parameter
/// provides domain separation, ensuring different purposes yield independent keys.
///
/// # Arguments
/// - `root_key`: 32-byte root/master key
/// - `info`: Purpose identifier string (see `purposes` module)
///
/// # Returns
/// A 32-byte derived sub-key.
pub fn derive_subkey_hkdf(root_key: &[u8; 32], info: &str) -> [u8; 32] {
    let hk = Hkdf::<Sha256>::new(None, root_key);
    let mut output = [0u8; 32];
    hk.expand(info.as_bytes(), &mut output)
        .expect("HKDF-SHA256 expand should never fail for 32-byte output");
    output
}

/// Derive a 32-byte sub-key using KDF-SM3 (Chinese mode).
///
/// Implements a simple KDF based on SM3: `key = SM3(root_key || info)`.
/// This provides domain separation similar to HKDF but using the SM3 hash.
///
/// For stronger derivation with multiple output blocks, uses an iterative
/// construction: `key = SM3(root_key || info || counter)`.
///
/// # Arguments
/// - `root_key`: 32-byte root/master key
/// - `info`: Purpose identifier string (see `purposes` module)
///
/// # Returns
/// A 32-byte derived sub-key.
pub fn derive_subkey_sm3(root_key: &[u8; 32], info: &str) -> [u8; 32] {
    // KDF-SM3: SM3(root_key || info || 0x00000001)
    // Single block output (32 bytes) so counter = 1
    let mut input = Vec::with_capacity(root_key.len() + info.len() + 4);
    input.extend_from_slice(root_key);
    input.extend_from_slice(info.as_bytes());
    input.extend_from_slice(&1u32.to_be_bytes()); // counter = 1
    sm3_hash(&input)
}

/// Derive a sub-key from a root key, dispatching to the correct algorithm
/// based on the specified mode.
///
/// # Arguments
/// - `root_key`: 32-byte root/master key
/// - `info`: Purpose identifier string
/// - `mode`: Which KDF algorithm to use
///
/// # Returns
/// A 32-byte derived sub-key.
pub fn derive_subkey(root_key: &[u8; 32], info: &str, mode: KeyDerivationMode) -> [u8; 32] {
    match mode {
        KeyDerivationMode::International => derive_subkey_hkdf(root_key, info),
        KeyDerivationMode::Chinese => derive_subkey_sm3(root_key, info),
    }
}

/// Derive a per-profile cloud data encryption key.
///
/// Combines the cloud master key with a profile-specific identifier to produce
/// a unique encryption key for each profile's cloud-synced data.
///
/// # Arguments
/// - `cloud_master_key`: 32-byte cloud master key (derived from user passphrase via Argon2id)
/// - `profile_id`: Unique profile identifier (UUID string)
/// - `mode`: Which KDF algorithm to use
///
/// # Returns
/// A 32-byte per-profile data encryption key.
pub fn derive_cloud_data_key(
    cloud_master_key: &[u8; 32],
    profile_id: &str,
    mode: KeyDerivationMode,
) -> [u8; 32] {
    let info = format!("{}{}", &*tiger_obfstr::obfstr!("tiger_cloud_data_v1:"), profile_id);
    derive_subkey(cloud_master_key, &info, mode)
}

/// Complete key set derived from a root key for a given mode.
///
/// Contains all purpose-specific sub-keys needed by the Tiger system.
#[derive(Debug, Clone)]
pub struct DerivedKeySet {
    /// Key for encrypting profile data at rest.
    pub profile_enc: [u8; 32],
    /// Key for HMAC authentication of profile data.
    pub profile_mac: [u8; 32],
    /// Key for encrypting `.tiger` export files.
    pub export_enc: [u8; 32],
    /// Key for encrypting IPC payloads between processes.
    pub config_ipc: [u8; 32],
}

/// Derive the complete key set from a root key.
///
/// Produces all four purpose-specific sub-keys in a single call.
///
/// # Arguments
/// - `root_key`: 32-byte root/master key
/// - `mode`: Which KDF algorithm to use
///
/// # Returns
/// A `DerivedKeySet` containing all sub-keys.
pub fn derive_full_key_set(root_key: &[u8; 32], mode: KeyDerivationMode) -> DerivedKeySet {
    DerivedKeySet {
        profile_enc: derive_subkey(root_key, &*tiger_obfstr::obfstr!("tiger_profile_enc_v1"), mode),
        profile_mac: derive_subkey(root_key, &*tiger_obfstr::obfstr!("tiger_profile_mac_v1"), mode),
        export_enc: derive_subkey(root_key, &*tiger_obfstr::obfstr!("tiger_export_enc_v1"), mode),
        config_ipc: derive_subkey(root_key, &*tiger_obfstr::obfstr!("tiger_config_ipc_v1"), mode),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_derive_subkey_hkdf_deterministic() {
        let root_key = [0x42u8; 32];
        let key1 = derive_subkey_hkdf(&root_key, purposes::PROFILE_ENC);
        let key2 = derive_subkey_hkdf(&root_key, purposes::PROFILE_ENC);
        assert_eq!(key1, key2, "HKDF derivation must be deterministic");
    }

    #[test]
    fn test_derive_subkey_hkdf_different_purposes_produce_different_keys() {
        let root_key = [0x42u8; 32];

        let enc = derive_subkey_hkdf(&root_key, purposes::PROFILE_ENC);
        let mac = derive_subkey_hkdf(&root_key, purposes::PROFILE_MAC);
        let exp = derive_subkey_hkdf(&root_key, purposes::EXPORT_ENC);
        let ipc = derive_subkey_hkdf(&root_key, purposes::CONFIG_IPC);

        assert_ne!(enc, mac);
        assert_ne!(enc, exp);
        assert_ne!(enc, ipc);
        assert_ne!(mac, exp);
        assert_ne!(mac, ipc);
        assert_ne!(exp, ipc);
    }

    #[test]
    fn test_derive_subkey_hkdf_different_root_keys() {
        let root1 = [0x42u8; 32];
        let root2 = [0x43u8; 32];

        let key1 = derive_subkey_hkdf(&root1, purposes::PROFILE_ENC);
        let key2 = derive_subkey_hkdf(&root2, purposes::PROFILE_ENC);
        assert_ne!(key1, key2, "Different root keys must produce different sub-keys");
    }

    #[test]
    fn test_derive_subkey_sm3_deterministic() {
        let root_key = [0x42u8; 32];
        let key1 = derive_subkey_sm3(&root_key, purposes::PROFILE_ENC);
        let key2 = derive_subkey_sm3(&root_key, purposes::PROFILE_ENC);
        assert_eq!(key1, key2, "KDF-SM3 derivation must be deterministic");
    }

    #[test]
    fn test_derive_subkey_sm3_different_purposes_produce_different_keys() {
        let root_key = [0x42u8; 32];

        let enc = derive_subkey_sm3(&root_key, purposes::PROFILE_ENC);
        let mac = derive_subkey_sm3(&root_key, purposes::PROFILE_MAC);
        let exp = derive_subkey_sm3(&root_key, purposes::EXPORT_ENC);
        let ipc = derive_subkey_sm3(&root_key, purposes::CONFIG_IPC);

        assert_ne!(enc, mac);
        assert_ne!(enc, exp);
        assert_ne!(enc, ipc);
        assert_ne!(mac, exp);
        assert_ne!(mac, ipc);
        assert_ne!(exp, ipc);
    }

    #[test]
    fn test_derive_subkey_sm3_different_root_keys() {
        let root1 = [0x42u8; 32];
        let root2 = [0x43u8; 32];

        let key1 = derive_subkey_sm3(&root1, purposes::PROFILE_ENC);
        let key2 = derive_subkey_sm3(&root2, purposes::PROFILE_ENC);
        assert_ne!(key1, key2, "Different root keys must produce different sub-keys");
    }

    #[test]
    fn test_derive_subkey_mode_dispatch() {
        let root_key = [0x42u8; 32];

        let intl = derive_subkey(&root_key, purposes::PROFILE_ENC, KeyDerivationMode::International);
        let cn = derive_subkey(&root_key, purposes::PROFILE_ENC, KeyDerivationMode::Chinese);

        // Different modes must produce different keys (different algorithms)
        assert_ne!(intl, cn, "International and Chinese modes must produce different keys");

        // Verify dispatch correctness
        assert_eq!(intl, derive_subkey_hkdf(&root_key, purposes::PROFILE_ENC));
        assert_eq!(cn, derive_subkey_sm3(&root_key, purposes::PROFILE_ENC));
    }

    #[test]
    fn test_derive_cloud_data_key_different_profiles() {
        let master_key = [0x42u8; 32];

        let key1 = derive_cloud_data_key(&master_key, "profile-uuid-1", KeyDerivationMode::International);
        let key2 = derive_cloud_data_key(&master_key, "profile-uuid-2", KeyDerivationMode::International);

        assert_ne!(key1, key2, "Different profile IDs must produce different cloud data keys");
    }

    #[test]
    fn test_derive_cloud_data_key_deterministic() {
        let master_key = [0x42u8; 32];
        let profile_id = "test-profile-uuid";

        let key1 = derive_cloud_data_key(&master_key, profile_id, KeyDerivationMode::International);
        let key2 = derive_cloud_data_key(&master_key, profile_id, KeyDerivationMode::International);

        assert_eq!(key1, key2, "Cloud data key derivation must be deterministic");
    }

    #[test]
    fn test_derive_full_key_set_all_different() {
        let root_key = [0x42u8; 32];
        let key_set = derive_full_key_set(&root_key, KeyDerivationMode::International);

        // All keys in the set must be different
        assert_ne!(key_set.profile_enc, key_set.profile_mac);
        assert_ne!(key_set.profile_enc, key_set.export_enc);
        assert_ne!(key_set.profile_enc, key_set.config_ipc);
        assert_ne!(key_set.profile_mac, key_set.export_enc);
        assert_ne!(key_set.profile_mac, key_set.config_ipc);
        assert_ne!(key_set.export_enc, key_set.config_ipc);
    }

    #[test]
    fn test_derive_full_key_set_deterministic() {
        let root_key = [0x42u8; 32];

        let set1 = derive_full_key_set(&root_key, KeyDerivationMode::International);
        let set2 = derive_full_key_set(&root_key, KeyDerivationMode::International);

        assert_eq!(set1.profile_enc, set2.profile_enc);
        assert_eq!(set1.profile_mac, set2.profile_mac);
        assert_eq!(set1.export_enc, set2.export_enc);
        assert_eq!(set1.config_ipc, set2.config_ipc);
    }

    #[test]
    fn test_derive_full_key_set_modes_differ() {
        let root_key = [0x42u8; 32];

        let intl = derive_full_key_set(&root_key, KeyDerivationMode::International);
        let cn = derive_full_key_set(&root_key, KeyDerivationMode::Chinese);

        assert_ne!(intl.profile_enc, cn.profile_enc);
        assert_ne!(intl.profile_mac, cn.profile_mac);
        assert_ne!(intl.export_enc, cn.export_enc);
        assert_ne!(intl.config_ipc, cn.config_ipc);
    }

    #[test]
    fn test_all_derived_keys_are_32_bytes() {
        let root_key = [0x42u8; 32];
        let key_set = derive_full_key_set(&root_key, KeyDerivationMode::International);

        assert_eq!(key_set.profile_enc.len(), 32);
        assert_eq!(key_set.profile_mac.len(), 32);
        assert_eq!(key_set.export_enc.len(), 32);
        assert_eq!(key_set.config_ipc.len(), 32);
    }
}
