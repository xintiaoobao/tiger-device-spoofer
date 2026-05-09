//! SIM operator data generation.
//!
//! Generates realistic SIM card information including:
//! - MCC/MNC (Mobile Country Code / Mobile Network Code)
//! - Operator name
//! - Phone number in correct national format
//! - ICCID (19-20 digits)
//! - IMSI (15 digits: MCC + MNC + MSIN)
//!
//! Supports major operators from China, USA, Europe, and Southeast Asia.

use rand::Rng;

use super::SimInfo;

/// A known mobile operator with MCC/MNC and phone number generation rules.
#[derive(Debug, Clone)]
struct OperatorProfile {
    /// Mobile Country Code (3 digits)
    mcc: &'static str,
    /// Mobile Network Code (2-3 digits)
    mnc: &'static str,
    /// Operator display name
    name: &'static str,
    /// Country code for phone number (e.g., "+86", "+1")
    country_code: &'static str,
    /// Phone number length (excluding country code)
    number_length: u32,
    /// Valid phone number prefixes (national format, without country code)
    prefixes: &'static [&'static str],
}

/// Database of known mobile operators for realistic SIM data generation.
const OPERATORS: &[OperatorProfile] = &[
    // China Mobile (中国移动)
    OperatorProfile {
        mcc: "460", mnc: "00", name: "China Mobile",
        country_code: "+86", number_length: 11,
        prefixes: &["134", "135", "136", "137", "138", "139", "150", "151", "152", "157", "158", "159", "182", "183", "184", "187", "188"],
    },
    // China Unicom (中国联通)
    OperatorProfile {
        mcc: "460", mnc: "01", name: "China Unicom",
        country_code: "+86", number_length: 11,
        prefixes: &["130", "131", "132", "155", "156", "185", "186", "145", "176"],
    },
    // China Telecom (中国电信)
    OperatorProfile {
        mcc: "460", mnc: "03", name: "China Telecom",
        country_code: "+86", number_length: 11,
        prefixes: &["133", "149", "153", "173", "177", "180", "181", "189", "199"],
    },
    // T-Mobile US
    OperatorProfile {
        mcc: "310", mnc: "260", name: "T-Mobile",
        country_code: "+1", number_length: 10,
        prefixes: &["201", "202", "212", "213", "214", "310", "312", "347", "404", "415", "469", "512", "646", "713", "718", "786", "832"],
    },
    // AT&T US
    OperatorProfile {
        mcc: "310", mnc: "410", name: "AT&T",
        country_code: "+1", number_length: 10,
        prefixes: &["201", "203", "212", "214", "281", "301", "312", "404", "469", "512", "571", "646", "703", "713", "832"],
    },
    // Verizon US
    OperatorProfile {
        mcc: "311", mnc: "480", name: "Verizon",
        country_code: "+1", number_length: 10,
        prefixes: &["201", "212", "301", "347", "404", "469", "512", "571", "646", "703", "713", "718", "786", "832", "917"],
    },
    // Vodafone UK
    OperatorProfile {
        mcc: "234", mnc: "15", name: "Vodafone UK",
        country_code: "+44", number_length: 10,
        prefixes: &["7700", "7711", "7712", "7713", "7714", "7715", "7716", "7717"],
    },
    // NTT Docomo Japan
    OperatorProfile {
        mcc: "440", mnc: "10", name: "NTT Docomo",
        country_code: "+81", number_length: 10,
        prefixes: &["90", "80", "70"],
    },
    // SK Telecom Korea
    OperatorProfile {
        mcc: "450", mnc: "05", name: "SK Telecom",
        country_code: "+82", number_length: 10,
        prefixes: &["10", "11", "16", "17", "18", "19"],
    },
    // Telkomsel Indonesia
    OperatorProfile {
        mcc: "510", mnc: "10", name: "Telkomsel",
        country_code: "+62", number_length: 11,
        prefixes: &["811", "812", "813", "821", "822", "823", "851", "852", "853"],
    },
    // AIS Thailand
    OperatorProfile {
        mcc: "520", mnc: "01", name: "AIS",
        country_code: "+66", number_length: 9,
        prefixes: &["61", "62", "81", "82", "84", "85", "86", "87", "88", "89"],
    },
    // Jio India
    OperatorProfile {
        mcc: "405", mnc: "872", name: "Jio",
        country_code: "+91", number_length: 10,
        prefixes: &["70", "71", "72", "73", "74", "75", "76", "77", "78", "79", "80", "81", "82", "83", "84", "85", "86", "87", "88", "89", "90", "91", "92", "93", "94", "95", "96", "97", "98", "99"],
    },
];

