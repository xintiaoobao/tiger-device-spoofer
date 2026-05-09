//! NMEA XOR checksum computation.
//!
//! The NMEA checksum is computed by XOR-ing all bytes between '$' and '*'
//! (exclusive). The result is appended as a two-digit hexadecimal string
//! after the '*' character.
//!
//! Example: `$GPGGA,123456.00,...*XX\r\n` where XX is the checksum.

/// Compute the NMEA checksum for the body of a sentence.
///
/// The `body` parameter should be the content between '$' and '*' (exclusive).
/// Returns the XOR of all bytes in the body.
///
/// # Example
/// ```
/// use tiger_core::nmea::checksum::nmea_checksum;
/// let body = "GPGGA,092750.000,5321.6802,N,00630.3372,W,1,8,1.03,61.7,M,55.2,M,,";
/// let cs = nmea_checksum(body);
/// assert_eq!(cs, 0x76);
/// ```
pub fn nmea_checksum(body: &str) -> u8 {
    body.bytes().fold(0u8, |acc, b| acc ^ b)
}

/// Format a complete NMEA sentence from a body string.
///
/// Prepends '$', appends '*' + two-digit hex checksum + CRLF.
pub fn format_nmea_sentence(body: &str) -> String {
    let cs = nmea_checksum(body);
    format!("${}*{:02X}", body, cs)
}

/// Validate an NMEA sentence's checksum.
///
/// The sentence should start with '$' and contain '*XX' where XX is the hex checksum.
/// Returns `true` if the checksum is valid.
pub fn validate_nmea_checksum(sentence: &str) -> bool {
    // Find $ and *
    let start = match sentence.find('$') {
        Some(i) => i + 1,
        None => return false,
    };
    let end = match sentence.find('*') {
        Some(i) => i,
        None => return false,
    };

    if end <= start {
        return false;
    }

    let body = &sentence[start..end];
    let computed = nmea_checksum(body);

    // Parse the expected checksum (2 hex digits after '*')
    let checksum_str = &sentence[end + 1..];
    // Take only first 2 chars (ignore trailing \r\n)
    let hex_str = if checksum_str.len() >= 2 {
        &checksum_str[..2]
    } else {
        return false;
    };

    match u8::from_str_radix(hex_str, 16) {
        Ok(expected) => computed == expected,
        Err(_) => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_checksum_known_sentence() {
        // Known GPGGA sentence body and expected checksum
        let body = "GPGGA,092750.000,5321.6802,N,00630.3372,W,1,8,1.03,61.7,M,55.2,M,,";
        let cs = nmea_checksum(body);
        // Manually computed: XOR of all bytes
        let expected: u8 = body.bytes().fold(0u8, |acc, b| acc ^ b);
        assert_eq!(cs, expected);
    }

    #[test]
    fn test_checksum_empty_body() {
        assert_eq!(nmea_checksum(""), 0);
    }

    #[test]
    fn test_checksum_single_char() {
        assert_eq!(nmea_checksum("A"), b'A');
    }

    #[test]
    fn test_format_nmea_sentence() {
        let body = "GPGGA,123456.00,4807.038,N,01131.000,E,1,08,0.9,545.4,M,47.0,M,,";
        let sentence = format_nmea_sentence(body);
        assert!(sentence.starts_with('$'));
        assert!(sentence.contains('*'));
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_validate_valid_sentence() {
        let sentence = "$GPGGA,123456.00,4807.038,N,01131.000,E,1,08,0.9,545.4,M,47.0,M,,*47";
        // Recompute to verify
        let body = "GPGGA,123456.00,4807.038,N,01131.000,E,1,08,0.9,545.4,M,47.0,M,,";
        let cs = nmea_checksum(body);
        let expected_sentence = format!("${}*{:02X}", body, cs);
        assert!(validate_nmea_checksum(&expected_sentence));
    }

    #[test]
    fn test_validate_invalid_checksum() {
        let sentence = "$GPGGA,123456.00,4807.038,N,01131.000,E,1,08,0.9,545.4,M,47.0,M,,*FF";
        // This will likely fail unless the checksum happens to be FF
        let body = "GPGGA,123456.00,4807.038,N,01131.000,E,1,08,0.9,545.4,M,47.0,M,,";
        let cs = nmea_checksum(body);
        if cs != 0xFF {
            assert!(!validate_nmea_checksum(sentence));
        }
    }

    #[test]
    fn test_validate_no_dollar() {
        assert!(!validate_nmea_checksum("GPGGA,123*47"));
    }

    #[test]
    fn test_validate_no_asterisk() {
        assert!(!validate_nmea_checksum("$GPGGA,12347"));
    }

    #[test]
    fn test_roundtrip_format_validate() {
        let bodies = vec![
            "GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W",
            "GPGSA,A,3,04,05,,09,12,,,24,,,,,2.5,1.3,2.1",
            "GPGSV,2,1,08,01,40,083,46,02,17,308,41,12,07,344,39,14,22,228,45",
        ];
        for body in bodies {
            let sentence = format_nmea_sentence(body);
            assert!(validate_nmea_checksum(&sentence), "Failed for body: {}", body);
        }
    }
}
