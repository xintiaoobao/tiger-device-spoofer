//! Data models for device database entries.
//!
//! Provides conversion between SQLite rows and Rust structs,
//! as well as helper types for the task-specified `GenerateConstraints`.

use serde::{Deserialize, Serialize};

use super::DeviceEntry;

/// Constraints for generating a device fingerprint.
///
/// Used by the fingerprint generator to select a matching device from the
/// database. All fields are optional — unset fields impose no constraint.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct GenerateConstraints {
    /// Filter by brand (exact match, case-insensitive).
    pub brand: Option<String>,
    /// Filter by model (partial match).
    pub model: Option<String>,
    /// Minimum Android SDK version (inclusive).
    pub min_sdk: Option<u32>,
    /// Maximum Android SDK version (inclusive).
    pub max_sdk: Option<u32>,
    /// Minimum device release year (inclusive).
    pub min_year: Option<u32>,
    /// Maximum device release year (inclusive).
    pub max_year: Option<u32>,
}

impl GenerateConstraints {
    /// Convert to a `DeviceQuery` for use with the database.
    pub fn to_device_query(&self) -> super::DeviceQuery {
        super::DeviceQuery {
            brand: self.brand.clone(),
            model: self.model.clone(),
            min_sdk: self.min_sdk,
            max_sdk: self.max_sdk,
            min_year: self.min_year,
            max_year: self.max_year,
            fts_query: None,
            limit: Some(1),
        }
    }
}

/// Summary information for a device entry (lightweight version for listings).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceEntrySummary {
    pub id: i64,
    pub brand: String,
    pub model: String,
    pub year: u32,
    pub sdk_int: u32,
    pub version_release: String,
}

impl From<&DeviceEntry> for DeviceEntrySummary {
    fn from(entry: &DeviceEntry) -> Self {
        Self {
            id: entry.id,
            brand: entry.brand.clone(),
            model: entry.model.clone(),
            year: entry.year,
            sdk_int: entry.sdk_int,
            version_release: entry.version_release.clone(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_generate_constraints_default() {
        let constraints = GenerateConstraints::default();
        assert!(constraints.brand.is_none());
        assert!(constraints.model.is_none());
        assert!(constraints.min_sdk.is_none());
        assert!(constraints.max_sdk.is_none());
        assert!(constraints.min_year.is_none());
        assert!(constraints.max_year.is_none());
    }

    #[test]
    fn test_generate_constraints_to_device_query() {
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            model: None,
            min_sdk: Some(33),
            max_sdk: Some(34),
            min_year: Some(2023),
            max_year: None,
        };

        let query = constraints.to_device_query();
        assert_eq!(query.brand, Some("Samsung".to_string()));
        assert_eq!(query.model, None);
        assert_eq!(query.min_sdk, Some(33));
        assert_eq!(query.max_sdk, Some(34));
        assert_eq!(query.min_year, Some(2023));
        assert_eq!(query.max_year, None);
        assert_eq!(query.limit, Some(1));
    }

    #[test]
    fn test_device_entry_summary_from() {
        let entry = super::super::DeviceEntry {
            id: 42,
            brand: "Google".to_string(),
            model: "Pixel 8".to_string(),
            manufacturer: "Google".to_string(),
            product: "shiba".to_string(),
            device: "shiba".to_string(),
            hardware: "tensor".to_string(),
            board: "zuma".to_string(),
            build_id: "AD1A.240405.003".to_string(),
            fingerprint: "google/shiba/shiba:14/AD1A.240405.003/11480754:user/release-keys".to_string(),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-04-05".to_string(),
            incremental: "11480754".to_string(),
            tac_codes: "35824011".to_string(),
            wifi_oui: "F4:F5:D8".to_string(),
            bt_oui: "F4:F5:D8".to_string(),
            screen_width: 1080,
            screen_height: 2400,
            density_dpi: 420,
            refresh_rate: 120.0,
            gpu_vendor: "ARM".to_string(),
            gpu_renderer: "Mali-G715".to_string(),
            sensors_json: "[]".to_string(),
            cameras_json: "[]".to_string(),
            fonts_json: "[]".to_string(),
            ua_template: "".to_string(),
            year: 2023,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Tensor G3".to_string(),
            cpu_cores: 9,
            cpu_freq_mhz: 2910,
            ram_mb: 8192,
            storage_gb: 128,
            bootloader: "slider.20240405.00".to_string(),
            radio: "".to_string(),
        };

        let summary = DeviceEntrySummary::from(&entry);
        assert_eq!(summary.id, 42);
        assert_eq!(summary.brand, "Google");
        assert_eq!(summary.model, "Pixel 8");
        assert_eq!(summary.year, 2023);
        assert_eq!(summary.sdk_int, 34);
        assert_eq!(summary.version_release, "14");
    }
}
