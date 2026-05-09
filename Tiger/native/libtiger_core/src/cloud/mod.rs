//! Cloud sync module with end-to-end encryption.
//!
//! Provides E2E encrypted profile synchronization where the server never
//! has access to plaintext profile data. Uses Argon2id for key derivation
//! from user passphrase and vector clocks for conflict detection.
//!
//! Sub-modules:
//! - `e2e_sync`: E2E encryption/decryption for cloud upload/download
//! - `vector_clock`: Vector clock implementation for conflict detection

pub mod e2e_sync;
pub mod vector_clock;

use serde::{Deserialize, Serialize};

/// Cloud sync configuration.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CloudSyncConfig {
    /// Server endpoint URL.
    pub server_url: String,
    /// Whether sync is enabled.
    pub enabled: bool,
    /// Whether to use local-first mode (no auto-upload).
    pub local_first: bool,
    /// Profile IDs selected for sync (empty = all).
    pub selected_profiles: Vec<String>,
}

/// Conflict information when the same profile is modified on multiple devices.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConflict {
    /// Profile ID with conflict.
    pub profile_id: String,
    /// Local version timestamp.
    pub local_version: u64,
    /// Remote version timestamp.
    pub remote_version: u64,
    /// Device ID that made the remote change.
    pub remote_device_id: String,
}

/// Resolution strategy for sync conflicts.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ConflictResolution {
    /// Keep local version, discard remote.
    KeepLocal,
    /// Keep remote version, discard local.
    KeepRemote,
    /// Keep both as separate profiles.
    KeepBoth,
}