/// Generate SIM operator data for a single SIM slot.
///
/// Selects a random operator from the database and generates
/// correlated MCC/MNC, phone number, ICCID, and IMSI.
///
/// # Arguments
/// * `slot_index` - SIM slot index (0 or 1)
///
/// # Returns
/// A `SimInfo` struct with all fields populated.
pub fn generate_sim_info(slot_index: u32) -> SimInfo {
    let mut rng = rand::thread_rng();
    let operator = &OPERATORS[rng.gen_range(0..OPERATORS.len())];
    generate_sim_info_for_operator(operator, slot_index, &mut rng)
}

/// Generate SIM info for a specific operator profile.
fn generate_sim_info_for_operator(operator: &OperatorProfile, slot_index: u32, rng: &mut impl Rng) -> SimInfo {
    let phone_number = generate_phone_for_operator(operator, rng);
    let iccid = generate_iccid(operator.mcc, operator.mnc, rng);
    let imsi = generate_imsi(operator.mcc, operator.mnc, rng);

    SimInfo {
        mcc: operator.mcc.to_string(),
        mnc: operator.mnc.to_string(),
        operator_name: operator.name.to_string(),
        phone_number: format!("{}{}", operator.country_code, phone_number),
        iccid,
        imsi,
        slot_index,
    }
}

/// Generate a phone number for the given operator.
///
/// Uses the operator's valid prefixes and fills remaining digits randomly.
fn generate_phone_for_operator(operator: &OperatorProfile, rng: &mut impl Rng) -> String {
    let prefix = operator.prefixes[rng.gen_range(0..operator.prefixes.len())];
    let remaining_digits = operator.number_length as usize - prefix.len();

    let mut number = prefix.to_string();
    for _ in 0..remaining_digits {
        number.push(char::from(b'0' + rng.gen_range(0..10u8)));
    }
    number
}

/// Generate an ICCID (Integrated Circuit Card Identifier).
///
/// Format: 89 + CC(1-3 digits from MCC) + issuer(1-4 digits) + account(variable) + check digit
/// Total: 19-20 digits. We generate 19 digits + Luhn check = 20 digits.
fn generate_iccid(mcc: &str, _mnc: &str, rng: &mut impl Rng) -> String {
    // ICCID starts with "89" (telecom industry identifier)
    // Followed by country code (1-3 digits derived from MCC)
    let country_code = mcc_to_iccid_country(mcc);

    let mut iccid = format!("89{}", country_code);

    // Fill remaining digits to reach 19 digits (before check digit)
    let remaining = 19 - iccid.len();
    for _ in 0..remaining {
        iccid.push(char::from(b'0' + rng.gen_range(0..10u8)));
    }

    // Append Luhn check digit
    let check = luhn_check_digit(&iccid);
    iccid.push(char::from(b'0' + check));

    iccid
}

/// Generate an IMSI (International Mobile Subscriber Identity).
///
/// Format: MCC(3) + MNC(2-3) + MSIN(9-10) = 15 digits total.
fn generate_imsi(mcc: &str, mnc: &str, rng: &mut impl Rng) -> String {
    let mut imsi = format!("{}{}", mcc, mnc);

    // Fill remaining digits to reach exactly 15 digits
    let remaining = 15 - imsi.len();
    for _ in 0..remaining {
        imsi.push(char::from(b'0' + rng.gen_range(0..10u8)));
    }

    imsi
}

