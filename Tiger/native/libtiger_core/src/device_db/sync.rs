//! Differential update with Ed25519 signature verification.
//!
//! Supports:
//! - `verify_and_parse_delta(delta_bytes, public_key)`: Verify signature and parse delta
//! - `apply_delta(db, delta)`: Apply a verified differential update to the database
//!
//! ## Delta Wire Format
//!
//! ```text
//! +----------------------------+
//! | Ed25519 Signature (64 B)   |
//! +----------------------------+
//! | JSON Payload (variable)    |
//! +----------------------------+
//! ```
//!
//! The signature covers the JSON payload bytes. The payload deserializes into
//! a `DeltaUpdate` struct containing added, modified, and deleted entries.

use anyhow::{bail, Context, Result};
use ed25519_dalek::{Signature, VerifyingKey, Verifier};
use serde::{Deserialize, Serialize};

use super::DeviceEntry;
use super::sqlite::DeviceDatabaseImpl;
use tiger_obfstr::obfstr;

/// Minimum size of a delta package: 64 bytes signature + at least 2 bytes JSON ("{}").
const MIN_DELTA_SIZE: usize = 64 + 2;

/// Represents a differential update package for the device database.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeltaUpdate {
    /// New database version after applying this delta.
    pub version: u64,
    /// New entries to add to the database.
    pub added: Vec<DeviceEntry>,
    /// Entries to update (matched by `id` field).
    pub modified: Vec<DeviceEntry>,
    /// Entry IDs to remove from the database.
    pub deleted: Vec<i64>,
}

/// Verify the Ed25519 signature of a delta package and parse its payload.
///
/// # Arguments
/// * `delta_bytes` - Raw delta bytes: `[signature: 64 bytes][payload: JSON]`
/// * `public_key` - Ed25519 public key (32 bytes) for signature verification
///
/// # Returns
/// The parsed `DeltaUpdate` if signature verification and JSON parsing succeed.
///
/// # Errors
/// - If `delta_bytes` is too short (< 66 bytes)
/// - If the Ed25519 signature is invalid
/// - If the JSON payload cannot be deserialized into `DeltaUpdate`
pub fn verify_and_parse_delta(delta_bytes: &[u8], public_key: &[u8; 32]) -> Result<DeltaUpdate> {
    if delta_bytes.len() < MIN_DELTA_SIZE {
        bail!(
            "Delta package too small: {} bytes (minimum {})",
            delta_bytes.len(),
            MIN_DELTA_SIZE
        );
    }

    // Split into signature (first 64 bytes) and payload (remainder)
    let (sig_bytes, payload) = delta_bytes.split_at(64);

    // Parse the Ed25519 signature
    let signature = Signature::from_bytes(
        sig_bytes.try_into().expect("sig_bytes is exactly 64 bytes"),
    );

    // Parse the public key
    let verifying_key = VerifyingKey::from_bytes(public_key)
        .context("Invalid Ed25519 public key")?;

    // Verify signature over the payload
    verifying_key
        .verify(payload, &signature)
        .context(&*obfstr!("Ed25519 signature verification failed — delta may be tampered"))?;

    // Deserialize the JSON payload
    let delta: DeltaUpdate = serde_json::from_slice(payload)
        .context("Failed to deserialize delta JSON payload")?;

    Ok(delta)
}

