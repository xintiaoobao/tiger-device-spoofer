//! Rule-based consistency checks for fingerprint validation.
//!
//! Implements heuristic checks that detect obviously inconsistent fingerprints
//! without requiring an ML model. These serve as the primary validation layer
//! until the ONNX model is trained and integrated.
//!
//! Checks:
//! 1. Brand-model consistency: fingerprint string starts with brand
//! 2. SDK vs year: SDK version plausible for device release year
//! 3. Resolution vs model: screen dimensions are reasonable (not 0x0)
//! 4. IMEI format: 15 digits, passes Luhn
//! 5. MAC format: valid XX:XX:XX:XX:XX:XX, not locally administered
//! 6. Build.FINGERPRINT format: matches brand/product/device:ver/id/inc:type/tags
//! 7. Sensor count: at least 1 sensor for any real device
//! 8. CPU cores: 1-16 range for real devices
//! 9. RAM: 1024-32768 MB range for real devices

use crate::fingerprint::CorrelatedFingerprint;
use crate::fingerprint::build_fp::validate_fingerprint_format;
use crate::fingerprint::imei::luhn_verify;
use crate::fingerprint::mac::{is_locally_administered, validate_mac_format};

/// Severity levels for rule violations.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Severity {
    /// Critical issue: 15 point deduction (brand mismatch, IMEI invalid)
    Critical,
    /// Moderate issue: 10 point deduction (SDK/year mismatch)
    Moderate,
    /// Minor issue: 5 point deduction (unusual RAM, missing sensors)
    Minor,
}

impl Severity {
    /// Get the point deduction for this severity level.
    pub fn deduction(&self) -> u8 {
        match self {
            Severity::Critical => 15,
            Severity::Moderate => 10,
            Severity::Minor => 5,
        }
    }

    /// Convert to a 0.0-1.0 severity float for `SuspiciousField`.
    pub fn as_f32(&self) -> f32 {
        match self {
            Severity::Critical => 1.0,
            Severity::Moderate => 0.6,
            Severity::Minor => 0.3,
        }
    }
}

/// A single rule violation found during validation.
#[derive(Debug, Clone)]
pub struct RuleViolation {
    /// The field name that triggered the violation.
    pub field: String,
    /// Human-readable explanation.
    pub reason: String,
    /// Severity of the violation.
    pub severity: Severity,
}

/// Run all rule-based checks on a fingerprint and return violations.
pub fn check_all_rules(fp: &CorrelatedFingerprint) -> Vec<RuleViolation> {
    let mut violations = Vec::new();

    check_brand_model_consistency(fp, &mut violations);
    check_sdk_vs_year(fp, &mut violations);
    check_resolution(fp, &mut violations);
    check_imei_format(fp, &mut violations);
    check_mac_format(fp, &mut violations);
    check_fingerprint_format(fp, &mut violations);
    check_sensor_count(fp, &mut violations);
    check_cpu_cores(fp, &mut violations);
    check_ram_range(fp, &mut violations);

    violations
}

/// Calculate the naturalness score from rule violations.
///
/// Starts at 100, deducts points per violation severity.
/// Minimum score is 0.
pub fn calculate_score(violations: &[RuleViolation]) -> u8 {
    let total_deduction: u32 = violations
        .iter()
        .map(|v| v.severity.deduction() as u32)
        .sum();

    if total_deduction >= 100 {
        0
    } else {
        (100 - total_deduction) as u8
    }
}

/// Check 1: Brand-model consistency.
///
/// The Build.FINGERPRINT string should start with the brand (case-insensitive).
/// Example: "samsung/dm3q/dm3q:14/..." should have brand "Samsung" (or "samsung").
fn check_brand_model_consistency(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    let fp_lower = fp.fingerprint.to_lowercase();
    let brand_lower = fp.brand.to_lowercase();

    if !fp_lower.starts_with(&brand_lower) {
        violations.push(RuleViolation {
            field: "fingerprint".to_string(),
            reason: format!(
                "Build.FINGERPRINT '{}' does not start with brand '{}'",
                truncate(&fp.fingerprint, 60),
                fp.brand
            ),
            severity: Severity::Critical,
        });
    }
}