/// Map MCC to ICCID country code.
///
/// The ICCID country code is based on ITU-T E.164 numbering plan,
/// not directly the MCC. This provides a reasonable mapping.
fn mcc_to_iccid_country(mcc: &str) -> &'static str {
    match mcc {
        "460" => "86",   // China
        "310" | "311" | "312" | "313" | "316" => "1",  // USA
        "234" => "44",   // UK
        "440" | "441" => "81",  // Japan
        "450" => "82",   // Korea
        "510" => "62",   // Indonesia
        "520" => "66",   // Thailand
        "405" | "404" => "91",  // India
        _ => "86",       // Default to China
    }
}

/// Compute Luhn check digit for a numeric string.
fn luhn_check_digit(digits_str: &str) -> u8 {
    let digits: Vec<u8> = digits_str.bytes().map(|b| b - b'0').collect();
    let mut sum: u32 = 0;

    for (i, &d) in digits.iter().rev().enumerate() {
        let val = if i % 2 == 0 {
            let doubled = d * 2;
            if doubled > 9 { doubled - 9 } else { doubled }
        } else {
            d
        };
        sum += val as u32;
    }

    ((10 - (sum % 10)) % 10) as u8
}

/// Generate a GAID (Google Advertising ID) in UUID v4 format.
///
/// Format: `xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx`
/// where x is a random hex digit and y is one of {8, 9, a, b}.
///
/// This matches the standard UUID v4 format used by Google Play Services
/// for the advertising identifier.
pub fn generate_gaid() -> String {
    let mut rng = rand::thread_rng();
    let mut bytes = [0u8; 16];
    rng.fill(&mut bytes);

    // Set version to 4 (UUID v4)
    bytes[6] = (bytes[6] & 0x0F) | 0x40;
    // Set variant to RFC 4122 (10xx)
    bytes[8] = (bytes[8] & 0x3F) | 0x80;

    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5],
        bytes[6], bytes[7],
        bytes[8], bytes[9],
        bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15],
    )
}

/// Validate GAID format (UUID v4).
///
/// Checks:
/// - 36 characters total (32 hex + 4 dashes)
/// - Dashes at positions 8, 13, 18, 23
/// - Version nibble (position 14) is '4'
/// - Variant nibble (position 19) is '8', '9', 'a', or 'b'
pub fn validate_gaid_format(gaid: &str) -> bool {
    if gaid.len() != 36 {
        return false;
    }

    let chars: Vec<char> = gaid.chars().collect();

    // Check dashes at correct positions
    if chars[8] != '-' || chars[13] != '-' || chars[18] != '-' || chars[23] != '-' {
        return false;
    }

    // Check all non-dash characters are hex digits
    for (i, &c) in chars.iter().enumerate() {
        if i == 8 || i == 13 || i == 18 || i == 23 {
            continue; // dash positions
        }
        if !c.is_ascii_hexdigit() {
            return false;
        }
    }

    // Check UUID v4 version nibble (position 14, the first char after second dash)
    if chars[14] != '4' {
        return false;
    }

    // Check variant nibble (position 19, the first char after third dash)
    let variant = chars[19];
    if variant != '8' && variant != '9' && variant != 'a' && variant != 'b' {
        return false;
    }

    true
}

#[cfg(test)]
mod tests {
    use super::*;

    // ─── GAID tests ─────────────────────────────────────────────────────────

    #[test]
    fn test_generate_gaid_format() {
        for _ in 0..100 {
            let gaid = generate_gaid();
            assert!(
                validate_gaid_format(&gaid),
                "Generated GAID '{}' should be valid UUID v4 format",
                gaid
            );
        }
    }

