//! Device Database module.
//!
//! Provides access to a SQLite database containing 10,000+ real device fingerprints.
//! Supports full-text search (FTS5), differential updates with Ed25519 signature
//! verification, and query-by-constraints for fingerprint generation.
//!
//! Sub-modules:
//! - `sqlite`: SQLite wrapper with FTS5 search
//! - `sync`: Differential update with Ed25519 verification
//! - `models`: Data models for device entries

pub mod sqlite;
pub mod sync;
pub mod models;

pub use models::GenerateConstraints;
pub use sqlite::DeviceDatabaseImpl;

use serde::{Deserialize, Serialize};

/// A device entry from the real device database.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceEntry {
    /// Unique entry ID in the database.
    pub id: i64,
    /// Device brand (e.g., "Samsung", "Xiaomi", "Google").
    pub brand: String,
    /// Device model (e.g., "SM-S918B", "Pixel 8 Pro").
    pub model: String,
    /// Manufacturer name.
    pub manufacturer: String,
    /// Product codename.
    pub product: String,
    /// Device codename.
    pub device: String,
    /// Hardware platform.
    pub hardware: String,
    /// Board name.
    pub board: String,
    /// Release year.
    pub year: u32,
    /// Android SDK version.
    pub sdk_int: u32,
    /// Android version string (e.g., "14", "13").
    pub version_release: String,
    /// Security patch date (e.g., "2024-01-05").
    pub security_patch: String,
    /// Build incremental.
    pub incremental: String,
    /// Build ID.
    pub build_id: String,
    /// Build type (e.g., "user", "userdebug").
    pub build_type: String,
    /// Build tags (e.g., "release-keys").
    pub tags: String,
    /// Full Build.FINGERPRINT string.
    pub fingerprint: String,
    /// Known TAC codes for this model (comma-separated).
    pub tac_codes: String,
    /// Known OUI prefixes for WiFi (comma-separated).
    pub wifi_oui: String,
    /// Known OUI prefixes for Bluetooth (comma-separated).
    pub bt_oui: String,
    /// Screen width in pixels.
    pub screen_width: u32,
    /// Screen height in pixels.
    pub screen_height: u32,
    /// Screen density DPI.
    pub density_dpi: u32,
    /// Refresh rate in Hz.
    pub refresh_rate: f32,
    /// CPU model name.
    pub cpu_model: String,
    /// Number of CPU cores.
    pub cpu_cores: u32,
    /// CPU max frequency in MHz.
    pub cpu_freq_mhz: u32,
    /// RAM in MB.
    pub ram_mb: u64,
    /// Storage in GB.
    pub storage_gb: u64,
    /// GPU vendor.
    pub gpu_vendor: String,
    /// GPU renderer string.
    pub gpu_renderer: String,
    /// Sensor list as JSON array.
    pub sensors_json: String,
    /// Camera list as JSON array.
    pub cameras_json: String,
    /// Font list as JSON array.
    pub fonts_json: String,
    /// User-Agent template.
    pub ua_template: String,
    /// Bootloader version.
    pub bootloader: String,
    /// Radio/baseband version.
    pub radio: String,
}

/// Query constraints for searching the device database.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct DeviceQuery {
    /// Filter by brand.
    pub brand: Option<String>,
    /// Filter by model (partial match).
    pub model: Option<String>,
    /// Filter by minimum SDK version.
    pub min_sdk: Option<u32>,
    /// Filter by maximum SDK version.
    pub max_sdk: Option<u32>,
    /// Filter by minimum release year.
    pub min_year: Option<u32>,
    /// Filter by maximum release year.
    pub max_year: Option<u32>,
    /// Full-text search query.
    pub fts_query: Option<String>,
    /// Maximum number of results.
    pub limit: Option<u32>,
}

/// Core trait for the device fingerprint database.
///
/// Provides read access to 10,000+ real device fingerprints for use in
/// correlated fingerprint generation. Supports full-text search and
/// differential cloud updates.
pub trait DeviceDatabase: Send + Sync {
    /// Query devices matching the given constraints.
    fn query_matching(&self, query: &DeviceQuery) -> anyhow::Result<Vec<DeviceEntry>>;

    /// Find devices by model name (partial match, FTS5).
    fn find_by_model(&self, model_query: &str) -> anyhow::Result<Vec<DeviceEntry>>;

    /// Get a random device entry (optionally filtered by brand).
    fn random_device(&self, brand: Option<&str>) -> anyhow::Result<DeviceEntry>;

    /// Check if a specific brand/model combination exists in the database.
    fn model_exists(&self, brand: &str, model: &str) -> anyhow::Result<bool>;

    /// Get the total number of device entries.
    fn count(&self) -> anyhow::Result<u64>;

    /// Get the database version (for update tracking).
    fn version(&self) -> anyhow::Result<u64>;
}
