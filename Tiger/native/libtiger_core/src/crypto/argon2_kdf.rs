//! Argon2id key derivation function.
//!
//! Used for:
//! - Hardware-bound root key derivation (device serial + Keystore)
//! - Cloud sync master key derivation from user passphrase
//!
//! # Security Properties
//! - Argon2id combines Argon2i (data-independent) and Argon2d (data-dependent)
//!   for resistance against both side-channel and GPU/ASIC attacks
//! - Memory-hard: configurable memory cost makes brute-force expensive
//! - Time-hard: configurable iteration count adds computational cost
//! - Parallelism: configurable lanes for multi-core utilization
//!
//! # Parameters for cloud sync
//! - `t=3` (time cost / iterations)
//! - `m=65536` (memory cost in KiB = 64 MB)
//! - `p=4` (parallelism / lanes)
//!
//! # Parameters for hardware root key
//! - `t=1` (time cost — fast derivation since input has high entropy)
//! - `m=4096` (memory cost in KiB = 4 MB)
//! - `p=1` (parallelism)

use argon2::{Argon2, Algorithm, Version, Params};

/// Configuration for Argon2id key derivation.
///
/// Encapsulates the three tunable parameters that control the
/// time/memory/parallelism tradeoff of the KDF.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Argon2Config {
    /// Number of iterations (time cost). Higher = slower but more secure.
    /// Recommended: 3 for interactive, 10+ for non-interactive.
    pub time_cost: u32,
    /// Memory usage in KiB. Higher = more memory-hard.
    /// Recommended: 65536 (64 MB) for cloud sync, 4096 (4 MB) for fast derivation.
    pub memory_cost: u32,
    /// Number of parallel lanes. Should match available CPU cores.
    /// Recommended: 4 for cloud sync, 1 for hardware root key.
    pub parallelism: u32,
}

impl Argon2Config {
    /// Configuration for cloud sync master key derivation.
    /// High security: t=3, m=64MB, p=4
    pub const CLOUD_SYNC: Self = Self {
        time_cost: 3,
        memory_cost: 65536, // 64 MB
        parallelism: 4,
    };

    /// Configuration for hardware-bound root key derivation.
    /// Fast derivation (input already has high entropy): t=1, m=4MB, p=1
    pub const HARDWARE_ROOT: Self = Self {
        time_cost: 1,
        memory_cost: 4096, // 4 MB
        parallelism: 1,
    };
}

/// Fixed salt for hardware-bound root key derivation.
///
/// This salt is application-specific and constant. Security comes from the
/// high-entropy hardware input (device serial + Keystore material), not the salt.
/// The salt's purpose here is domain separation, not entropy.
const HARDWARE_ROOT_SALT: &[u8; 32] = b"TigerDeviceSpoofer_HW_Root_v1\x00\x00\x00";

/// Derive a 32-byte key using Argon2id.
///
/// Argon2id is a memory-hard KDF that provides resistance against both
/// side-channel attacks (from Argon2i) and GPU/ASIC brute-force (from Argon2d).
///
/// # Arguments
/// - `password`: Input keying material (password, passphrase, or hardware info)
/// - `salt`: Salt value (should be at least 16 bytes, unique per derivation context)
/// - `config`: Argon2id parameters (time cost, memory cost, parallelism)
///
/// # Returns
/// A 32-byte (256-bit) derived key suitable for use as an encryption key.
///
/// # Errors
/// Returns an error if:
/// - Parameters are invalid (e.g., memory_cost < 8*parallelism)
/// - The system cannot allocate the required memory
///
/// # Example
/// ```
/// use libtiger_core::crypto::argon2_kdf::{derive_key_argon2id, Argon2Config};
///
/// let password = b"my-strong-passphrase";
/// let salt = b"unique-salt-value-16b";
/// let config = Argon2Config::CLOUD_SYNC;
///
/// let key = derive_key_argon2id(password, salt, &config).unwrap();
/// assert_eq!(key.len(), 32);
/// ```
pub fn derive_key_argon2id(
    password: &[u8],
    salt: &[u8],
    config: &Argon2Config,
) -> anyhow::Result<[u8; 32]> {
    let params = Params::new(
        config.memory_cost,
        config.time_cost,
        config.parallelism,
        Some(32), // output length = 32 bytes
    )
    .map_err(|e| anyhow::anyhow!("Invalid Argon2id parameters: {}", e))?;

    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);

    let mut output = [0u8; 32];
    argon2
        .hash_password_into(password, salt, &mut output)
        .map_err(|e| anyhow::anyhow!("Argon2id key derivation failed: {}", e))?;

    Ok(output)
}