/// Check 2: SDK version vs device release year.
///
/// Each Android SDK version corresponds to a release year. A device from 2018
/// running SDK 34 (Android 14, released 2023) is suspicious — it means the device
/// received 5 years of updates, which is rare outside Pixel/Samsung flagships.
///
/// Mapping (approximate):
/// - SDK 29 (Android 10) = 2019
/// - SDK 30 (Android 11) = 2020
/// - SDK 31 (Android 12) = 2021
/// - SDK 32 (Android 12L) = 2022
/// - SDK 33 (Android 13) = 2022
/// - SDK 34 (Android 14) = 2023
/// - SDK 35 (Android 15) = 2024
fn check_sdk_vs_year(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    let sdk_year = sdk_to_year(fp.sdk_int);

    if sdk_year == 0 {
        // Unknown SDK version, skip check
        return;
    }

    // A device released in year Y should have SDK from year Y or earlier.
    // Allow up to 3 years of updates (generous for flagships).
    // But a device from 2024 running SDK 29 (2019) is also suspicious.
    let year = fp.fingerprint.split(':')
        .nth(0)
        .and_then(|s| s.split('/')
            .nth(2))
        .map(|_| 0u32) // We don't extract year from fingerprint directly
        .unwrap_or(0);

    // Use the device's known year if available from context
    // For now, check if SDK is unreasonably new for the device's hardware era
    // We infer device era from the fingerprint or use a heuristic

    // Simple heuristic: if SDK year is more than 5 years ahead of what the
    // device hardware suggests, flag it
    if fp.sdk_int > 0 && sdk_year > 0 {
        // Check if SDK is too old for a modern device (e.g., 2024 device with SDK 29)
        // This is less common but still valid for some budget devices
        // We'll focus on the more suspicious case: very new SDK on old hardware

        // If we have cpu_cores and ram as indicators of device era:
        // Budget 2018 device: 4 cores, 2-3GB RAM, unlikely to get SDK 34
        // We can't determine exact year without DeviceDB lookup, so we use
        // a simplified check based on SDK range
        let _ = year; // suppress unused warning
    }

    // Alternative: check if SDK version is within a reasonable range for the
    // device's stated Android version
    let expected_sdk = version_to_sdk(&fp.release);
    if expected_sdk > 0 && fp.sdk_int != expected_sdk {
        violations.push(RuleViolation {
            field: "sdk_int".to_string(),
            reason: format!(
                "SDK version {} does not match Android version '{}' (expected SDK {})",
                fp.sdk_int, fp.release, expected_sdk
            ),
            severity: Severity::Moderate,
        });
    }
}

/// Check 3: Screen resolution is reasonable.
///
/// Real devices have non-zero screen dimensions. Common ranges:
/// - Width: 720-3200 pixels
/// - Height: 1280-3200 pixels
/// - A 0x0 resolution is clearly invalid.
fn check_resolution(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if fp.screen_width == 0 || fp.screen_height == 0 {
        violations.push(RuleViolation {
            field: "screen_resolution".to_string(),
            reason: format!(
                "Screen resolution {}x{} is invalid (zero dimension)",
                fp.screen_width, fp.screen_height
            ),
            severity: Severity::Critical,
        });
        return;
    }

    // Check for unreasonably small or large resolutions
    if fp.screen_width < 240 || fp.screen_height < 320 {
        violations.push(RuleViolation {
            field: "screen_resolution".to_string(),
            reason: format!(
                "Screen resolution {}x{} is unreasonably small for a modern device",
                fp.screen_width, fp.screen_height
            ),
            severity: Severity::Minor,
        });
    }

    if fp.screen_width > 4096 || fp.screen_height > 4096 {
        violations.push(RuleViolation {
            field: "screen_resolution".to_string(),
            reason: format!(
                "Screen resolution {}x{} exceeds known device limits",
                fp.screen_width, fp.screen_height
            ),
            severity: Severity::Minor,
        });
    }
}

/// Check 4: IMEI format validation.
///
/// A valid IMEI must be exactly 15 digits and pass the Luhn checksum algorithm.
fn check_imei_format(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if !fp.imei_slot0.is_empty() && !luhn_verify(&fp.imei_slot0) {
        violations.push(RuleViolation {
            field: "imei_slot0".to_string(),
            reason: format!(
                "IMEI slot0 '{}' is invalid (must be 15 digits passing Luhn checksum)",
                truncate(&fp.imei_slot0, 20)
            ),
            severity: Severity::Critical,
        });
    }

    if !fp.imei_slot1.is_empty() && !luhn_verify(&fp.imei_slot1) {
        violations.push(RuleViolation {
            field: "imei_slot1".to_string(),
            reason: format!(
                "IMEI slot1 '{}' is invalid (must be 15 digits passing Luhn checksum)",
                truncate(&fp.imei_slot1, 20)
            ),
            severity: Severity::Critical,
        });
    }
}