    #[test]
    fn test_generate_gaid_length() {
        let gaid = generate_gaid();
        assert_eq!(gaid.len(), 36, "GAID should be 36 chars: {}", gaid);
    }

    #[test]
    fn test_generate_gaid_version_4() {
        for _ in 0..100 {
            let gaid = generate_gaid();
            let chars: Vec<char> = gaid.chars().collect();
            assert_eq!(chars[14], '4', "GAID version nibble should be '4': {}", gaid);
        }
    }

    #[test]
    fn test_generate_gaid_variant_rfc4122() {
        for _ in 0..100 {
            let gaid = generate_gaid();
            let chars: Vec<char> = gaid.chars().collect();
            let variant = chars[19];
            assert!(
                variant == '8' || variant == '9' || variant == 'a' || variant == 'b',
                "GAID variant nibble should be 8/9/a/b, got '{}': {}",
                variant, gaid
            );
        }
    }

    #[test]
    fn test_generate_gaid_uniqueness() {
        let gaids: std::collections::HashSet<String> =
            (0..50).map(|_| generate_gaid()).collect();
        assert!(gaids.len() >= 48, "GAIDs should be unique, got {} unique from 50", gaids.len());
    }

    #[test]
    fn test_generate_gaid_lowercase() {
        for _ in 0..100 {
            let gaid = generate_gaid();
            assert_eq!(
                gaid, gaid.to_lowercase(),
                "GAID should be lowercase hex: {}",
                gaid
            );
        }
    }

    #[test]
    fn test_validate_gaid_format_valid() {
        assert!(validate_gaid_format("550e8400-e29b-41d4-a716-446655440000"));
        assert!(validate_gaid_format("6ba7b810-9dad-41d2-80b4-00c04fd430c8"));
        assert!(validate_gaid_format("f47ac10b-58cc-4372-a567-0e02b2c3d479"));
    }

    #[test]
    fn test_validate_gaid_format_invalid() {
        // Wrong length
        assert!(!validate_gaid_format("550e8400-e29b-41d4-a716-44665544000"));
        assert!(!validate_gaid_format("550e8400-e29b-41d4-a716-4466554400000"));
        // Wrong version (not 4)
        assert!(!validate_gaid_format("550e8400-e29b-31d4-a716-446655440000"));
        // Wrong variant (not 8/9/a/b)
        assert!(!validate_gaid_format("550e8400-e29b-41d4-c716-446655440000"));
        // Missing dashes
        assert!(!validate_gaid_format("550e8400e29b41d4a716446655440000xxxx"));
        // Non-hex characters
        assert!(!validate_gaid_format("550e8400-e29b-41d4-a716-44665544000g"));
        // Empty
        assert!(!validate_gaid_format(""));
    }

    // ─── SIM info tests ─────────────────────────────────────────────────────