/// Derive a hardware-bound root key from device hardware information.
///
/// Uses a fixed application-specific salt combined with the device's unique
/// hardware identifiers (serial number + Keystore-derived material) to produce
/// a device-bound root key. This key cannot be derived on a different device.
///
/// # Arguments
/// - `hardware_info`: Concatenation of device-specific data:
///   - Real device serial number
///   - Android Keystore hardware-backed key material
///   - Any additional hardware identifiers
///
/// # Returns
/// A 32-byte root key bound to this specific device.
///
/// # Security Notes
/// - The fixed salt provides domain separation (not entropy)
/// - Security relies on the high entropy of `hardware_info`
/// - Uses low time/memory cost since input already has high entropy
/// - The resulting key is used as the root of the key hierarchy
///
/// # Example
/// ```
/// use libtiger_core::crypto::argon2_kdf::derive_root_key;
///
/// let hardware_info = b"SERIAL123456_KEYSTORE_MATERIAL_BYTES";
/// let root_key = derive_root_key(hardware_info).unwrap();
/// assert_eq!(root_key.len(), 32);
/// ```
pub fn derive_root_key(hardware_info: &[u8]) -> anyhow::Result<[u8; 32]> {
    derive_key_argon2id(hardware_info, HARDWARE_ROOT_SALT, &Argon2Config::HARDWARE_ROOT)
}

