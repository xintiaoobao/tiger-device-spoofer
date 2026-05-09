//! AI Validator implementation.
//!
//! Currently uses rule-based heuristics for fingerprint validation.
//! In production, this will load an ONNX model via the `ort` crate for
//! ML-based naturalness scoring. The rule-based approach serves as a
//! reliable fallback and baseline.
//!
//! ## Architecture
//!
//! The validator delegates to two sub-modules:
//! - `rules`: Rule-based consistency checks (8 checks covering SDK/year,
//!   brand, resolution, IMEI, MAC, fingerprint format, CPU cores, RAM)
//! - `features`: Feature extraction for future ONNX model input
//!
//! ## Score Calculation
//!
//! Start at 100, subtract per issue:
//! - Critical (severity 1.0): -15 points (brand mismatch, invalid IMEI/MAC/format)
//! - Moderate (severity 0.6): -10 points (SDK/year mismatch, LA MAC)
//! - Minor (severity 0.3): -5 points (unusual RAM, missing sensors, odd cores)

use crate::fingerprint::CorrelatedFingerprint;
use super::{AiValidator, SuspiciousField, ValidationResult};
use super::rules::{self, RuleViolation};
use super::features;

/// Rule-based AI Validator implementation.
///
/// In production, this struct will hold an `ort::Session` for ONNX inference.
/// For now, it implements comprehensive rule-based validation that checks:
///
/// 1. SDK version vs device year consistency
/// 2. Brand in fingerprint matches brand field
/// 3. Resolution matches known specs for the model (if in DeviceDB)
/// 4. IMEI format valid (15 digits, Luhn)
/// 5. MAC format valid (6 octets, not locally-administered)
/// 6. Build.FINGERPRINT format valid
/// 7. CPU cores plausible for the device tier (budget=4-6, mid=6-8, flagship=8-9)
/// 8. RAM plausible for the year (2020+=4GB+, 2022+=6GB+, 2024+=8GB+)
pub struct AiValidatorImpl {
    // In production: ort::Session for ONNX inference
    // For now: rule-based validation (model will be added later)
    version: String,
    ready: bool,
}

impl AiValidatorImpl {
    /// Initialize the AI Validator (placeholder for ONNX model loading).
    ///
    /// Currently initializes rule-based validation only.
    /// In production, this will load the embedded ONNX model file via `ort`.
    pub fn new() -> anyhow::Result<Self> {
        Ok(Self {
            version: "rules-v1".to_string(),
            ready: true,
        })
    }

    /// Create a validator with a specific version string (for testing).
    #[cfg(test)]
    pub fn with_version(version: &str) -> Self {
        Self {
            version: version.to_string(),
            ready: true,
        }
    }

    /// Perform rule-based validation and return the result.
    fn validate_rules(&self, fp: &CorrelatedFingerprint) -> ValidationResult {
        let violations = rules::check_all_rules(fp);
        let score = rules::calculate_score(&violations);
        let suspicious_fields = violations
            .into_iter()
            .map(violation_to_suspicious_field)
            .collect();

        ValidationResult {
            score,
            suspicious_fields,
        }
    }
}

impl Default for AiValidatorImpl {
    fn default() -> Self {
        Self::new().expect("Rule-based validator creation should never fail")
    }
}

impl AiValidator for AiValidatorImpl {
    fn validate(&self, fingerprint: &CorrelatedFingerprint) -> anyhow::Result<ValidationResult> {
        if !self.ready {
            anyhow::bail!("AI Validator is not ready");
        }

        // Extract features (for future ONNX model use and logging)
        let _feature_vector = features::extract_features(fingerprint);

        // For now, use rule-based validation exclusively.
        // TODO: When ONNX model is integrated, combine rule-based + model scores.
        Ok(self.validate_rules(fingerprint))
    }

    fn is_ready(&self) -> bool {
        self.ready
    }

    fn model_version(&self) -> &str {
        &self.version
    }
}

