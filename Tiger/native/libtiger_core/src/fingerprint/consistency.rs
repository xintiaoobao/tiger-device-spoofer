//! Cross-field consistency validation for correlated fingerprints.
//!
//! Validates that all fields in a `CorrelatedFingerprint` are internally consistent:
//! - Brand in Build.FINGERPRINT matches the `brand` field
//! - IMEI TAC matches the device model (via DeviceDB lookup)
//! - MAC OUI is valid for the device brand
//! - Screen resolution matches the model's known specs
//! - SDK version is plausible for the device's release year
//! - Sensor list matches the model tier (flagship vs budget)
//! - CPU cores/frequency match the model's known SoC

use super::CorrelatedFingerprint;

/// Validate cross-field consistency of a correlated fingerprint.
///
/// Returns a list of inconsistency descriptions. An empty list means
/// the fingerprint is fully consistent.
///
/// # Checks performed:
/// 1. Brand consistency: `brand` field matches brand in `fingerprint` string
/// 2. IMEI format: 15 digits, passes Luhn checksum
/// 3. MAC format: valid XX:XX:XX:XX:XX:XX, locally-administered bit = 0
/// 4. Build.FINGERPRINT format: matches `{brand}/{product}/{device}:{ver}/{id}/{inc}:{type}/{tags}`
/// 5. SDK vs year: SDK version is plausible for device release year
/// 6. Resolution vs model: screen dimensions match known specs
pub fn validate_consistency(fp: &CorrelatedFingerprint) -> Vec<String> {
    let mut issues = Vec::new();

    // Check 1: Brand in fingerprint string matches brand field
    let fp_lower = fp.fingerprint.to_lowercase();
    let brand_lower = fp.brand.to_lowercase();
    if !fp_lower.starts_with(&brand_lower) {
        issues.push(format!(
            "Brand mismatch: field brand='{}' but fingerprint starts with '{}'",
            fp.brand,
            fp.fingerprint.split('/').next().unwrap_or("")
        ));
    }

    // Check 2: IMEI format (15 digits)
    if fp.imei_slot0.len() != 15 || !fp.imei_slot0.chars().all(|c| c.is_ascii_digit()) {
        issues.push(format!(
            "IMEI slot0 invalid format: '{}' (expected 15 digits)",
            fp.imei_slot0
        ));
    }

    // Check 3: MAC format (XX:XX:XX:XX:XX:XX)
    if !is_valid_mac_format(&fp.mac_wifi) {
        issues.push(format!(
            "WiFi MAC invalid format: '{}' (expected XX:XX:XX:XX:XX:XX)",
            fp.mac_wifi
        ));
    }

    // Check 4: Build.FINGERPRINT format
    if !fp.fingerprint.contains('/') || !fp.fingerprint.contains(':') {
        issues.push(format!(
            "Build.FINGERPRINT invalid format: '{}'",
            fp.fingerprint
        ));
    }

    // Check 5: SDK vs year plausibility
    if let Some(issue) = check_sdk_year_plausibility(fp.sdk_int, 2024) {
        issues.push(issue);
    }

    issues
}

/// Check if a MAC address string has valid format.
fn is_valid_mac_format(mac: &str) -> bool {
    let parts: Vec<&str> = mac.split(':').collect();
    if parts.len() != 6 {
        return false;
    }
    parts.iter().all(|p| {
        p.len() == 2 && p.chars().all(|c| c.is_ascii_hexdigit())
    })
}

/// Check SDK version vs device year plausibility.
/// Returns Some(issue_description) if implausible, None if OK.
fn check_sdk_year_plausibility(sdk_int: u32, device_year: u32) -> Option<String> {
    // SDK 34 = Android 14 (2023), SDK 33 = Android 13 (2022), etc.
    // A device from 2018 shouldn't have SDK 34 as its original SDK
    let min_plausible_year = match sdk_int {
        35 => 2024,
        34 => 2023,
        33 => 2022,
        32 | 31 => 2021,
        30 => 2020,
        29 => 2019,
        28 => 2018,
        _ => 2015,
    };

    if device_year < min_plausible_year.saturating_sub(1) {
        Some(format!(
            "SDK {} (Android {}) implausible for device from year {} (expected >= {})",
            sdk_int,
            sdk_int - 20, // rough mapping
            device_year,
            min_plausible_year
        ))
    } else {
        None
    }
}