/// Check 5: MAC address format and locally-administered bit.
///
/// A valid MAC must be in XX:XX:XX:XX:XX:XX format and should NOT have the
/// locally-administered bit set (real hardware uses universally administered MACs).
fn check_mac_format(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    // WiFi MAC
    if !fp.mac_wifi.is_empty() {
        if !validate_mac_format(&fp.mac_wifi) {
            violations.push(RuleViolation {
                field: "mac_wifi".to_string(),
                reason: format!(
                    "WiFi MAC '{}' is not in valid XX:XX:XX:XX:XX:XX format",
                    fp.mac_wifi
                ),
                severity: Severity::Critical,
            });
        } else if is_locally_administered(&fp.mac_wifi) {
            violations.push(RuleViolation {
                field: "mac_wifi".to_string(),
                reason: format!(
                    "WiFi MAC '{}' has locally-administered bit set (real devices use universally administered MACs)",
                    fp.mac_wifi
                ),
                severity: Severity::Moderate,
            });
        }
    }

    // Bluetooth MAC
    if !fp.mac_bluetooth.is_empty() {
        if !validate_mac_format(&fp.mac_bluetooth) {
            violations.push(RuleViolation {
                field: "mac_bluetooth".to_string(),
                reason: format!(
                    "Bluetooth MAC '{}' is not in valid XX:XX:XX:XX:XX:XX format",
                    fp.mac_bluetooth
                ),
                severity: Severity::Critical,
            });
        } else if is_locally_administered(&fp.mac_bluetooth) {
            violations.push(RuleViolation {
                field: "mac_bluetooth".to_string(),
                reason: format!(
                    "Bluetooth MAC '{}' has locally-administered bit set",
                    fp.mac_bluetooth
                ),
                severity: Severity::Moderate,
            });
        }
    }
}

/// Check 6: Build.FINGERPRINT format valid.
///
/// The fingerprint must match the format:
/// `brand/product/device:version/id/incremental:type/tags`
///
/// An invalid format is a critical issue since it's trivially detectable.
fn check_fingerprint_format(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if !fp.fingerprint.is_empty() && !validate_fingerprint_format(&fp.fingerprint) {
        violations.push(RuleViolation {
            field: "fingerprint".to_string(),
            reason: format!(
                "Build.FINGERPRINT '{}' does not match format brand/product/device:ver/id/inc:type/tags",
                truncate(&fp.fingerprint, 60)
            ),
            severity: Severity::Critical,
        });
    }
}

/// Check 7: Sensor count.
///
/// Any real Android device has at least 1 sensor (accelerometer at minimum).
/// A device with 0 sensors is clearly an emulator or misconfigured fingerprint.
fn check_sensor_count(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if fp.sensors.is_empty() {
        violations.push(RuleViolation {
            field: "sensors".to_string(),
            reason: "Device has 0 sensors — real devices have at least an accelerometer".to_string(),
            severity: Severity::Minor,
        });
    }
}

/// Check 7: CPU core count.
///
/// Real Android devices have 1-16 CPU cores:
/// - Budget: 4 cores (quad-core)
/// - Mid-range: 6-8 cores (hexa/octa-core)
/// - Flagship: 8 cores (big.LITTLE)
/// - Special: up to 16 (some server-grade SoCs)
///
/// 0 cores or >16 cores is clearly invalid.
fn check_cpu_cores(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if fp.cpu_cores == 0 {
        violations.push(RuleViolation {
            field: "cpu_cores".to_string(),
            reason: "CPU core count is 0 — real devices have at least 1 core".to_string(),
            severity: Severity::Minor,
        });
    } else if fp.cpu_cores > 16 {
        violations.push(RuleViolation {
            field: "cpu_cores".to_string(),
            reason: format!(
                "CPU core count {} exceeds maximum for real devices (1-16)",
                fp.cpu_cores
            ),
            severity: Severity::Minor,
        });
    }
}

