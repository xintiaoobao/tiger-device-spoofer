//! Build.FINGERPRINT string formatting and serial number generation.
//!
//! Build.FINGERPRINT format:
//! `{brand}/{product}/{device}:{version_release}/{build_id}/{incremental}:{build_type}/{tags}`
//!
//! Example:
//! `samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys`
//!
//! Serial number generation follows manufacturer-specific patterns:
//! - Samsung: 11-character, "R" + 3 uppercase letters + 7 digits (e.g., "RABC1234567")
//! - Google Pixel: 10-character uppercase alphanumeric (e.g., "1A2B3C4D5E")
//! - Xiaomi: 12-character uppercase alphanumeric
//! - Default/other: 10-character uppercase alphanumeric

use rand::Rng;

use crate::device_db::DeviceEntry;

/// Format a Build.FINGERPRINT string from device entry fields.
///
/// Format: `{brand}/{product}/{device}:{version_release}/{build_id}/{incremental}:{build_type}/{tags}`
pub fn format_fingerprint(entry: &DeviceEntry) -> String {
    format!(
        "{}/{}/{}:{}/{}/{}:{}/{}",
        entry.brand.to_lowercase(),
        entry.product,
        entry.device,
        entry.version_release,
        entry.build_id,
        entry.incremental,
        entry.build_type,
        entry.tags,
    )
}

/// Validate that a Build.FINGERPRINT string matches the expected format.
///
/// Expected: `brand/product/device:version/id/incremental:type/tags`
///
/// Validates structural correctness:
/// - Exactly 2 colons separating three segments
/// - First segment has format `brand/product/device`
/// - Second segment has format `version/id/incremental`
/// - Third segment has format `type/tags`
pub fn validate_fingerprint_format(fingerprint: &str) -> bool {
    // Split by colon — expect exactly 3 segments
    let colon_parts: Vec<&str> = fingerprint.splitn(3, ':').collect();
    if colon_parts.len() != 3 {
        return false;
    }

    // First segment: brand/product/device (3 parts separated by '/')
    let first_segment_parts: Vec<&str> = colon_parts[0].split('/').collect();
    if first_segment_parts.len() != 3 {
        return false;
    }
    // All parts must be non-empty
    if first_segment_parts.iter().any(|p| p.is_empty()) {
        return false;
    }

    // Second segment: version/id/incremental (3 parts separated by '/')
    let second_segment_parts: Vec<&str> = colon_parts[1].split('/').collect();
    if second_segment_parts.len() != 3 {
        return false;
    }
    if second_segment_parts.iter().any(|p| p.is_empty()) {
        return false;
    }

    // Third segment: type/tags (2 parts separated by '/')
    let third_segment_parts: Vec<&str> = colon_parts[2].split('/').collect();
    if third_segment_parts.len() != 2 {
        return false;
    }
    if third_segment_parts.iter().any(|p| p.is_empty()) {
        return false;
    }

    true
}

/// Generate a serial number following manufacturer-specific patterns.
///
/// # Arguments
/// * `brand` - Device brand (e.g., "Samsung", "Google", "Xiaomi")
///
/// # Returns
/// A serial number string matching the brand's typical pattern.
///
/// # Patterns
/// - Samsung: 11-char, "R" + 3 uppercase letters + 7 digits (e.g., "RABC1234567")
/// - Google Pixel: 10-char uppercase alphanumeric (e.g., "1A2B3C4D5E")
/// - Xiaomi: 12-char alphanumeric (digits + uppercase letters)
/// - Default/other: 10-char uppercase alphanumeric
pub fn generate_serial(brand: &str) -> String {
    let mut rng = rand::thread_rng();
    let brand_lower = brand.to_lowercase();

    match brand_lower.as_str() {
        "samsung" => generate_samsung_serial(&mut rng),
        "google" => generate_google_serial(&mut rng),
        "xiaomi" | "redmi" | "poco" => generate_xiaomi_serial(&mut rng),
        _ => generate_default_serial(&mut rng),
    }
}

/// Samsung serial: 11 characters.
/// Pattern: "R" + 3 uppercase letters + 7 digits
/// Example: "RABC1234567"
fn generate_samsung_serial(rng: &mut impl Rng) -> String {
    const UPPER_LETTERS: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    let mut serial = String::with_capacity(11);
    // Prefix: "R"
    serial.push('R');
    // 3 uppercase letters
    for _ in 0..3 {
        serial.push(UPPER_LETTERS[rng.gen_range(0..UPPER_LETTERS.len())] as char);
    }
    // 7 digits
    for _ in 0..7 {
        serial.push(char::from(b'0' + rng.gen_range(0..10u8)));
    }

    serial
}