/// Convert a `RuleViolation` to a `SuspiciousField`.
fn violation_to_suspicious_field(violation: RuleViolation) -> SuspiciousField {
    SuspiciousField {
        field: violation.field,
        reason: violation.reason,
        severity: violation.severity.as_f32(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fingerprint::{CameraFacing, CameraInfo, CorrelatedFingerprint, SensorInfo, SimInfo};

    /// Create a fully valid Samsung Galaxy S23 Ultra fingerprint (should score 100).
    fn perfect_fingerprint() -> CorrelatedFingerprint {
        CorrelatedFingerprint {
            brand: "Samsung".to_string(),
            model: "SM-S918B".to_string(),
            manufacturer: "samsung".to_string(),
            product: "dm3q".to_string(),
            device: "dm3q".to_string(),
            hardware: "qcom".to_string(),
            board: "kalama".to_string(),
            display: "UP1A.231005.007".to_string(),
            fingerprint: "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys"
                .to_string(),
            serial: "R5CT12ABC34".to_string(),
            host: "dm3q.runprod.svc".to_string(),
            id: "UP1A.231005.007".to_string(),
            tags: "release-keys".to_string(),
            build_type: "user".to_string(),
            time: 1700000000,
            bootloader: "S918BXXS5CXA1".to_string(),
            radio: "S918BXXS5CXA1".to_string(),
            user: "android-build".to_string(),
            cpu_abi: "arm64-v8a".to_string(),
            cpu_abi2: "armeabi-v7a".to_string(),
            supported_abis: vec!["arm64-v8a".to_string(), "armeabi-v7a".to_string()],
            supported_32_bit_abis: vec!["armeabi-v7a".to_string()],
            supported_64_bit_abis: vec!["arm64-v8a".to_string()],
            sdk_int: 34,
            release: "14".to_string(),
            security_patch: "2024-01-01".to_string(),
            incremental: "S918BXXS5CXA1".to_string(),
            codename: "REL".to_string(),
            base_os: String::new(),
            imei_slot0: "490154203237518".to_string(),
            imei_slot1: "353588410557523".to_string(),
            meid: String::new(),
            android_id: "a1b2c3d4e5f67890".to_string(),
            gsf_id: "1234567890123456789".to_string(),
            drm_id: vec![0u8; 32],
            gaid: "550e8400-e29b-41d4-a716-446655440000".to_string(),
            mac_wifi: "9C:FC:01:A3:B2:C1".to_string(),
            mac_bluetooth: "9C:FC:01:D4:E5:F6".to_string(),
            mac_ethernet: "9C:FC:01:12:34:56".to_string(),
            sim_slot0: SimInfo {
                mcc: "460".to_string(),
                mnc: "00".to_string(),
                operator_name: "China Mobile".to_string(),
                phone_number: "+8613812345678".to_string(),
                iccid: "89860012345678901234".to_string(),
                imsi: "460001234567890".to_string(),
                slot_index: 0,
            },
            sim_slot1: None,
            screen_width: 1440,
            screen_height: 3088,
            density_dpi: 560,
            refresh_rate: 120.0,
            cpu_model: "Snapdragon 8 Gen 2".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 3200,
            ram_mb: 12288,
            storage_gb: 256,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno (TM) 740".to_string(),
            sensors: vec![
                SensorInfo {
                    name: "LSM6DSO Accelerometer".to_string(),
                    vendor: "STM".to_string(),
                    sensor_type: 1,
                    resolution: 0.0012,
                    max_range: 78.4532,
                    power: 0.5,
                },
            ],
            cameras: vec![
                CameraInfo {
                    id: "0".to_string(),
                    facing: CameraFacing::Back,
                    megapixels: 200.0,
                    focal_length: 6.3,
                    aperture: 1.7,
                    sensor_width_mm: 9.6,
                    sensor_height_mm: 7.2,
                },
            ],
        }
    }

    /// Create a fingerprint with many issues that should score very low.
    fn bad_fingerprint() -> CorrelatedFingerprint {
        CorrelatedFingerprint {
            brand: "Xiaomi".to_string(), // Mismatch: brand says Xiaomi but fp says samsung
            model: "FakeModel".to_string(),
            manufacturer: "xiaomi".to_string(),
            product: "dm3q".to_string(),
            device: "dm3q".to_string(),
            hardware: "qcom".to_string(),
            board: "kalama".to_string(),
            display: "UP1A.231005.007".to_string(),
            fingerprint: "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys"
                .to_string(),
            serial: "FAKE123".to_string(),
            host: "fake.host".to_string(),
            id: "UP1A.231005.007".to_string(),
            tags: "release-keys".to_string(),
            build_type: "user".to_string(),
            time: 1700000000,
            bootloader: "unknown".to_string(),
            radio: String::new(),
            user: "android-build".to_string(),
            cpu_abi: "arm64-v8a".to_string(),
            cpu_abi2: "armeabi-v7a".to_string(),
            supported_abis: vec!["arm64-v8a".to_string()],
            supported_32_bit_abis: vec!["armeabi-v7a".to_string()],
            supported_64_bit_abis: vec!["arm64-v8a".to_string()],
            sdk_int: 30,                   // Mismatch: SDK 30 but release "14"
            release: "14".to_string(),
            security_patch: "2024-01-01".to_string(),
            incremental: "S918BXXS5CXA1".to_string(),
            codename: "REL".to_string(),
            base_os: String::new(),
            imei_slot0: "123456789012345".to_string(), // Invalid Luhn
            imei_slot1: "987654321098765".to_string(), // Invalid Luhn
            meid: String::new(),
            android_id: "deadbeef12345678".to_string(),
            gsf_id: "9876543210987654321".to_string(),
            drm_id: vec![0u8; 32],
            gaid: "invalid-gaid".to_string(),
            mac_wifi: "invalid-mac".to_string(),            // Invalid format
            mac_bluetooth: "9E:FC:01:D4:E5:F6".to_string(), // LA bit set
            mac_ethernet: String::new(),
            sim_slot0: SimInfo {
                mcc: "460".to_string(),
                mnc: "00".to_string(),
                operator_name: "China Mobile".to_string(),
                phone_number: "+8613812345678".to_string(),
                iccid: "89860012345678901234".to_string(),
                imsi: "460001234567890".to_string(),
                slot_index: 0,
            },
            sim_slot1: None,
            screen_width: 0,  // Zero resolution
            screen_height: 0,
            density_dpi: 560,
            refresh_rate: 120.0,
            cpu_model: "Unknown".to_string(),
            cpu_cores: 0,    // Zero cores
            cpu_freq_mhz: 0,
            ram_mb: 512,     // Below minimum
            storage_gb: 256,
            gpu_vendor: "Unknown".to_string(),
            gpu_renderer: "Unknown".to_string(),
            sensors: vec![],  // No sensors
            cameras: vec![],
        }
    }

    // ─── Validator creation tests ───────────────────────────────────────────

    #[test]
    fn test_validator_creation_succeeds() {
        let validator = AiValidatorImpl::new();
        assert!(validator.is_ok());
    }

    #[test]
    fn test_validator_is_ready() {
        let validator = AiValidatorImpl::new().unwrap();
        assert!(validator.is_ready());
    }

    #[test]
    fn test_validator_version() {
        let validator = AiValidatorImpl::new().unwrap();
        assert_eq!(validator.model_version(), "rules-v1");
    }

    #[test]
    fn test_validator_default() {
        let validator = AiValidatorImpl::default();
        assert!(validator.is_ready());
    }

    // ─── Perfect fingerprint tests ──────────────────────────────────────────

    #[test]
    fn test_perfect_fingerprint_scores_100() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = perfect_fingerprint();
        let result = validator.validate(&fp).unwrap();

        assert_eq!(
            result.score, 100,
            "Perfect fingerprint should score 100, got {}. Issues: {:?}",
            result.score,
            result.suspicious_fields.iter().map(|f| &f.reason).collect::<Vec<_>>()
        );
    }

    #[test]
    fn test_perfect_fingerprint_no_suspicious_fields() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = perfect_fingerprint();
        let result = validator.validate(&fp).unwrap();

        assert!(
            result.suspicious_fields.is_empty(),
            "Perfect fingerprint should have no suspicious fields, got: {:?}",
            result.suspicious_fields
        );
    }

    // ─── Bad fingerprint tests ──────────────────────────────────────────────

    #[test]
    fn test_bad_fingerprint_scores_low() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = bad_fingerprint();
        let result = validator.validate(&fp).unwrap();

        assert!(
            result.score < 30,
            "Bad fingerprint should score below 30, got {}",
            result.score
        );
    }

    #[test]
    fn test_bad_fingerprint_has_many_suspicious_fields() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = bad_fingerprint();
        let result = validator.validate(&fp).unwrap();

        assert!(
            result.suspicious_fields.len() >= 5,
            "Expected at least 5 suspicious fields, got {}",
            result.suspicious_fields.len()
        );
    }

    // ─── Individual check tests ─────────────────────────────────────────────

    #[test]
    fn test_brand_mismatch_deducts_15() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "Xiaomi".to_string();

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 85); // 100 - 15
        assert!(result.suspicious_fields.iter().any(|f| f.field == "fingerprint"));
    }

    #[test]
    fn test_invalid_imei_deducts_15() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.imei_slot0 = "123456789012345".to_string();

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 85); // 100 - 15
        assert!(result.suspicious_fields.iter().any(|f| f.field == "imei_slot0"));
    }

    #[test]
    fn test_sdk_version_mismatch_deducts_10() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.sdk_int = 30; // SDK 30 != release "14" (expected SDK 34)

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 90); // 100 - 10
        assert!(result.suspicious_fields.iter().any(|f| f.field == "sdk_int"));
    }

    #[test]
    fn test_zero_resolution_deducts_15() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.screen_width = 0;
        fp.screen_height = 0;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 85); // 100 - 15
        assert!(result.suspicious_fields.iter().any(|f| f.field == "screen_resolution"));
    }

    #[test]
    fn test_invalid_mac_format_deducts_15() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.mac_wifi = "not-a-mac".to_string();

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 85); // 100 - 15
        assert!(result.suspicious_fields.iter().any(|f| f.field == "mac_wifi"));
    }

    #[test]
    fn test_locally_administered_mac_deducts_10() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        // 0x9E has LA bit set (0x9E & 0x02 = 0x02 != 0)
        fp.mac_wifi = "9E:FC:01:A3:B2:C1".to_string();

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 90); // 100 - 10
        assert!(result.suspicious_fields.iter().any(|f| f.field == "mac_wifi"));
    }

    #[test]
    fn test_invalid_fingerprint_format_deducts_15() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "notaformat".to_string();
        fp.fingerprint = "not-a-valid-fingerprint-format".to_string();

        let result = validator.validate(&fp).unwrap();
        // Brand mismatch (-15) + invalid format (-15) = -30
        assert!(result.score <= 70);
        assert!(result.suspicious_fields.iter().any(|f| f.field == "fingerprint"));
    }

    #[test]
    fn test_no_sensors_deducts_5() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.sensors.clear();

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 95); // 100 - 5
        assert!(result.suspicious_fields.iter().any(|f| f.field == "sensors"));
    }

    #[test]
    fn test_zero_cpu_cores_deducts_5() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.cpu_cores = 0;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 95); // 100 - 5
        assert!(result.suspicious_fields.iter().any(|f| f.field == "cpu_cores"));
    }

    #[test]
    fn test_excessive_cpu_cores_deducts_5() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.cpu_cores = 64;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 95); // 100 - 5
        assert!(result.suspicious_fields.iter().any(|f| f.field == "cpu_cores"));
    }

    #[test]
    fn test_low_ram_deducts_5() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.ram_mb = 512;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 95); // 100 - 5
        assert!(result.suspicious_fields.iter().any(|f| f.field == "ram_mb"));
    }

    #[test]
    fn test_excessive_ram_deducts_5() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.ram_mb = 65536;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 95); // 100 - 5
        assert!(result.suspicious_fields.iter().any(|f| f.field == "ram_mb"));
    }

    // ─── Combined issue tests ───────────────────────────────────────────────

    #[test]
    fn test_multiple_minor_issues_accumulate() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.sensors.clear(); // -5
        fp.cpu_cores = 0;   // -5
        fp.ram_mb = 256;    // -5

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 85); // 100 - 5 - 5 - 5
        assert_eq!(result.suspicious_fields.len(), 3);
    }

    #[test]
    fn test_critical_plus_minor_issues() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "Xiaomi".to_string(); // -15 (critical)
        fp.sensors.clear();              // -5 (minor)

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.score, 80); // 100 - 15 - 5
    }

    #[test]
    fn test_score_floors_at_zero() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = bad_fingerprint();
        let result = validator.validate(&fp).unwrap();

        // Score should be 0 (many issues totaling > 100 deduction)
        assert_eq!(result.score, 0);
    }

    // ─── Edge case tests ────────────────────────────────────────────────────

    #[test]
    fn test_empty_imei_not_flagged() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.imei_slot0 = String::new();
        fp.imei_slot1 = String::new();

        let result = validator.validate(&fp).unwrap();
        assert!(!result.suspicious_fields.iter().any(|f| f.field.starts_with("imei")));
    }

    #[test]
    fn test_empty_mac_not_flagged() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.mac_wifi = String::new();
        fp.mac_bluetooth = String::new();

        let result = validator.validate(&fp).unwrap();
        assert!(!result.suspicious_fields.iter().any(|f| f.field.starts_with("mac")));
    }

    #[test]
    fn test_score_never_exceeds_100() {
        let validator = AiValidatorImpl::new().unwrap();
        let fp = perfect_fingerprint();
        let result = validator.validate(&fp).unwrap();
        assert!(result.score <= 100);
    }

    // ─── Real device fingerprint tests ──────────────────────────────────────

    #[test]
    fn test_google_pixel_8_pro_scores_high() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "google".to_string();
        fp.model = "Pixel 8 Pro".to_string();
        fp.product = "husky".to_string();
        fp.device = "husky".to_string();
        fp.fingerprint =
            "google/husky/husky:14/AD1A.240405.003/11480754:user/release-keys".to_string();
        fp.cpu_cores = 9;
        fp.ram_mb = 12288;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(
            result.score, 100,
            "Google Pixel 8 Pro should score 100, got {}. Issues: {:?}",
            result.score,
            result.suspicious_fields
        );
    }

    #[test]
    fn test_xiaomi_14_scores_high() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "Xiaomi".to_string();
        fp.model = "2311DRK48C".to_string();
        fp.product = "houji".to_string();
        fp.device = "houji".to_string();
        fp.fingerprint = "Xiaomi/houji/houji:14/UKQ1.231003.002/V816.0.5.0.UNCCNXM:user/release-keys".to_string();
        fp.cpu_cores = 8;
        fp.ram_mb = 12288;

        let result = validator.validate(&fp).unwrap();
        assert_eq!(
            result.score, 100,
            "Xiaomi 14 should score 100, got {}. Issues: {:?}",
            result.score,
            result.suspicious_fields
        );
    }

    // ─── Severity value tests ───────────────────────────────────────────────

    #[test]
    fn test_critical_severity_is_1_0() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.brand = "Xiaomi".to_string(); // Critical: brand mismatch

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.suspicious_fields[0].severity, 1.0);
    }

    #[test]
    fn test_moderate_severity_is_0_6() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.sdk_int = 30; // Moderate: SDK/release mismatch

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.suspicious_fields[0].severity, 0.6);
    }

    #[test]
    fn test_minor_severity_is_0_3() {
        let validator = AiValidatorImpl::new().unwrap();
        let mut fp = perfect_fingerprint();
        fp.sensors.clear(); // Minor: no sensors

        let result = validator.validate(&fp).unwrap();
        assert_eq!(result.suspicious_fields[0].severity, 0.3);
    }
}
