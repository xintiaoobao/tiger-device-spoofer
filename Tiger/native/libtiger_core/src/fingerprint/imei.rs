//! IMEI generation with Luhn checksum and TAC (Type Allocation Code) matching.
//!
//! IMEI format: TAC(8 digits) + SNR(6 digits) + Check(1 digit) = 15 digits total
//! - TAC: From real device database, identifies device model
//! - SNR: Random serial number
//! - Check: Luhn algorithm checksum digit

use anyhow::{bail, Result};
use rand::Rng;

/// Compute the Luhn checksum digit for a partial IMEI (first 14 digits).
///
/// The Luhn algorithm:
/// 1. Starting from the rightmost digit, double every second digit.
/// 2. If doubling results in a value > 9, subtract 9.
/// 3. Sum all digits.
/// 4. The check digit is `(10 - (sum % 10)) % 10`.
pub fn luhn_checksum(partial: &str) -> u8 {
    let digits: Vec<u8> = partial
        .bytes()
        .map(|b| b - b'0')
        .collect();

    let mut sum: u32 = 0;
    // For a 14-digit partial, positions are 0..14.
    // When computing the check digit, the check digit will be at position 14 (index 14, 1-indexed position 15).
    // We double digits at even positions from the right of the full 15-digit number.
    // In the 14-digit partial (indices 0..13), the rightmost is index 13.
    // In the full 15-digit IMEI, index 13 is at position 2 from right, so it gets doubled.
    // Pattern: starting from the rightmost of partial, alternate double/no-double starting with double.
    for (i, &d) in digits.iter().rev().enumerate() {
        let val = if i % 2 == 0 {
            // Double this digit (even positions from right of partial = odd positions from right of full IMEI)
            let doubled = d * 2;
            if doubled > 9 { doubled - 9 } else { doubled }
        } else {
            d
        };
        sum += val as u32;
    }

    ((10 - (sum % 10)) % 10) as u8
}

/// Verify that a complete IMEI (15 digits) passes Luhn checksum validation.
///
/// Returns `true` if the IMEI is exactly 15 digits and the Luhn sum is divisible by 10.
pub fn luhn_verify(imei: &str) -> bool {
    if imei.len() != 15 || !imei.chars().all(|c| c.is_ascii_digit()) {
        return false;
    }

    let digits: Vec<u8> = imei
        .bytes()
        .map(|b| b - b'0')
        .collect();

    let mut sum: u32 = 0;
    // Standard Luhn: from the rightmost digit, double every second digit.
    for (i, &d) in digits.iter().rev().enumerate() {
        let val = if i % 2 == 1 {
            // Double digits at odd positions from the right (i.e., even indices from right, 0-indexed)
            let doubled = d * 2;
            if doubled > 9 { doubled - 9 } else { doubled }
        } else {
            d
        };
        sum += val as u32;
    }

    sum % 10 == 0
}

/// Generate a valid IMEI given an 8-digit TAC (Type Allocation Code).
///
/// The TAC identifies the device model and comes from the DeviceDB.
/// A random 6-digit SNR (Serial Number) is generated, then the Luhn
/// check digit is appended to form a valid 15-digit IMEI.
///
/// # Errors
/// Returns an error if the TAC is not exactly 8 ASCII digits.
pub fn generate_imei(tac: &str) -> Result<String> {
    validate_tac(tac)?;

    let mut rng = rand::thread_rng();
    let snr: String = (0..6).map(|_| rng.gen_range(0..10).to_string()).collect();

    let partial = format!("{}{}", tac, snr);
    let check = luhn_checksum(&partial);

    Ok(format!("{}{}", partial, check))
}

/// Generate two different valid IMEIs for dual-SIM devices.
///
/// Both IMEIs share the same TAC (same device model) but have different
/// random SNR values, simulating a dual-SIM phone with two IMEI slots.
///
/// # Errors
/// Returns an error if the TAC is not exactly 8 ASCII digits.
pub fn generate_imei_pair(tac: &str) -> Result<(String, String)> {
    validate_tac(tac)?;

    let imei1 = generate_imei(tac)?;

    // Generate second IMEI, ensuring it differs from the first
    loop {
        let imei2 = generate_imei(tac)?;
        if imei2 != imei1 {
            return Ok((imei1, imei2));
        }
    }
}

