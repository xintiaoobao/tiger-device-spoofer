//! Feature extraction from CorrelatedFingerprint to model input tensor.
//!
//! Extracts numerical features for the ONNX model input:
//! - brand_id (categorical → integer encoding)
//! - model_year (inferred from SDK version)
//! - sdk_version
//! - screen_width, screen_height, density
//! - cpu_cores, ram_mb
//! - sensor_count
//! - camera_count
//! - consistency flags (binary features)
//!
//! This module is used when the ONNX model is loaded. For now, the rule-based
//! validator in `validator.rs` handles scoring directly.

use crate::fingerprint::CorrelatedFingerprint;
use crate::fingerprint::build_fp::validate_fingerprint_format;
use crate::fingerprint::imei::luhn_verify;
use crate::fingerprint::mac::{is_locally_administered, validate_mac_format};

/// Number of features extracted for the ONNX model input tensor.
pub const FEATURE_COUNT: usize = 16;

/// Extracted feature vector for ONNX model inference.
#[derive(Debug, Clone)]
pub struct FeatureVector {
    /// Raw feature values (normalized to 0.0-1.0 range for model input).
    pub values: [f32; FEATURE_COUNT],
    /// Feature names for debugging/logging.
    pub names: [&'static str; FEATURE_COUNT],
}

/// Known brand encodings (categorical → integer).
/// Top brands get stable IDs; unknown brands get ID 0.
fn encode_brand(brand: &str) -> u32 {
    match brand.to_lowercase().as_str() {
        "samsung" => 1,
        "google" | "pixel" => 2,
        "xiaomi" | "redmi" | "poco" => 3,
        "huawei" | "honor" => 4,
        "oppo" => 5,
        "vivo" => 6,
        "oneplus" => 7,
        "realme" => 8,
        "motorola" => 9,
        "sony" => 10,
        "lg" => 11,
        "nokia" => 12,
        "asus" => 13,
        "lenovo" => 14,
        "zte" => 15,
        _ => 0, // Unknown brand
    }
}

/// Extract features from a CorrelatedFingerprint for ONNX model input.
///
/// Features are normalized to approximately 0.0-1.0 range:
/// - Categorical features: encoded as integer / max_categories
/// - Numerical features: value / reasonable_max
/// - Binary features: 0.0 or 1.0
pub fn extract_features(fp: &CorrelatedFingerprint) -> FeatureVector {
    let values = [
        // Feature 0: brand_id (normalized)
        encode_brand(&fp.brand) as f32 / 16.0,
        // Feature 1: sdk_version (normalized to 29-35 range)
        (fp.sdk_int as f32 - 28.0) / 8.0,
        // Feature 2: screen_width (normalized)
        fp.screen_width as f32 / 3200.0,
        // Feature 3: screen_height (normalized)
        fp.screen_height as f32 / 3200.0,
        // Feature 4: density_dpi (normalized)
        fp.density_dpi as f32 / 640.0,
        // Feature 5: cpu_cores (normalized)
        fp.cpu_cores as f32 / 16.0,
        // Feature 6: ram_mb (normalized, log scale would be better but linear for now)
        fp.ram_mb as f32 / 32768.0,
        // Feature 7: sensor_count (normalized)
        fp.sensors.len() as f32 / 20.0,
        // Feature 8: camera_count (normalized)
        fp.cameras.len() as f32 / 6.0,
        // Feature 9: refresh_rate (normalized)
        fp.refresh_rate / 144.0,
        // Feature 10: storage_gb (normalized)
        fp.storage_gb as f32 / 1024.0,
        // Consistency flags (binary)
        // Feature 11: fingerprint format valid
        if validate_fingerprint_format(&fp.fingerprint) { 1.0 } else { 0.0 },
        // Feature 12: IMEI valid (slot0)
        if fp.imei_slot0.is_empty() || luhn_verify(&fp.imei_slot0) { 1.0 } else { 0.0 },
        // Feature 13: MAC valid and not locally-administered
        if fp.mac_wifi.is_empty()
            || (validate_mac_format(&fp.mac_wifi) && !is_locally_administered(&fp.mac_wifi))
        {
            1.0
        } else {
            0.0
        },
        // Feature 14: brand matches fingerprint prefix
        if fp.fingerprint.to_lowercase().starts_with(
            &format!("{}/", fp.brand.to_lowercase())
        ) {
            1.0
        } else {
            0.0
        },
        // Feature 15: cpu_freq_mhz (normalized)
        fp.cpu_freq_mhz as f32 / 4000.0,
    ];

    let names = [
        "brand_id",
        "sdk_version",
        "screen_width",
        "screen_height",
        "density_dpi",
        "cpu_cores",
        "ram_mb",
        "sensor_count",
        "camera_count",
        "refresh_rate",
        "storage_gb",
        "fingerprint_format_valid",
        "imei_valid",
        "mac_valid",
        "brand_matches_fp",
        "cpu_freq_mhz",
    ];

    FeatureVector { values, names }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fingerprint::{CameraFacing, CameraInfo, CorrelatedFingerprint, SensorInfo, SimInfo};

    fn make_test_fingerprint() -> CorrelatedFingerprint {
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
            host: "21DJ1A".to_string(),
            id: "UP1A.231005.007".to_string(),
            tags: "release-keys".to_string(),
            build_type: "user".to_string(),
            time: 1700000000,
            bootloader: "S918BXXS5CXA1".to_string(),
            radio: "S918BXXS5CXA1".to_string(),
            user: "android-build".to_string(),
            cpu_abi: "arm64-v8a".to_string(),
            cpu_abi2: "armeabi-v7a".to_string(),
            supported_abis: vec!["arm64-v8a".to_string()],
            supported_32_bit_abis: vec![],
            supported_64_bit_abis: vec!["arm64-v8a".to_string()],
            sdk_int: 34,
            release: "14".to_string(),
            security_patch: "2024-01-01".to_string(),
            incremental: "S918BXXS5CXA1".to_string(),
            codename: "REL".to_string(),
            base_os: String::new(),
            imei_slot0: "490154203237518".to_string(),
            imei_slot1: String::new(),
            meid: String::new(),
            android_id: "a1b2c3d4e5f67890".to_string(),
            gsf_id: "123".to_string(),
            drm_id: vec![0u8; 32],
            gaid: "550e8400-e29b-41d4-a716-446655440000".to_string(),
            mac_wifi: "9C:FC:01:A3:B2:C1".to_string(),
            mac_bluetooth: String::new(),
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
                    name: "Accelerometer".to_string(),
                    vendor: "STM".to_string(),
                    sensor_type: 1,
                    resolution: 0.0012,
                    max_range: 78.0,
                    power: 0.5,
                },
                SensorInfo {
                    name: "Gyroscope".to_string(),
                    vendor: "STM".to_string(),
                    sensor_type: 4,
                    resolution: 0.001,
                    max_range: 34.9,
                    power: 0.5,
                },
            ],
            cameras: vec![CameraInfo {
                id: "0".to_string(),
                facing: CameraFacing::Back,
                megapixels: 200.0,
                focal_length: 6.3,
                aperture: 1.7,
                sensor_width_mm: 9.6,
                sensor_height_mm: 7.2,
            }],
        }
    }

    #[test]
    fn test_extract_features_correct_count() {
        let fp = make_test_fingerprint();
        let features = extract_features(&fp);
        assert_eq!(features.values.len(), FEATURE_COUNT);
        assert_eq!(features.names.len(), FEATURE_COUNT);
    }

    #[test]
    fn test_extract_features_values_in_range() {
        let fp = make_test_fingerprint();
        let features = extract_features(&fp);

        for (i, &val) in features.values.iter().enumerate() {
            assert!(
                val >= 0.0 && val <= 2.0,
                "Feature '{}' (index {}) value {} is out of expected range [0, 2]",
                features.names[i],
                i,
                val
            );
        }
    }

    #[test]
    fn test_extract_features_brand_encoding() {
        assert_eq!(encode_brand("Samsung"), 1);
        assert_eq!(encode_brand("samsung"), 1);
        assert_eq!(encode_brand("Google"), 2);
        assert_eq!(encode_brand("Pixel"), 2);
        assert_eq!(encode_brand("Xiaomi"), 3);
        assert_eq!(encode_brand("Redmi"), 3);
        assert_eq!(encode_brand("POCO"), 3);
        assert_eq!(encode_brand("UnknownBrand"), 0);
    }

    #[test]
    fn test_extract_features_consistency_flags() {
        let fp = make_test_fingerprint();
        let features = extract_features(&fp);

        // Valid fingerprint should have all consistency flags = 1.0
        assert_eq!(features.values[11], 1.0, "fingerprint_format_valid");
        assert_eq!(features.values[12], 1.0, "imei_valid");
        assert_eq!(features.values[13], 1.0, "mac_valid");
        assert_eq!(features.values[14], 1.0, "brand_matches_fp");
    }

    #[test]
    fn test_extract_features_invalid_imei_flag() {
        let mut fp = make_test_fingerprint();
        fp.imei_slot0 = "123456789012345".to_string(); // Invalid Luhn

        let features = extract_features(&fp);
        assert_eq!(features.values[12], 0.0, "imei_valid should be 0 for invalid IMEI");
    }

    #[test]
    fn test_extract_features_invalid_mac_flag() {
        let mut fp = make_test_fingerprint();
        fp.mac_wifi = "02:FC:01:A3:B2:C1".to_string(); // Locally-administered

        let features = extract_features(&fp);
        assert_eq!(features.values[13], 0.0, "mac_valid should be 0 for LA MAC");
    }

    #[test]
    fn test_extract_features_brand_mismatch_flag() {
        let mut fp = make_test_fingerprint();
        fp.brand = "Xiaomi".to_string(); // Doesn't match "samsung/" in fingerprint

        let features = extract_features(&fp);
        assert_eq!(
            features.values[14], 0.0,
            "brand_matches_fp should be 0 for mismatched brand"
        );
    }
}
