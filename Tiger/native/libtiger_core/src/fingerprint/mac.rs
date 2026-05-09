//! MAC address generation with real OUI (Organizationally Unique Identifier) prefixes.
//!
//! MAC format: OUI(3 bytes) + NIC(3 bytes) = 6 bytes total
//! - OUI: From real device database, identifies hardware manufacturer
//! - NIC: Random 3 bytes, with locally-administered bit = 0 (universally administered)
//!
//! The locally-administered bit is bit 1 (second-least-significant bit) of the first octet.
//! For universally administered (real manufacturer) addresses, this bit must be 0.
//!
//! Output format: "XX:XX:XX:XX:XX:XX" (uppercase hex, colon-separated)

use anyhow::{bail, Result};
use rand::Rng;

/// Generate a valid MAC address with the given OUI prefix.
///
/// The OUI (Organizationally Unique Identifier) is 3 bytes from the DeviceDB,
/// provided in the format "XX:XX:XX" (uppercase or lowercase hex, colon-separated).
///
/// The NIC (Network Interface Controller) portion is 3 random bytes.
/// The locally-administered bit (bit 1 of the first octet) is ensured to be 0,
/// indicating a universally administered (manufacturer-assigned) address.
///
/// # Returns
/// A full MAC address in the format "XX:XX:XX:XX:XX:XX" (uppercase hex, colon-separated).
///
/// # Errors
/// Returns an error if the OUI format is invalid.
pub fn generate_mac(oui: &str) -> Result<String> {
    if !validate_oui(oui) {
        bail!(
            "Invalid OUI format '{}'. Expected format: 'XX:XX:XX' (3 hex octets, colon-separated)",
            oui
        );
    }

    // Parse the first octet to ensure locally-administered bit is cleared
    let oui_parts: Vec<&str> = oui.split(':').collect();
    let first_octet = u8::from_str_radix(oui_parts[0], 16).unwrap();

    // Clear the locally-administered bit (bit 1 of first octet)
    // Bit 1 = 0x02. Clearing it: first_octet & !0x02
    let first_octet_cleared = first_octet & !0x02;

    let mut rng = rand::thread_rng();
    let nic: [u8; 3] = [
        rng.gen::<u8>(),
        rng.gen::<u8>(),
        rng.gen::<u8>(),
    ];

    Ok(format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        first_octet_cleared,
        u8::from_str_radix(oui_parts[1], 16).unwrap(),
        u8::from_str_radix(oui_parts[2], 16).unwrap(),
        nic[0],
        nic[1],
        nic[2],
    ))
}

/// Validate that a MAC address string has the correct format.
///
/// Valid format: 6 colon-separated hex pairs (case-insensitive).
/// Example: "AA:BB:CC:DD:EE:FF" or "aa:bb:cc:dd:ee:ff"
pub fn validate_mac_format(mac: &str) -> bool {
    let parts: Vec<&str> = mac.split(':').collect();
    if parts.len() != 6 {
        return false;
    }
    for part in &parts {
        if part.len() != 2 {
            return false;
        }
        if !part.chars().all(|c| c.is_ascii_hexdigit()) {
            return false;
        }
    }
    true
}

/// Check if the locally-administered bit is set in a MAC address.
///
/// The locally-administered bit is bit 1 (0x02) of the first octet.
/// If set, the address is locally administered (not assigned by a manufacturer).
/// If clear, the address is universally administered (assigned by IEEE to a manufacturer).
///
/// # Returns
/// `true` if the locally-administered bit IS set, `false` otherwise.
/// Returns `false` if the MAC format is invalid.
pub fn is_locally_administered(mac: &str) -> bool {
    if !validate_mac_format(mac) {
        return false;
    }
    let first_octet_str = &mac[0..2];
    match u8::from_str_radix(first_octet_str, 16) {
        Ok(octet) => (octet & 0x02) != 0,
        Err(_) => false,
    }
}

/// Generate a pair of MAC addresses for WiFi and Bluetooth from different OUIs.
///
/// This is used when a device has separate WiFi and Bluetooth MAC addresses
/// that should come from different OUI prefixes (as is common in real devices).
///
/// # Errors
/// Returns an error if either OUI format is invalid.
pub fn generate_mac_pair(wifi_oui: &str, bt_oui: &str) -> Result<(String, String)> {
    let wifi_mac = generate_mac(wifi_oui)?;
    let bt_mac = generate_mac(bt_oui)?;
    Ok((wifi_mac, bt_mac))
}