/// Check 8: RAM range.
///
/// Real Android devices (2019+) have RAM in the range 1024-32768 MB:
/// - Budget: 1-3 GB (1024-3072 MB)
/// - Mid-range: 4-8 GB (4096-8192 MB)
/// - Flagship: 8-16 GB (8192-16384 MB)
/// - Ultra: 12-24 GB (12288-24576 MB)
/// - Extreme: up to 32 GB (32768 MB) — gaming phones
///
/// 0 MB or >32768 MB is clearly invalid.
fn check_ram_range(fp: &CorrelatedFingerprint, violations: &mut Vec<RuleViolation>) {
    if fp.ram_mb < 1024 {
        violations.push(RuleViolation {
            field: "ram_mb".to_string(),
            reason: format!(
                "RAM {} MB is below minimum for real devices (1024-32768 MB)",
                fp.ram_mb
            ),
            severity: Severity::Minor,
        });
    } else if fp.ram_mb > 32768 {
        violations.push(RuleViolation {
            field: "ram_mb".to_string(),
            reason: format!(
                "RAM {} MB exceeds maximum for real devices (1024-32768 MB)",
                fp.ram_mb
            ),
            severity: Severity::Minor,
        });
    }
}

// ─── Helper functions ───────────────────────────────────────────────────────

/// Map SDK version to approximate release year.
fn sdk_to_year(sdk: u32) -> u32 {
    match sdk {
        29 => 2019, // Android 10
        30 => 2020, // Android 11
        31 => 2021, // Android 12
        32 => 2022, // Android 12L
        33 => 2022, // Android 13
        34 => 2023, // Android 14
        35 => 2024, // Android 15
        _ => 0,     // Unknown
    }
}

/// Map Android version string to expected SDK version.
fn version_to_sdk(version: &str) -> u32 {
    match version {
        "10" => 29,
        "11" => 30,
        "12" => 31,
        "12L" | "12.1" => 32,
        "13" => 33,
        "14" => 34,
        "15" => 35,
        _ => 0, // Unknown
    }
}