/// Validate that a TAC string is exactly 8 ASCII digits.
fn validate_tac(tac: &str) -> Result<()> {
    if tac.len() != 8 {
        bail!(
            "TAC must be exactly 8 digits, got {} digits: '{}'",
            tac.len(),
            tac
        );
    }
    if !tac.chars().all(|c| c.is_ascii_digit()) {
        bail!("TAC must contain only ASCII digits: '{}'", tac);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    // Known IMEI test vectors (publicly available test IMEIs)
    const KNOWN_VALID_IMEIS: &[&str] = &[
        "490154203237518", // Standard test IMEI
        "353588410557523", // Another known valid IMEI
        "013227001234560", // ITU test IMEI
    ];

    #[test]
    fn test_luhn_checksum_known_vectors() {
        // For "49015420323751", check digit should be 8
        assert_eq!(luhn_checksum("49015420323751"), 8);
        // For "35358841055752", check digit should be 3
        assert_eq!(luhn_checksum("35358841055752"), 3);
        // For "01322700123456", check digit should be 0
        assert_eq!(luhn_checksum("01322700123456"), 0);
    }

    #[test]
    fn test_luhn_verify_known_valid() {
        for imei in KNOWN_VALID_IMEIS {
            assert!(
                luhn_verify(imei),
                "Known valid IMEI '{}' failed Luhn verification",
                imei
            );
        }
    }

    #[test]
    fn test_luhn_verify_rejects_tampered() {
        // Take a known valid IMEI and tamper with one digit
        let valid = "490154203237518";
        assert!(luhn_verify(valid));

        // Flip the 5th digit: '5' -> '6'
        let tampered = "490164203237518";
        assert!(
            !luhn_verify(tampered),
            "Tampered IMEI should fail Luhn verification"
        );

        // Flip the last digit (check digit): '8' -> '9'
        let tampered_check = "490154203237519";
        assert!(
            !luhn_verify(tampered_check),
            "IMEI with wrong check digit should fail"
        );
    }

    #[test]
    fn test_luhn_verify_rejects_invalid_length() {
        assert!(!luhn_verify("1234567890")); // Too short
        assert!(!luhn_verify("1234567890123456")); // Too long
        assert!(!luhn_verify("")); // Empty
    }

    #[test]
    fn test_luhn_verify_rejects_non_digits() {
        assert!(!luhn_verify("49015420323751A"));
        assert!(!luhn_verify("4901542032375 8"));
        assert!(!luhn_verify("49015420323751!"));
    }

    #[test]
    fn test_generate_imei_valid_length() {
        let tac = "35397012"; // Samsung TAC
        let imei = generate_imei(tac).unwrap();
        assert_eq!(imei.len(), 15, "IMEI must be exactly 15 digits");
        assert!(
            imei.chars().all(|c| c.is_ascii_digit()),
            "IMEI must contain only digits"
        );
    }

    #[test]
    fn test_generate_imei_passes_luhn() {
        let tac = "35397012";
        for _ in 0..100 {
            let imei = generate_imei(tac).unwrap();
            assert!(
                luhn_verify(&imei),
                "Generated IMEI '{}' failed Luhn verification",
                imei
            );
        }
    }

    #[test]
    fn test_generate_imei_starts_with_tac() {
        let tac = "86789012";
        let imei = generate_imei(tac).unwrap();
        assert!(
            imei.starts_with(tac),
            "IMEI '{}' should start with TAC '{}'",
            imei,
            tac
        );
    }

    #[test]
    fn test_generate_imei_randomness() {
        let tac = "35397012";
        let mut imeis = HashSet::new();
        for _ in 0..50 {
            imeis.insert(generate_imei(tac).unwrap());
        }
        // With 6 random digits (10^6 = 1,000,000 possibilities),
        // 50 calls should produce at least 45 unique IMEIs
        assert!(
            imeis.len() >= 45,
            "Expected at least 45 unique IMEIs from 50 generations, got {}",
            imeis.len()
        );
    }

    #[test]
    fn test_generate_imei_invalid_tac_length() {
        assert!(generate_imei("1234567").is_err()); // 7 digits
        assert!(generate_imei("123456789").is_err()); // 9 digits
        assert!(generate_imei("").is_err()); // Empty
        assert!(generate_imei("12").is_err()); // Too short
    }

    #[test]
    fn test_generate_imei_invalid_tac_non_digits() {
        assert!(generate_imei("1234567a").is_err());
        assert!(generate_imei("1234 678").is_err());
        assert!(generate_imei("abcdefgh").is_err());
        assert!(generate_imei("1234-678").is_err());
    }

    #[test]
    fn test_generate_imei_pair_both_valid() {
        let tac = "35397012";
        let (imei1, imei2) = generate_imei_pair(tac).unwrap();

        assert_eq!(imei1.len(), 15);
        assert_eq!(imei2.len(), 15);
        assert!(luhn_verify(&imei1));
        assert!(luhn_verify(&imei2));
    }

    #[test]
    fn test_generate_imei_pair_different() {
        let tac = "35397012";
        let (imei1, imei2) = generate_imei_pair(tac).unwrap();
        assert_ne!(imei1, imei2, "Dual-SIM IMEIs must be different");
    }

    #[test]
    fn test_generate_imei_pair_same_tac() {
        let tac = "35397012";
        let (imei1, imei2) = generate_imei_pair(tac).unwrap();
        assert!(imei1.starts_with(tac));
        assert!(imei2.starts_with(tac));
    }

    #[test]
    fn test_generate_imei_pair_invalid_tac() {
        assert!(generate_imei_pair("1234567").is_err());
        assert!(generate_imei_pair("abcdefgh").is_err());
    }

    #[test]
    fn test_luhn_checksum_all_zeros() {
        // "00000000000000" -> check digit
        let check = luhn_checksum("00000000000000");
        let imei = format!("00000000000000{}", check);
        assert!(luhn_verify(&imei));
    }

    #[test]
    fn test_luhn_checksum_all_nines() {
        let check = luhn_checksum("99999999999999");
        let imei = format!("99999999999999{}", check);
        assert!(luhn_verify(&imei));
    }

    #[test]
    fn test_roundtrip_checksum_verify() {
        // For any 14-digit string, computing checksum and appending should produce a valid IMEI
        let test_partials = [
            "12345678901234",
            "00000000000000",
            "99999999999999",
            "35397012345678",
            "86150903111111",
        ];

        for partial in test_partials {
            let check = luhn_checksum(partial);
            let imei = format!("{}{}", partial, check);
            assert!(
                luhn_verify(&imei),
                "Roundtrip failed for partial '{}': IMEI '{}' with check digit {}",
                partial,
                imei,
                check
            );
        }
    }
}
