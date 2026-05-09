//! Fingerprint generation module.
//!
//! Provides correlated device identity generation ensuring cross-field consistency.
//! All generated fingerprints are sourced from a real device database (10K+ entries)
//! to guarantee that field combinations actually exist in the wild.
//!
//! Sub-modules:
//! - `generator`: Main `FingerprintGenerator` implementation
//! - `imei`: IMEI generation with Luhn checksum and real TAC codes
//! - `mac`: MAC address generation with valid OUI prefixes
//! - `build_fp`: Build.FINGERPRINT string formatting
//! - `consistency`: Cross-field consistency validation
//! - `sim`: SIM operator data generation (MCC/MNC, phone number)

pub mod generator;
pub mod imei;
pub mod mac;
pub mod build_fp;
pub mod consistency;
pub mod sim;

use serde::{Deserialize, Serialize};
use crate::device_db::DeviceDatabase;

/// Constraints for fingerprint generation.
/// Users can specify partial constraints (e.g., brand only) and the generator
/// will fill in all remaining fields consistently.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct GenerateConstraints {
    /// Target brand (e.g., "Samsung", "Xiaomi", "Google")
    pub brand: Option<String>,
    /// Target model (e.g., "SM-S918B", "Pixel 8 Pro")
    pub model: Option<String>,
    /// Minimum Android SDK version
    pub min_sdk: Option<u32>,
    /// Maximum Android SDK version
    pub max_sdk: Option<u32>,
    /// Target year range (device release year)
    pub min_year: Option<u32>,
    pub max_year: Option<u32>,
    /// Screen resolution constraints
    pub width: Option<u32>,
    pub height: Option<u32>,
}

/// A complete, correlated device fingerprint where all fields are internally consistent.
/// Every field combination is guaranteed to exist in the real device database.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CorrelatedFingerprint {
    // Build.* fields
    pub brand: String,
    pub model: String,
    pub manufacturer: String,
    pub product: String,
    pub device: String,
    pub hardware: String,
    pub board: String,
    pub display: String,
    pub fingerprint: String,
    pub serial: String,
    pub host: String,
    pub id: String,
    pub tags: String,
    pub build_type: String,
    pub time: i64,
    pub bootloader: String,
    pub radio: String,
    pub user: String,
    pub cpu_abi: String,
    pub cpu_abi2: String,
    pub supported_abis: Vec<String>,
    pub supported_32_bit_abis: Vec<String>,
    pub supported_64_bit_abis: Vec<String>,

    // Version fields
    pub sdk_int: u32,
    pub release: String,
    pub security_patch: String,
    pub incremental: String,
    pub codename: String,
    pub base_os: String,

    // Identifiers
    pub imei_slot0: String,
    pub imei_slot1: String,
    pub meid: String,
    pub android_id: String,
    pub gsf_id: String,
    pub drm_id: Vec<u8>,

    // Advertising identifier
    pub gaid: String,

    // Network identifiers
    pub mac_wifi: String,
    pub mac_bluetooth: String,
    pub mac_ethernet: String,

    // SIM operator data
    pub sim_slot0: SimInfo,
    pub sim_slot1: Option<SimInfo>,

    // Display parameters
    pub screen_width: u32,
    pub screen_height: u32,
    pub density_dpi: u32,
    pub refresh_rate: f32,

    // Hardware info
    pub cpu_model: String,
    pub cpu_cores: u32,
    pub cpu_freq_mhz: u32,
    pub ram_mb: u64,
    pub storage_gb: u64,
    pub gpu_vendor: String,
    pub gpu_renderer: String,

    // Sensor profile
    pub sensors: Vec<SensorInfo>,

    // Camera profile
    pub cameras: Vec<CameraInfo>,
}

/// Sensor information matching a real device's sensor list.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SensorInfo {
    pub name: String,
    pub vendor: String,
    pub sensor_type: u32,
    pub resolution: f32,
    pub max_range: f32,
    pub power: f32,
}

/// Camera characteristics matching a real device.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CameraInfo {
    pub id: String,
    pub facing: CameraFacing,
    pub megapixels: f32,
    pub focal_length: f32,
    pub aperture: f32,
    pub sensor_width_mm: f32,
    pub sensor_height_mm: f32,
}

/// Camera facing direction.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum CameraFacing {
    Front,
    Back,
    External,
}

/// SIM card operator information for a single SIM slot.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SimInfo {
    /// Mobile Country Code (3 digits, e.g., "460" for China, "310" for USA)
    pub mcc: String,
    /// Mobile Network Code (2-3 digits, e.g., "01" for China Mobile)
    pub mnc: String,
    /// Operator display name (e.g., "China Mobile", "T-Mobile")
    pub operator_name: String,
    /// Phone number in international format (e.g., "+8613812345678")
    pub phone_number: String,
    /// ICCID (Integrated Circuit Card Identifier, 19-20 digits)
    pub iccid: String,
    /// IMSI (International Mobile Subscriber Identity, 15 digits: MCC+MNC+MSIN)
    pub imsi: String,
    /// SIM slot index (0 or 1)
    pub slot_index: u32,
}

/// Core trait for generating correlated device fingerprints.
///
/// Implementations must guarantee:
/// 1. All field combinations exist in the real device database
/// 2. IMEI passes Luhn checksum validation
/// 3. MAC addresses use valid OUI prefixes for the device brand
/// 4. Build.FINGERPRINT format matches `{brand}/{product}/{device}:{version}/{id}/{incremental}:{type}/{tags}`
/// 5. No cross-field contradictions (e.g., Samsung model with Xiaomi fingerprint)
pub trait FingerprintGenerator {
    /// Generate a complete correlated fingerprint satisfying the given constraints.
    fn generate(&self, constraints: &GenerateConstraints) -> anyhow::Result<CorrelatedFingerprint>;

    /// Validate that a fingerprint is internally consistent.
    /// Returns a list of inconsistency descriptions (empty = valid).
    fn validate_consistency(&self, fp: &CorrelatedFingerprint) -> Vec<String>;

    /// Generate a valid IMEI for the given TAC (Type Allocation Code, 8 digits).
    fn generate_imei(&self, tac: &str) -> anyhow::Result<String>;

    /// Generate a valid MAC address with the given OUI prefix.
    fn generate_mac(&self, oui: &str) -> anyhow::Result<String>;
}
