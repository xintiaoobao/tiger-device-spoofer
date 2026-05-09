//! Chinese mobile phone number generation.
//!
//! Generates valid 11-digit Chinese mobile numbers using real carrier prefixes.
//! Prefix segments: 130-139, 145-149, 150-159, 166, 170-179, 180-189.
//!
//! Format: `1XX-XXXX-XXXX` (stored without dashes as 11 digits)

use rand::Rng;

/// Valid Chinese mobile phone number prefixes (3 digits).
///
/// These cover China Mobile, China Unicom, and China Telecom segments.
const PHONE_PREFIXES: &[u32] = &[
    // China Mobile (中国移动)
    130, 131, 132, 133, 134, 135, 136, 137, 138, 139,
    // China Unicom (中国联通) / Telecom extended
    145, 146, 147, 148, 149,
    // Mixed carriers
    150, 151, 152, 153, 154, 155, 156, 157, 158, 159,
    // Virtual operators
    166,
    // Extended segments
    170, 171, 172, 173, 174, 175, 176, 177, 178, 179,
    // China Telecom (中国电信) / newer segments
    180, 181, 182, 183, 184, 185, 186, 187, 188, 189,
];

/// Generate a random valid Chinese mobile phone number.
///
/// # Format
/// - 11 digits total
/// - First 3 digits: carrier prefix (130-189 range)
/// - Remaining 8 digits: random subscriber number
///
/// # Arguments
/// - `rng`: Random number generator
///
/// # Returns
/// An 11-digit phone number string (e.g., "13812345678").
pub fn generate_phone_number<R: Rng>(rng: &mut R) -> String {
    let prefix_idx = rng.gen_range(0..PHONE_PREFIXES.len());
    let prefix = PHONE_PREFIXES[prefix_idx];

    // Generate 8 random digits for the subscriber number
    let subscriber: u32 = rng.gen_range(0..100_000_000);

    format!("{}{:08}", prefix, subscriber)
}

/// Validate that a phone number has the correct format.
///
/// # Rules
/// - Exactly 11 digits
/// - Starts with a valid prefix (130-189 range)
pub fn is_valid_phone(phone: &str) -> bool {
    if phone.len() != 11 {
        return false;
    }
    if !phone.chars().all(|c| c.is_ascii_digit()) {
        return false;
    }
    let prefix: u32 = match phone[..3].parse() {
        Ok(p) => p,
        Err(_) => return false,
    };
    PHONE_PREFIXES.contains(&prefix)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::SeedableRng;
    use rand::rngs::StdRng;

    #[test]
    fn test_generate_phone_number_length() {
        let mut rng = StdRng::seed_from_u64(42);
        for _ in 0..100 {
            let phone = generate_phone_number(&mut rng);
            assert_eq!(phone.len(), 11);
        }
    }

    #[test]
    fn test_generate_phone_number_all_digits() {
        let mut rng = StdRng::seed_from_u64(42);
        for _ in 0..100 {
            let phone = generate_phone_number(&mut rng);
            assert!(phone.chars().all(|c| c.is_ascii_digit()));
        }
    }

    #[test]
    fn test_generate_phone_number_valid_prefix() {
        let mut rng = StdRng::seed_from_u64(42);
        for _ in 0..100 {
            let phone = generate_phone_number(&mut rng);
            let prefix: u32 = phone[..3].parse().unwrap();
            assert!(
                PHONE_PREFIXES.contains(&prefix),
                "Invalid prefix: {} in phone: {}",
                prefix,
                phone
            );
        }
    }

    #[test]
    fn test_is_valid_phone() {
        assert!(is_valid_phone("13812345678"));
        assert!(is_valid_phone("18900000000"));
        assert!(is_valid_phone("16612345678"));

        // Invalid cases
        assert!(!is_valid_phone("1381234567"));   // Too short
        assert!(!is_valid_phone("138123456789")); // Too long
        assert!(!is_valid_phone("12012345678"));  // Invalid prefix
        assert!(!is_valid_phone("1381234567a"));  // Non-digit
    }

    #[test]
    fn test_generate_phone_number_variety() {
        let mut rng = StdRng::seed_from_u64(42);
        let phones: std::collections::HashSet<String> =
            (0..50).map(|_| generate_phone_number(&mut rng)).collect();
        // Should generate mostly unique numbers
        assert!(phones.len() >= 45);
    }
}