    #[test]
    fn test_generate_sim_info_fields_non_empty() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert!(!sim.mcc.is_empty(), "MCC should not be empty");
            assert!(!sim.mnc.is_empty(), "MNC should not be empty");
            assert!(!sim.operator_name.is_empty(), "Operator name should not be empty");
            assert!(!sim.phone_number.is_empty(), "Phone number should not be empty");
            assert!(!sim.iccid.is_empty(), "ICCID should not be empty");
            assert!(!sim.imsi.is_empty(), "IMSI should not be empty");
        }
    }

    #[test]
    fn test_generate_sim_info_mcc_format() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert_eq!(sim.mcc.len(), 3, "MCC should be 3 digits: {}", sim.mcc);
            assert!(
                sim.mcc.chars().all(|c| c.is_ascii_digit()),
                "MCC should be all digits: {}",
                sim.mcc
            );
        }
    }

    #[test]
    fn test_generate_sim_info_mnc_format() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert!(
                sim.mnc.len() == 2 || sim.mnc.len() == 3,
                "MNC should be 2-3 digits: {}",
                sim.mnc
            );
            assert!(
                sim.mnc.chars().all(|c| c.is_ascii_digit()),
                "MNC should be all digits: {}",
                sim.mnc
            );
        }
    }

    #[test]
    fn test_generate_sim_info_phone_number_starts_with_plus() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert!(
                sim.phone_number.starts_with('+'),
                "Phone number should start with '+': {}",
                sim.phone_number
            );
            // After '+', all should be digits
            assert!(
                sim.phone_number[1..].chars().all(|c| c.is_ascii_digit()),
                "Phone number after '+' should be all digits: {}",
                sim.phone_number
            );
        }
    }

    #[test]
    fn test_generate_sim_info_iccid_format() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert_eq!(sim.iccid.len(), 20, "ICCID should be 20 digits: {}", sim.iccid);
            assert!(
                sim.iccid.chars().all(|c| c.is_ascii_digit()),
                "ICCID should be all digits: {}",
                sim.iccid
            );
            assert!(
                sim.iccid.starts_with("89"),
                "ICCID should start with '89': {}",
                sim.iccid
            );
        }
    }

    #[test]
    fn test_generate_sim_info_imsi_format() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            assert_eq!(sim.imsi.len(), 15, "IMSI should be 15 digits: {}", sim.imsi);
            assert!(
                sim.imsi.chars().all(|c| c.is_ascii_digit()),
                "IMSI should be all digits: {}",
                sim.imsi
            );
            // IMSI should start with MCC+MNC
            let expected_prefix = format!("{}{}", sim.mcc, sim.mnc);
            assert!(
                sim.imsi.starts_with(&expected_prefix),
                "IMSI '{}' should start with MCC+MNC '{}'",
                sim.imsi, expected_prefix
            );
        }
    }

    #[test]
    fn test_generate_sim_info_slot_index() {
        let sim0 = generate_sim_info(0);
        assert_eq!(sim0.slot_index, 0);

        let sim1 = generate_sim_info(1);
        assert_eq!(sim1.slot_index, 1);
    }

    #[test]
    fn test_generate_sim_info_iccid_luhn_valid() {
        for _ in 0..50 {
            let sim = generate_sim_info(0);
            // Verify Luhn checksum of ICCID
            let digits: Vec<u8> = sim.iccid.bytes().map(|b| b - b'0').collect();
            let mut sum: u32 = 0;
            for (i, &d) in digits.iter().rev().enumerate() {
                let val = if i % 2 == 1 {
                    let doubled = d * 2;
                    if doubled > 9 { doubled - 9 } else { doubled }
                } else {
                    d
                };
                sum += val as u32;
            }
            assert_eq!(
                sum % 10, 0,
                "ICCID '{}' should pass Luhn checksum (sum={})",
                sim.iccid, sum
            );
        }
    }

    // ─── Helper function tests ──────────────────────────────────────────────

    #[test]
    fn test_luhn_check_digit_known_values() {
        // "79927398710" is a known Luhn-valid number
        // For "7992739871", check digit should be 0
        assert_eq!(luhn_check_digit("7992739871"), 0);
    }

    #[test]
    fn test_mcc_to_iccid_country_mapping() {
        assert_eq!(mcc_to_iccid_country("460"), "86");
        assert_eq!(mcc_to_iccid_country("310"), "1");
        assert_eq!(mcc_to_iccid_country("234"), "44");
        assert_eq!(mcc_to_iccid_country("440"), "81");
        assert_eq!(mcc_to_iccid_country("450"), "82");
    }

    #[test]
    fn test_generate_gaid_dashes_at_correct_positions() {
        for _ in 0..50 {
            let gaid = generate_gaid();
            let chars: Vec<char> = gaid.chars().collect();
            assert_eq!(chars[8], '-');
            assert_eq!(chars[13], '-');
            assert_eq!(chars[18], '-');
            assert_eq!(chars[23], '-');
        }
    }
}