/// Derive a cloud sync master key from a user passphrase.
///
/// Uses Argon2id with high time/memory cost to derive a 256-bit master key
/// from the user's passphrase. This master key is then used to derive
/// per-profile data encryption keys for E2E encrypted cloud sync.
///
/// # Arguments
/// - `passphrase`: User-provided passphrase (should be >= 12 characters)
///
/// # Returns
/// A 32-byte master key for cloud sync encryption.
///
/// # Security Notes
/// - High memory cost (64 MB) makes GPU/ASIC attacks expensive
/// - t=3 iterations add computational cost
/// - p=4 parallelism utilizes multiple cores
/// - The salt is derived from the passphrase itself (SHA-256 of passphrase)
///   to ensure deterministic derivation across devices without server-side storage
///
/// # Example
/// ```
/// use libtiger_core::crypto::argon2_kdf::derive_cloud_master_key;
///
/// let passphrase = "my-very-strong-passphrase-12chars";
/// let master_key = derive_cloud_master_key(passphrase).unwrap();
/// assert_eq!(master_key.len(), 32);
/// ```
pub fn derive_cloud_master_key(passphrase: &str) -> anyhow::Result<[u8; 32]> {
    // Derive a deterministic salt from the passphrase using SHA-256.
    // This allows the same passphrase to produce the same master key on any device
    // without needing to store/sync the salt separately.
    use sha2::{Sha256, Digest};
    let mut hasher = Sha256::new();
    hasher.update(b"TigerCloudSync_Salt_v1:");
    hasher.update(passphrase.as_bytes());
    let salt: [u8; 32] = hasher.finalize().into();

    derive_key_argon2id(passphrase.as_bytes(), &salt, &Argon2Config::CLOUD_SYNC)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_derive_key_argon2id_produces_32_bytes() {
        let password = b"test-password";
        let salt = b"test-salt-16bytes";
        let config = Argon2Config {
            time_cost: 1,
            memory_cost: 1024, // 1 MB — fast for testing
            parallelism: 1,
        };

        let key = derive_key_argon2id(password, salt, &config).unwrap();
        assert_eq!(key.len(), 32);
    }

    #[test]
    fn test_derive_key_argon2id_deterministic() {
        let password = b"deterministic-password";
        let salt = b"deterministic-salt!!";
        let config = Argon2Config {
            time_cost: 1,
            memory_cost: 1024,
            parallelism: 1,
        };

        let key1 = derive_key_argon2id(password, salt, &config).unwrap();
        let key2 = derive_key_argon2id(password, salt, &config).unwrap();
        assert_eq!(key1, key2, "Argon2id must be deterministic with same inputs");
    }

    #[test]
    fn test_derive_key_argon2id_different_passwords_produce_different_keys() {
        let salt = b"same-salt-value!";
        let config = Argon2Config {
            time_cost: 1,
            memory_cost: 1024,
            parallelism: 1,
        };

        let key1 = derive_key_argon2id(b"password-one", salt, &config).unwrap();
        let key2 = derive_key_argon2id(b"password-two", salt, &config).unwrap();
        assert_ne!(key1, key2, "Different passwords must produce different keys");
    }

    #[test]
    fn test_derive_key_argon2id_different_salts_produce_different_keys() {
        let password = b"same-password";
        let config = Argon2Config {
            time_cost: 1,
            memory_cost: 1024,
            parallelism: 1,
        };

        let key1 = derive_key_argon2id(password, b"salt-one-16bytes", &config).unwrap();
        let key2 = derive_key_argon2id(password, b"salt-two-16bytes", &config).unwrap();
        assert_ne!(key1, key2, "Different salts must produce different keys");
    }

    #[test]
    fn test_derive_key_argon2id_different_configs_produce_different_keys() {
        let password = b"same-password";
        let salt = b"same-salt-value!";

        let config1 = Argon2Config {
            time_cost: 1,
            memory_cost: 1024,
            parallelism: 1,
        };
        let config2 = Argon2Config {
            time_cost: 2,
            memory_cost: 1024,
            parallelism: 1,
        };

        let key1 = derive_key_argon2id(password, salt, &config1).unwrap();
        let key2 = derive_key_argon2id(password, salt, &config2).unwrap();
        assert_ne!(key1, key2, "Different time_cost must produce different keys");
    }

    #[test]
    fn test_derive_root_key_produces_32_bytes() {
        let hardware_info = b"SERIAL_ABC123_KEYSTORE_MATERIAL_XYZ";
        let key = derive_root_key(hardware_info).unwrap();
        assert_eq!(key.len(), 32);
    }

    #[test]
    fn test_derive_root_key_deterministic() {
        let hardware_info = b"DEVICE_SERIAL_12345_HW_KEY_MATERIAL";
        let key1 = derive_root_key(hardware_info).unwrap();
        let key2 = derive_root_key(hardware_info).unwrap();
        assert_eq!(key1, key2, "Root key derivation must be deterministic");
    }

    #[test]
    fn test_derive_root_key_different_hardware_produces_different_keys() {
        let hw1 = b"DEVICE_A_SERIAL_HW_KEY";
        let hw2 = b"DEVICE_B_SERIAL_HW_KEY";

        let key1 = derive_root_key(hw1).unwrap();
        let key2 = derive_root_key(hw2).unwrap();
        assert_ne!(key1, key2, "Different hardware info must produce different root keys");
    }

    #[test]
    fn test_derive_cloud_master_key_produces_32_bytes() {
        let passphrase = "my-strong-cloud-passphrase";
        let key = derive_cloud_master_key(passphrase).unwrap();
        assert_eq!(key.len(), 32);
    }

    #[test]
    fn test_derive_cloud_master_key_deterministic() {
        let passphrase = "deterministic-cloud-passphrase";
        let key1 = derive_cloud_master_key(passphrase).unwrap();
        let key2 = derive_cloud_master_key(passphrase).unwrap();
        assert_eq!(key1, key2, "Cloud master key must be deterministic for same passphrase");
    }

    #[test]
    fn test_derive_cloud_master_key_different_passphrases_produce_different_keys() {
        let key1 = derive_cloud_master_key("passphrase-alpha").unwrap();
        let key2 = derive_cloud_master_key("passphrase-bravo").unwrap();
        assert_ne!(key1, key2, "Different passphrases must produce different master keys");
    }

    #[test]
    fn test_derive_cloud_master_key_empty_passphrase() {
        // Empty passphrase should still work (though not recommended)
        let key = derive_cloud_master_key("").unwrap();
        assert_eq!(key.len(), 32);
    }

    #[test]
    fn test_derive_cloud_master_key_unicode_passphrase() {
        // Unicode passphrases should work correctly
        let key1 = derive_cloud_master_key("密码短语测试").unwrap();
        let key2 = derive_cloud_master_key("密码短语测试").unwrap();
        assert_eq!(key1, key2, "Unicode passphrase must produce deterministic key");

        let key3 = derive_cloud_master_key("不同的密码").unwrap();
        assert_ne!(key1, key3, "Different unicode passphrases must produce different keys");
    }

    #[test]
    fn test_argon2_config_cloud_sync_constants() {
        assert_eq!(Argon2Config::CLOUD_SYNC.time_cost, 3);
        assert_eq!(Argon2Config::CLOUD_SYNC.memory_cost, 65536);
        assert_eq!(Argon2Config::CLOUD_SYNC.parallelism, 4);
    }

    #[test]
    fn test_argon2_config_hardware_root_constants() {
        assert_eq!(Argon2Config::HARDWARE_ROOT.time_cost, 1);
        assert_eq!(Argon2Config::HARDWARE_ROOT.memory_cost, 4096);
        assert_eq!(Argon2Config::HARDWARE_ROOT.parallelism, 1);
    }

    #[test]
    fn test_root_key_and_cloud_key_are_different() {
        // Even with similar input, root key and cloud key use different paths
        let input = "shared-input-material";
        let root_key = derive_root_key(input.as_bytes()).unwrap();
        let cloud_key = derive_cloud_master_key(input).unwrap();
        assert_ne!(root_key, cloud_key,
            "Root key and cloud key must differ even with same input material");
    }
}