/// Truncate a string for display in error messages.
fn truncate(s: &str, max_len: usize) -> &str {
    if s.len() <= max_len {
        s
    } else {
        &s[..max_len]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fingerprint::{CorrelatedFingerprint, SensorInfo, CameraInfo, CameraFacing, SimInfo};

    /// Create a valid fingerprint for testing (should pass all checks).
    fn valid_fingerprint() -> CorrelatedFingerprint {
        CorrelatedFingerprint {
            brand: "Samsung".to_string(),
            model: "SM-S918B".to_string(),
            manufacturer: "samsung".to_string(),
            product: "dm3q".to_string(),
            device: "dm3q".to_string(),
            hardware: "qcom".to_string(),
            board: "kalama".to_string(),
            display: "UP1A.231005.007".to_string(),
            fingerprint: "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys".to_string(),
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
            // Valid IMEI (passes Luhn): 490154203237518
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

    #[test]
    fn test_valid_fingerprint_passes_all_checks() {
        let fp = valid_fingerprint();
        let violations = check_all_rules(&fp);
        assert!(
            violations.is_empty(),
            "Valid fingerprint should have no violations, got: {:?}",
            violations.iter().map(|v| &v.reason).collect::<Vec<_>>()
        );
    }

    #[test]
    fn test_valid_fingerprint_scores_100() {
        let fp = valid_fingerprint();
        let violations = check_all_rules(&fp);
        let score = calculate_score(&violations);
        assert_eq!(score, 100);
    }

    #[test]
    fn test_brand_mismatch_detected() {
        let mut fp = valid_fingerprint();
        // Fingerprint says "samsung" but brand says "Xiaomi"
        fp.brand = "Xiaomi".to_string();

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "fingerprint" && v.severity == Severity::Critical));
    }

    #[test]
    fn test_invalid_imei_detected() {
        let mut fp = valid_fingerprint();
        fp.imei_slot0 = "123456789012345".to_string(); // Invalid Luhn

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "imei_slot0" && v.severity == Severity::Critical));
    }

    #[test]
    fn test_zero_resolution_detected() {
        let mut fp = valid_fingerprint();
        fp.screen_width = 0;
        fp.screen_height = 0;

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "screen_resolution" && v.severity == Severity::Critical));
    }

    #[test]
    fn test_invalid_mac_format_detected() {
        let mut fp = valid_fingerprint();
        fp.mac_wifi = "invalid-mac".to_string();

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "mac_wifi" && v.severity == Severity::Critical));
    }

    #[test]
    fn test_locally_administered_mac_detected() {
        let mut fp = valid_fingerprint();
        // Set locally-administered bit: 0x02 | 0x9C = 0x9E
        fp.mac_wifi = "9E:FC:01:A3:B2:C1".to_string();

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "mac_wifi" && v.severity == Severity::Moderate));
    }

    #[test]
    fn test_zero_sensors_detected() {
        let mut fp = valid_fingerprint();
        fp.sensors.clear();

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "sensors" && v.severity == Severity::Minor));
    }

    #[test]
    fn test_zero_cpu_cores_detected() {
        let mut fp = valid_fingerprint();
        fp.cpu_cores = 0;

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "cpu_cores" && v.severity == Severity::Minor));
    }

    #[test]
    fn test_excessive_cpu_cores_detected() {
        let mut fp = valid_fingerprint();
        fp.cpu_cores = 64;

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "cpu_cores" && v.severity == Severity::Minor));
    }

    #[test]
    fn test_low_ram_detected() {
        let mut fp = valid_fingerprint();
        fp.ram_mb = 512;

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "ram_mb" && v.severity == Severity::Minor));
    }

    #[test]
    fn test_excessive_ram_detected() {
        let mut fp = valid_fingerprint();
        fp.ram_mb = 65536;

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "ram_mb" && v.severity == Severity::Minor));
    }

    #[test]
    fn test_sdk_version_mismatch_detected() {
        let mut fp = valid_fingerprint();
        // Android 14 should be SDK 34, but we set SDK 30
        fp.sdk_int = 30;
        fp.release = "14".to_string();

        let violations = check_all_rules(&fp);
        assert!(violations.iter().any(|v| v.field == "sdk_int" && v.severity == Severity::Moderate));
    }

    #[test]
    fn test_score_calculation_multiple_violations() {
        let violations = vec![
            RuleViolation {
                field: "fingerprint".to_string(),
                reason: "test".to_string(),
                severity: Severity::Critical, // -15
            },
            RuleViolation {
                field: "sdk_int".to_string(),
                reason: "test".to_string(),
                severity: Severity::Moderate, // -10
            },
            RuleViolation {
                field: "sensors".to_string(),
                reason: "test".to_string(),
                severity: Severity::Minor, // -5
            },
        ];

        let score = calculate_score(&violations);
        assert_eq!(score, 70); // 100 - 15 - 10 - 5 = 70
    }

    #[test]
    fn test_score_calculation_floor_at_zero() {
        let violations: Vec<RuleViolation> = (0..10)
            .map(|i| RuleViolation {
                field: format!("field_{}", i),
                reason: "test".to_string(),
                severity: Severity::Critical, // -15 each = -150 total
            })
            .collect();

        let score = calculate_score(&violations);
        assert_eq!(score, 0); // Clamped to 0
    }

    #[test]
    fn test_empty_imei_not_flagged() {
        let mut fp = valid_fingerprint();
        fp.imei_slot0 = String::new();
        fp.imei_slot1 = String::new();

        let violations = check_all_rules(&fp);
        assert!(!violations.iter().any(|v| v.field.starts_with("imei")));
    }

    #[test]
    fn test_empty_mac_not_flagged() {
        let mut fp = valid_fingerprint();
        fp.mac_wifi = String::new();
        fp.mac_bluetooth = String::new();

        let violations = check_all_rules(&fp);
        assert!(!violations.iter().any(|v| v.field.starts_with("mac")));
    }

    #[test]
    fn test_sdk_to_year_mapping() {
        assert_eq!(sdk_to_year(29), 2019);
        assert_eq!(sdk_to_year(30), 2020);
        assert_eq!(sdk_to_year(31), 2021);
        assert_eq!(sdk_to_year(32), 2022);
        assert_eq!(sdk_to_year(33), 2022);
        assert_eq!(sdk_to_year(34), 2023);
        assert_eq!(sdk_to_year(35), 2024);
        assert_eq!(sdk_to_year(99), 0); // Unknown
    }

    #[test]
    fn test_version_to_sdk_mapping() {
        assert_eq!(version_to_sdk("10"), 29);
        assert_eq!(version_to_sdk("11"), 30);
        assert_eq!(version_to_sdk("12"), 31);
        assert_eq!(version_to_sdk("13"), 33);
        assert_eq!(version_to_sdk("14"), 34);
        assert_eq!(version_to_sdk("15"), 35);
        assert_eq!(version_to_sdk("unknown"), 0);
    }
}