/// Validate OUI format: "XX:XX:XX" (3 hex octets separated by colons, case-insensitive).
///
/// # Returns
/// `true` if the OUI string is valid, `false` otherwise.
pub fn validate_oui(oui: &str) -> bool {
    let parts: Vec<&str> = oui.split(':').collect();
    if parts.len() != 3 {
        return false;
    }
    for part in &parts {
        if part.len() != 2 {
            return false;
        }
        if !part.chars().all(|c| c.is_ascii_hexdigit()) {
            return false;
        }
    }
    true
}

/// Check if a MAC address is universally administered (globally unique).
///
/// This is the inverse of `is_locally_administered`. A universally administered
/// address has the locally-administered bit (bit 1 of first octet) cleared.
///
/// # Returns
/// `true` if the address is universally administered, `false` otherwise.
/// Returns `false` if the MAC format is invalid.
pub fn is_globally_unique(mac: &str) -> bool {
    if !validate_mac_format(mac) {
        return false;
    }
    !is_locally_administered(mac)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    // Real OUI prefixes from well-known manufacturers
    const SAMSUNG_OUI: &str = "9C:FC:01";
    const APPLE_OUI: &str = "A4:83:E7";
    const QUALCOMM_OUI: &str = "00:03:7F";
    const XIAOMI_OUI: &str = "28:6C:07";

    #[test]
    fn test_generate_mac_valid_format() {
        let mac = generate_mac(SAMSUNG_OUI).unwrap();
        assert!(
            validate_mac_format(&mac),
            "Generated MAC '{}' should be valid format",
            mac
        );
    }

    #[test]
    fn test_generate_mac_starts_with_oui() {
        let mac = generate_mac(SAMSUNG_OUI).unwrap();
        // The first octet may have bit 1 cleared, so we compare the parsed OUI bytes
        let parts: Vec<&str> = mac.split(':').collect();
        let first_octet = u8::from_str_radix(parts[0], 16).unwrap();
        let oui_first = u8::from_str_radix("9C", 16).unwrap() & !0x02;
        assert_eq!(
            first_octet, oui_first,
            "First octet should match OUI with LA bit cleared"
        );
        assert_eq!(parts[1], "FC", "Second octet should match OUI");
        assert_eq!(parts[2], "01", "Third octet should match OUI");
    }

    #[test]
    fn test_generate_mac_locally_administered_bit_cleared() {
        // Test with multiple OUIs to ensure the bit is always cleared
        let ouis = [SAMSUNG_OUI, APPLE_OUI, QUALCOMM_OUI, XIAOMI_OUI];
        for oui in ouis {
            for _ in 0..20 {
                let mac = generate_mac(oui).unwrap();
                assert!(
                    !is_locally_administered(&mac),
                    "Generated MAC '{}' should NOT have locally-administered bit set (OUI: {})",
                    mac,
                    oui
                );
            }
        }
    }

    #[test]
    fn test_generate_mac_locally_administered_bit_cleared_with_la_oui() {
        // Even if the OUI has the LA bit set, generate_mac should clear it
        // OUI with LA bit set: 0x02 | 0x9C = 0x9E -> "9E:FC:01"
        let la_oui = "9E:FC:01";
        let mac = generate_mac(la_oui).unwrap();
        assert!(
            !is_locally_administered(&mac),
            "Generated MAC '{}' should have LA bit cleared even when OUI has it set",
            mac
        );
        // First octet should be 9E & !0x02 = 9C
        let parts: Vec<&str> = mac.split(':').collect();
        let first_octet = u8::from_str_radix(parts[0], 16).unwrap();
        assert_eq!(first_octet & 0x02, 0, "LA bit must be 0");
    }

    #[test]
    fn test_generate_mac_randomness() {
        let mut macs = HashSet::new();
        for _ in 0..50 {
            macs.insert(generate_mac(SAMSUNG_OUI).unwrap());
        }
        // With 3 random bytes (16^6 = 16,777,216 possibilities),
        // 50 calls should produce at least 45 unique MACs
        assert!(
            macs.len() >= 45,
            "Expected at least 45 unique MACs from 50 generations, got {}",
            macs.len()
        );
    }

    #[test]
    fn test_generate_mac_uppercase_output() {
        let mac = generate_mac(SAMSUNG_OUI).unwrap();
        // All hex characters should be uppercase
        for part in mac.split(':') {
            for c in part.chars() {
                if c.is_ascii_alphabetic() {
                    assert!(
                        c.is_ascii_uppercase(),
                        "MAC '{}' should use uppercase hex, found lowercase '{}'",
                        mac,
                        c
                    );
                }
            }
        }
    }

    #[test]
    fn test_generate_mac_invalid_oui_format() {
        // Wrong number of octets
        assert!(generate_mac("AA:BB").is_err());
        assert!(generate_mac("AA:BB:CC:DD").is_err());
        assert!(generate_mac("").is_err());

        // Wrong separator
        assert!(generate_mac("AA-BB-CC").is_err());
        assert!(generate_mac("AA.BB.CC").is_err());
        assert!(generate_mac("AABBCC").is_err());

        // Invalid hex characters
        assert!(generate_mac("GG:HH:II").is_err());
        assert!(generate_mac("ZZ:00:11").is_err());

        // Wrong octet length
        assert!(generate_mac("A:BB:CC").is_err());
        assert!(generate_mac("AAA:BB:CC").is_err());
    }

    #[test]
    fn test_validate_mac_format_valid() {
        assert!(validate_mac_format("AA:BB:CC:DD:EE:FF"));
        assert!(validate_mac_format("00:00:00:00:00:00"));
        assert!(validate_mac_format("FF:FF:FF:FF:FF:FF"));
        assert!(validate_mac_format("9C:FC:01:A3:B2:C1"));
        // Case-insensitive
        assert!(validate_mac_format("aa:bb:cc:dd:ee:ff"));
        assert!(validate_mac_format("Aa:Bb:Cc:Dd:Ee:Ff"));
    }

    #[test]
    fn test_validate_mac_format_invalid() {
        // Wrong number of octets
        assert!(!validate_mac_format("AA:BB:CC:DD:EE"));
        assert!(!validate_mac_format("AA:BB:CC:DD:EE:FF:00"));
        assert!(!validate_mac_format(""));

        // Wrong separator
        assert!(!validate_mac_format("AA-BB-CC-DD-EE-FF"));
        assert!(!validate_mac_format("AA.BB.CC.DD.EE.FF"));
        assert!(!validate_mac_format("AABBCCDDEEFF"));

        // Invalid hex characters
        assert!(!validate_mac_format("GG:HH:II:JJ:KK:LL"));
        assert!(!validate_mac_format("ZZ:00:11:22:33:44"));

        // Wrong octet length
        assert!(!validate_mac_format("A:BB:CC:DD:EE:FF"));
        assert!(!validate_mac_format("AAA:BB:CC:DD:EE:FF"));
        assert!(!validate_mac_format("AA:B:CC:DD:EE:FF"));
    }

    #[test]
    fn test_is_locally_administered() {
        // Locally-administered: bit 1 of first octet is set (0x02)
        assert!(is_locally_administered("02:00:00:00:00:00"));
        assert!(is_locally_administered("06:00:00:00:00:00")); // 0x06 = 0b00000110
        assert!(is_locally_administered("FE:FF:FF:FF:FF:FF")); // 0xFE = 0b11111110
        assert!(is_locally_administered("0A:00:00:00:00:00")); // 0x0A = 0b00001010
        assert!(is_locally_administered("9E:FC:01:A3:B2:C1")); // 0x9E = 0b10011110

        // Universally administered: bit 1 of first octet is clear
        assert!(!is_locally_administered("00:00:00:00:00:00"));
        assert!(!is_locally_administered("9C:FC:01:A3:B2:C1")); // 0x9C = 0b10011100
        assert!(!is_locally_administered("A4:83:E7:12:34:56")); // 0xA4 = 0b10100100
        assert!(!is_locally_administered("FC:FF:FF:FF:FF:FF")); // 0xFC = 0b11111100

        // Invalid format returns false
        assert!(!is_locally_administered("invalid"));
        assert!(!is_locally_administered(""));
        assert!(!is_locally_administered("AA:BB:CC"));
    }

    #[test]
    fn test_is_globally_unique() {
        // Universally administered (globally unique)
        assert!(is_globally_unique("00:00:00:00:00:00"));
        assert!(is_globally_unique("9C:FC:01:A3:B2:C1"));
        assert!(is_globally_unique("A4:83:E7:12:34:56"));

        // Locally administered (not globally unique)
        assert!(!is_globally_unique("02:00:00:00:00:00"));
        assert!(!is_globally_unique("9E:FC:01:A3:B2:C1"));

        // Invalid format
        assert!(!is_globally_unique("invalid"));
    }

    #[test]
    fn test_generate_mac_pair_both_valid() {
        let (wifi_mac, bt_mac) = generate_mac_pair(SAMSUNG_OUI, APPLE_OUI).unwrap();
        assert!(
            validate_mac_format(&wifi_mac),
            "WiFi MAC '{}' should be valid format",
            wifi_mac
        );
        assert!(
            validate_mac_format(&bt_mac),
            "BT MAC '{}' should be valid format",
            bt_mac
        );
    }

    #[test]
    fn test_generate_mac_pair_different_ouis() {
        let (wifi_mac, bt_mac) = generate_mac_pair(SAMSUNG_OUI, APPLE_OUI).unwrap();

        let wifi_parts: Vec<&str> = wifi_mac.split(':').collect();
        let bt_parts: Vec<&str> = bt_mac.split(':').collect();

        // WiFi should start with Samsung OUI (with LA bit cleared)
        let wifi_first = u8::from_str_radix(wifi_parts[0], 16).unwrap();
        let samsung_first = u8::from_str_radix("9C", 16).unwrap() & !0x02;
        assert_eq!(wifi_first, samsung_first);
        assert_eq!(wifi_parts[1], "FC");
        assert_eq!(wifi_parts[2], "01");

        // BT should start with Apple OUI (with LA bit cleared)
        let bt_first = u8::from_str_radix(bt_parts[0], 16).unwrap();
        let apple_first = u8::from_str_radix("A4", 16).unwrap() & !0x02;
        assert_eq!(bt_first, apple_first);
        assert_eq!(bt_parts[1], "83");
        assert_eq!(bt_parts[2], "E7");
    }

    #[test]
    fn test_generate_mac_pair_both_universally_administered() {
        let (wifi_mac, bt_mac) = generate_mac_pair(SAMSUNG_OUI, APPLE_OUI).unwrap();
        assert!(
            !is_locally_administered(&wifi_mac),
            "WiFi MAC should be universally administered"
        );
        assert!(
            !is_locally_administered(&bt_mac),
            "BT MAC should be universally administered"
        );
    }

    #[test]
    fn test_generate_mac_pair_invalid_oui() {
        assert!(generate_mac_pair("invalid", APPLE_OUI).is_err());
        assert!(generate_mac_pair(SAMSUNG_OUI, "invalid").is_err());
        assert!(generate_mac_pair("AA:BB", "CC:DD").is_err());
    }

    #[test]
    fn test_validate_oui_valid() {
        assert!(validate_oui("9C:FC:01"));
        assert!(validate_oui("A4:83:E7"));
        assert!(validate_oui("00:00:00"));
        assert!(validate_oui("FF:FF:FF"));
        assert!(validate_oui("aa:bb:cc")); // lowercase
        assert!(validate_oui("Aa:Bb:Cc")); // mixed case
    }

    #[test]
    fn test_validate_oui_invalid() {
        assert!(!validate_oui(""));
        assert!(!validate_oui("AA:BB"));
        assert!(!validate_oui("AA:BB:CC:DD"));
        assert!(!validate_oui("GG:HH:II"));
        assert!(!validate_oui("A:BB:CC"));
        assert!(!validate_oui("AAA:BB:CC"));
        assert!(!validate_oui("AA-BB-CC"));
        assert!(!validate_oui("AABBCC"));
    }

    #[test]
    fn test_generate_mac_lowercase_oui_input() {
        // Should accept lowercase OUI input
        let mac = generate_mac("9c:fc:01").unwrap();
        assert!(validate_mac_format(&mac));
        assert!(!is_locally_administered(&mac));
    }

    #[test]
    fn test_generate_mac_mixed_case_oui_input() {
        // Should accept mixed case OUI input
        let mac = generate_mac("9C:fc:01").unwrap();
        assert!(validate_mac_format(&mac));
        assert!(!is_locally_administered(&mac));
    }

    #[test]
    fn test_generate_mac_six_colon_separated_pairs() {
        let mac = generate_mac(SAMSUNG_OUI).unwrap();
        let parts: Vec<&str> = mac.split(':').collect();
        assert_eq!(parts.len(), 6, "MAC should have exactly 6 colon-separated parts");
        for part in &parts {
            assert_eq!(part.len(), 2, "Each MAC octet should be exactly 2 hex chars");
            assert!(
                part.chars().all(|c| c.is_ascii_hexdigit()),
                "Each MAC octet should be valid hex"
            );
        }
    }
}