/// Google Pixel serial: 10 characters, alphanumeric (uppercase + digits).
/// Example: "1A2B3C4D5E"
fn generate_google_serial(rng: &mut impl Rng) -> String {
    const ALPHANUM_UPPER: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    let mut serial = String::with_capacity(10);
    for _ in 0..10 {
        serial.push(ALPHANUM_UPPER[rng.gen_range(0..ALPHANUM_UPPER.len())] as char);
    }
    serial
}

/// Xiaomi serial: 12 characters, alphanumeric (digits + uppercase letters).
/// Example: "A1B2C3D4E5F6"
fn generate_xiaomi_serial(rng: &mut impl Rng) -> String {
    const ALPHANUM_UPPER: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    let mut serial = String::with_capacity(12);
    for _ in 0..12 {
        serial.push(ALPHANUM_UPPER[rng.gen_range(0..ALPHANUM_UPPER.len())] as char);
    }
    serial
}

/// Default serial for other brands: 10 characters, alphanumeric (uppercase).
/// Example: "X7K9M2P4Q1"
fn generate_default_serial(rng: &mut impl Rng) -> String {
    const ALPHANUM_UPPER: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    let mut serial = String::with_capacity(10);
    for _ in 0..10 {
        serial.push(ALPHANUM_UPPER[rng.gen_range(0..ALPHANUM_UPPER.len())] as char);
    }
    serial
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::device_db::DeviceEntry;

    fn make_test_entry() -> DeviceEntry {
        DeviceEntry {
            id: 1,
            brand: "Samsung".to_string(),
            model: "SM-S918B".to_string(),
            manufacturer: "samsung".to_string(),
            product: "dm3q".to_string(),
            device: "dm3q".to_string(),
            hardware: "qcom".to_string(),
            board: "kalama".to_string(),
            build_id: "UP1A.231005.007".to_string(),
            fingerprint: "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys".to_string(),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-01-01".to_string(),
            incremental: "S918BXXS5CXA1".to_string(),
            tac_codes: "35397012".to_string(),
            wifi_oui: "9C:FC:01".to_string(),
            bt_oui: "9C:FC:01".to_string(),
            screen_width: 1440,
            screen_height: 3088,
            density_dpi: 560,
            refresh_rate: 120.0,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno (TM) 740".to_string(),
            sensors_json: "[]".to_string(),
            cameras_json: "[]".to_string(),
            fonts_json: "[]".to_string(),
            ua_template: "".to_string(),
            year: 2023,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Snapdragon 8 Gen 2".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 3200,
            ram_mb: 12288,
            storage_gb: 256,
            bootloader: "S918BXXS5CXA1".to_string(),
            radio: "S918BXXS5CXA1".to_string(),
        }
    }

    // ─── format_fingerprint tests ───────────────────────────────────────────

    #[test]
    fn test_format_fingerprint_samsung() {
        let entry = make_test_entry();
        let fp = format_fingerprint(&entry);
        assert_eq!(fp, "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys");
    }

    #[test]
    fn test_format_fingerprint_google() {
        let mut entry = make_test_entry();
        entry.brand = "Google".to_string();
        entry.product = "husky".to_string();
        entry.device = "husky".to_string();
        entry.version_release = "14".to_string();
        entry.build_id = "AD1A.240405.003".to_string();
        entry.incremental = "11480754".to_string();
        entry.build_type = "user".to_string();
        entry.tags = "release-keys".to_string();

        let fp = format_fingerprint(&entry);
        assert_eq!(fp, "google/husky/husky:14/AD1A.240405.003/11480754:user/release-keys");
    }

    #[test]
    fn test_format_fingerprint_validates() {
        let entry = make_test_entry();
        let fp = format_fingerprint(&entry);
        assert!(validate_fingerprint_format(&fp));
    }

    // ─── validate_fingerprint_format tests ──────────────────────────────────

    #[test]
    fn test_validate_valid_fingerprints() {
        assert!(validate_fingerprint_format(
            "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys"
        ));
        assert!(validate_fingerprint_format(
            "google/husky/husky:14/AD1A.240405.003/11480754:user/release-keys"
        ));
        assert!(validate_fingerprint_format(
            "Xiaomi/houji/houji:14/UKQ1.231003.002/V816.0.5.0.UNCCNXM:user/release-keys"
        ));
        assert!(validate_fingerprint_format(
            "OnePlus/CPH2583/OP5913L1:14/UKQ1.231003.002/T.18e3698_1-6:user/release-keys"
        ));
    }

    #[test]
    fn test_validate_invalid_fingerprints() {
        // Missing colons
        assert!(!validate_fingerprint_format("samsung/dm3q/dm3q"));
        // Only one colon
        assert!(!validate_fingerprint_format("samsung/dm3q/dm3q:14/UP1A/S918B"));
        // Empty brand
        assert!(!validate_fingerprint_format("/dm3q/dm3q:14/UP1A/S918B:user/release-keys"));
        // Empty product
        assert!(!validate_fingerprint_format("samsung//dm3q:14/UP1A/S918B:user/release-keys"));
        // Missing tags part
        assert!(!validate_fingerprint_format("samsung/dm3q/dm3q:14/UP1A/S918B:user"));
        // Completely empty
        assert!(!validate_fingerprint_format(""));
        // Random garbage
        assert!(!validate_fingerprint_format("not-a-fingerprint"));
    }

    // ─── generate_serial tests ──────────────────────────────────────────────

    #[test]
    fn test_serial_samsung_length_and_prefix() {
        for _ in 0..100 {
            let serial = generate_serial("Samsung");
            assert_eq!(serial.len(), 11, "Samsung serial should be 11 chars: {}", serial);
            assert!(serial.starts_with('R'), "Samsung serial should start with 'R': {}", serial);
            // Positions 1-3 should be uppercase letters
            assert!(
                serial[1..4].chars().all(|c| c.is_ascii_uppercase()),
                "Samsung serial positions 1-3 should be uppercase letters: {}",
                serial
            );
            // Positions 4-10 should be digits
            assert!(
                serial[4..].chars().all(|c| c.is_ascii_digit()),
                "Samsung serial positions 4-10 should be digits: {}",
                serial
            );
        }
    }

    #[test]
    fn test_serial_samsung_alphanumeric() {
        for _ in 0..100 {
            let serial = generate_serial("Samsung");
            assert!(
                serial.chars().all(|c| c.is_ascii_alphanumeric()),
                "Samsung serial should be alphanumeric: {}",
                serial
            );
            assert!(
                serial.chars().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit()),
                "Samsung serial should be uppercase alphanumeric: {}",
                serial
            );
        }
    }

    #[test]
    fn test_serial_google_length() {
        for _ in 0..100 {
            let serial = generate_serial("Google");
            assert_eq!(serial.len(), 10, "Google serial should be 10 chars: {}", serial);
            assert!(
                serial.chars().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit()),
                "Google serial should be uppercase alphanumeric: {}",
                serial
            );
        }
    }

    #[test]
    fn test_serial_xiaomi_length() {
        for _ in 0..100 {
            let serial = generate_serial("Xiaomi");
            assert_eq!(serial.len(), 12, "Xiaomi serial should be 12 chars: {}", serial);
            assert!(
                serial.chars().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit()),
                "Xiaomi serial should be uppercase alphanumeric: {}",
                serial
            );
        }
    }

    #[test]
    fn test_serial_xiaomi_sub_brands() {
        // Redmi and POCO are Xiaomi sub-brands, should use same pattern
        let serial_redmi = generate_serial("Redmi");
        assert_eq!(serial_redmi.len(), 12);

        let serial_poco = generate_serial("POCO");
        assert_eq!(serial_poco.len(), 12);
    }

    #[test]
    fn test_serial_default_length() {
        for _ in 0..100 {
            let serial = generate_serial("OnePlus");
            assert_eq!(serial.len(), 10, "Default serial should be 10 chars: {}", serial);
            assert!(
                serial.chars().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit()),
                "Default serial should be uppercase alphanumeric: {}",
                serial
            );
        }
    }

    #[test]
    fn test_serial_case_insensitive_brand() {
        // Brand matching should be case-insensitive
        let serial_lower = generate_serial("samsung");
        assert_eq!(serial_lower.len(), 11);
        assert!(serial_lower.starts_with('R'));

        let serial_upper = generate_serial("SAMSUNG");
        assert_eq!(serial_upper.len(), 11);
        assert!(serial_upper.starts_with('R'));

        let serial_mixed = generate_serial("SaMsUnG");
        assert_eq!(serial_mixed.len(), 11);
        assert!(serial_mixed.starts_with('R'));
    }

    #[test]
    fn test_serial_randomness() {
        // Generate multiple serials and verify they're not all the same
        let serials: Vec<String> = (0..20).map(|_| generate_serial("Samsung")).collect();
        let unique_count = serials.iter().collect::<std::collections::HashSet<_>>().len();
        // With 36^5 possible suffixes, collisions in 20 samples are astronomically unlikely
        assert!(unique_count > 1, "Serials should be random, got all identical");
    }
}