/// Apply a verified differential update to the device database.
///
/// Operations are performed in order:
/// 1. Insert all `added` entries
/// 2. Update all `modified` entries (matched by `id`)
/// 3. Delete all entries with IDs in `deleted`
/// 4. Update the database version in `db_metadata`
///
/// # Arguments
/// * `db` - The device database implementation
/// * `delta` - A verified `DeltaUpdate` to apply
///
/// # Errors
/// - If any database operation fails (insert, update, delete, or version update)
pub fn apply_delta(db: &DeviceDatabaseImpl, delta: &DeltaUpdate) -> Result<()> {
    // 1. Insert added entries
    for entry in &delta.added {
        db.insert_device(entry)
            .with_context(|| format!("Failed to insert added device: {} {}", entry.brand, entry.model))?;
    }

    // 2. Update modified entries
    for entry in &delta.modified {
        db.update_device(entry)
            .with_context(|| format!("Failed to update device id={}: {} {}", entry.id, entry.brand, entry.model))?;
    }

    // 3. Delete removed entries
    for &entry_id in &delta.deleted {
        db.delete_device(entry_id)
            .with_context(|| format!("Failed to delete device id={}", entry_id))?;
    }

    // 4. Update version
    db.set_version(delta.version)
        .context("Failed to update database version")?;

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::SigningKey;
    use rand::rngs::OsRng;

    /// Generate a test Ed25519 keypair.
    fn test_keypair() -> (SigningKey, VerifyingKey) {
        let signing_key = SigningKey::generate(&mut OsRng);
        let verifying_key = signing_key.verifying_key();
        (signing_key, verifying_key)
    }

    /// Create a signed delta package from a DeltaUpdate.
    fn sign_delta(delta: &DeltaUpdate, signing_key: &SigningKey) -> Vec<u8> {
        use ed25519_dalek::Signer;
        let payload = serde_json::to_vec(delta).unwrap();
        let signature = signing_key.sign(&payload);
        let mut result = Vec::with_capacity(64 + payload.len());
        result.extend_from_slice(&signature.to_bytes());
        result.extend_from_slice(&payload);
        result
    }

    /// Create a sample DeviceEntry for testing.
    fn sample_entry(id: i64, brand: &str, model: &str) -> DeviceEntry {
        DeviceEntry {
            id,
            brand: brand.to_string(),
            model: model.to_string(),
            manufacturer: brand.to_lowercase(),
            product: "test_product".to_string(),
            device: "test_device".to_string(),
            hardware: "qcom".to_string(),
            board: "test_board".to_string(),
            build_id: "TEST.123".to_string(),
            fingerprint: format!(
                "{}/test_product/test_device:14/TEST.123/INC123:user/release-keys",
                brand.to_lowercase()
            ),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-01-01".to_string(),
            incremental: "INC123".to_string(),
            tac_codes: "12345678".to_string(),
            wifi_oui: "AA:BB:CC".to_string(),
            bt_oui: "AA:BB:CC".to_string(),
            screen_width: 1080,
            screen_height: 2400,
            density_dpi: 420,
            refresh_rate: 120.0,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno 740".to_string(),
            sensors_json: "[]".to_string(),
            cameras_json: "[]".to_string(),
            fonts_json: "[]".to_string(),
            ua_template: "".to_string(),
            year: 2024,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Test CPU".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 3000,
            ram_mb: 8192,
            storage_gb: 128,
            bootloader: "unknown".to_string(),
            radio: "".to_string(),
        }
    }

    // ─── verify_and_parse_delta tests ───────────────────────────────────────

    #[test]
    fn test_verify_valid_delta() {
        let (signing_key, verifying_key) = test_keypair();

        let delta = DeltaUpdate {
            version: 2,
            added: vec![sample_entry(0, "TestBrand", "TestModel")],
            modified: vec![],
            deleted: vec![],
        };

        let delta_bytes = sign_delta(&delta, &signing_key);
        let pub_key_bytes = verifying_key.to_bytes();

        let parsed = verify_and_parse_delta(&delta_bytes, &pub_key_bytes).unwrap();
        assert_eq!(parsed.version, 2);
        assert_eq!(parsed.added.len(), 1);
        assert_eq!(parsed.added[0].brand, "TestBrand");
        assert!(parsed.modified.is_empty());
        assert!(parsed.deleted.is_empty());
    }

    #[test]
    fn test_verify_tampered_payload_fails() {
        let (signing_key, verifying_key) = test_keypair();

        let delta = DeltaUpdate {
            version: 2,
            added: vec![sample_entry(0, "TestBrand", "TestModel")],
            modified: vec![],
            deleted: vec![],
        };

        let mut delta_bytes = sign_delta(&delta, &signing_key);
        let pub_key_bytes = verifying_key.to_bytes();

        // Tamper with the payload (flip a byte after the signature)
        if delta_bytes.len() > 65 {
            delta_bytes[65] ^= 0xFF;
        }

        let result = verify_and_parse_delta(&delta_bytes, &pub_key_bytes);
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(
            err_msg.contains("signature verification failed") || err_msg.contains("deserialize"),
            "Expected signature or parse error, got: {}",
            err_msg
        );
    }

    #[test]
    fn test_verify_wrong_key_fails() {
        let (signing_key, _) = test_keypair();
        let (_, wrong_verifying_key) = test_keypair(); // Different keypair

        let delta = DeltaUpdate {
            version: 3,
            added: vec![],
            modified: vec![],
            deleted: vec![1, 2, 3],
        };

        let delta_bytes = sign_delta(&delta, &signing_key);
        let wrong_pub_key = wrong_verifying_key.to_bytes();

        let result = verify_and_parse_delta(&delta_bytes, &wrong_pub_key);
        assert!(result.is_err());
    }

    #[test]
    fn test_verify_too_short_fails() {
        let pub_key = [0u8; 32];

        // Way too short
        let result = verify_and_parse_delta(&[0u8; 10], &pub_key);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("too small"));

        // Exactly 64 bytes (signature only, no payload)
        let result = verify_and_parse_delta(&[0u8; 64], &pub_key);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("too small"));
    }

    #[test]
    fn test_verify_empty_delta() {
        let (signing_key, verifying_key) = test_keypair();

        let delta = DeltaUpdate {
            version: 5,
            added: vec![],
            modified: vec![],
            deleted: vec![],
        };

        let delta_bytes = sign_delta(&delta, &signing_key);
        let pub_key_bytes = verifying_key.to_bytes();

        let parsed = verify_and_parse_delta(&delta_bytes, &pub_key_bytes).unwrap();
        assert_eq!(parsed.version, 5);
        assert!(parsed.added.is_empty());
        assert!(parsed.modified.is_empty());
        assert!(parsed.deleted.is_empty());
    }

    #[test]
    fn test_verify_complex_delta() {
        let (signing_key, verifying_key) = test_keypair();

        let delta = DeltaUpdate {
            version: 10,
            added: vec![
                sample_entry(0, "Samsung", "SM-S928B"),
                sample_entry(0, "Google", "Pixel 9"),
            ],
            modified: vec![sample_entry(42, "Xiaomi", "14 Ultra")],
            deleted: vec![100, 200, 300],
        };

        let delta_bytes = sign_delta(&delta, &signing_key);
        let pub_key_bytes = verifying_key.to_bytes();

        let parsed = verify_and_parse_delta(&delta_bytes, &pub_key_bytes).unwrap();
        assert_eq!(parsed.version, 10);
        assert_eq!(parsed.added.len(), 2);
        assert_eq!(parsed.modified.len(), 1);
        assert_eq!(parsed.modified[0].id, 42);
        assert_eq!(parsed.deleted, vec![100, 200, 300]);
    }

    // ─── apply_delta tests ──────────────────────────────────────────────────

    #[test]
    fn test_apply_delta_add_entries() {
        let db = DeviceDatabaseImpl::open_in_memory().unwrap();

        let delta = DeltaUpdate {
            version: 2,
            added: vec![
                sample_entry(0, "Samsung", "SM-S918B"),
                sample_entry(0, "Google", "Pixel 8 Pro"),
            ],
            modified: vec![],
            deleted: vec![],
        };

        apply_delta(&db, &delta).unwrap();

        assert_eq!(db.count().unwrap(), 2);
        assert_eq!(db.version().unwrap(), 2);
        assert!(db.model_exists("Samsung", "SM-S918B").unwrap());
        assert!(db.model_exists("Google", "Pixel 8 Pro").unwrap());
    }

    #[test]
    fn test_apply_delta_delete_entries() {
        let db = DeviceDatabaseImpl::open_in_memory().unwrap();

        // First insert some entries
        let id1 = db.insert_device(&sample_entry(0, "Samsung", "SM-S918B")).unwrap();
        let id2 = db.insert_device(&sample_entry(0, "Google", "Pixel 8")).unwrap();
        let _id3 = db.insert_device(&sample_entry(0, "Xiaomi", "14")).unwrap();

        assert_eq!(db.count().unwrap(), 3);

        // Delete two of them
        let delta = DeltaUpdate {
            version: 3,
            added: vec![],
            modified: vec![],
            deleted: vec![id1, id2],
        };

        apply_delta(&db, &delta).unwrap();

        assert_eq!(db.count().unwrap(), 1);
        assert_eq!(db.version().unwrap(), 3);
        assert!(!db.model_exists("Samsung", "SM-S918B").unwrap());
        assert!(!db.model_exists("Google", "Pixel 8").unwrap());
        assert!(db.model_exists("Xiaomi", "14").unwrap());
    }

    #[test]
    fn test_apply_delta_modify_entries() {
        let db = DeviceDatabaseImpl::open_in_memory().unwrap();

        // Insert an entry
        let id = db.insert_device(&sample_entry(0, "Samsung", "SM-S918B")).unwrap();
        assert_eq!(db.count().unwrap(), 1);

        // Modify it
        let mut modified_entry = sample_entry(id, "Samsung", "SM-S918B-Updated");
        modified_entry.version_release = "15".to_string();
        modified_entry.sdk_int = 35;

        let delta = DeltaUpdate {
            version: 4,
            added: vec![],
            modified: vec![modified_entry],
            deleted: vec![],
        };

        apply_delta(&db, &delta).unwrap();

        assert_eq!(db.count().unwrap(), 1);
        assert_eq!(db.version().unwrap(), 4);
        assert!(db.model_exists("Samsung", "SM-S918B-Updated").unwrap());
        assert!(!db.model_exists("Samsung", "SM-S918B").unwrap());
    }

    #[test]
    fn test_apply_delta_combined_operations() {
        let db = DeviceDatabaseImpl::open_in_memory().unwrap();

        // Insert initial entries
        let id1 = db.insert_device(&sample_entry(0, "Samsung", "SM-S918B")).unwrap();
        let id2 = db.insert_device(&sample_entry(0, "Google", "Pixel 8")).unwrap();
        assert_eq!(db.count().unwrap(), 2);

        // Apply a delta that adds, modifies, and deletes
        let mut modified = sample_entry(id1, "Samsung", "SM-S918B-v2");
        modified.security_patch = "2024-06-01".to_string();

        let delta = DeltaUpdate {
            version: 5,
            added: vec![sample_entry(0, "OnePlus", "12")],
            modified: vec![modified],
            deleted: vec![id2],
        };

        apply_delta(&db, &delta).unwrap();

        // Should have: Samsung (modified) + OnePlus (added) = 2
        // Google (deleted)
        assert_eq!(db.count().unwrap(), 2);
        assert_eq!(db.version().unwrap(), 5);
        assert!(db.model_exists("Samsung", "SM-S918B-v2").unwrap());
        assert!(db.model_exists("OnePlus", "12").unwrap());
        assert!(!db.model_exists("Google", "Pixel 8").unwrap());
    }

    // ─── End-to-end: sign + verify + apply ──────────────────────────────────

    #[test]
    fn test_end_to_end_signed_delta_apply() {
        let (signing_key, verifying_key) = test_keypair();
        let db = DeviceDatabaseImpl::open_in_memory().unwrap();

        // Create and sign a delta
        let delta = DeltaUpdate {
            version: 2,
            added: vec![
                sample_entry(0, "Samsung", "Galaxy S24"),
                sample_entry(0, "Google", "Pixel 9 Pro"),
            ],
            modified: vec![],
            deleted: vec![],
        };

        let delta_bytes = sign_delta(&delta, &signing_key);
        let pub_key_bytes = verifying_key.to_bytes();

        // Verify and parse
        let parsed = verify_and_parse_delta(&delta_bytes, &pub_key_bytes).unwrap();

        // Apply
        apply_delta(&db, &parsed).unwrap();

        assert_eq!(db.count().unwrap(), 2);
        assert_eq!(db.version().unwrap(), 2);
        assert!(db.model_exists("Samsung", "Galaxy S24").unwrap());
        assert!(db.model_exists("Google", "Pixel 9 Pro").unwrap());
    }
}
