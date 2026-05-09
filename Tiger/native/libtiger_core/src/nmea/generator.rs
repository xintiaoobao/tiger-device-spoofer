//! NMEA sentence generation functions.
//!
//! Implements:
//! - `generate_gpgga`: GPS fix data
//! - `generate_gprmc`: Recommended minimum
//! - `generate_gpgsv`: GPS satellites in view
//! - `generate_gpgsa`: GPS DOP and active satellites
//! - `generate_glgsv`: GLONASS satellites in view
//! - `generate_gngga`: Combined GNSS fix data
//!
//! Helper functions:
//! - `decimal_to_dm`: Convert decimal degrees to NMEA degrees-minutes format
//! - `nmea_checksum`: XOR checksum (re-exported from checksum module)

use chrono::{Datelike, NaiveDate, NaiveTime, Timelike, Utc};

use super::checksum::format_nmea_sentence;
use super::{Constellation, GeoPosition, SatelliteInfo};

// Re-export nmea_checksum from the checksum module for convenience.
pub use super::checksum::nmea_checksum;

// ─────────────────────────────────────────────────────────────────────────────
// Helper: Decimal degrees → NMEA Degrees-Minutes format
// ─────────────────────────────────────────────────────────────────────────────

/// Convert decimal degrees to NMEA degrees-minutes format.
///
/// For latitude: returns (DDMM.MMMM, 'N' or 'S')
/// For longitude: returns (DDDMM.MMMM, 'E' or 'W')
///
/// The `is_longitude` flag determines whether to use 2-digit (lat) or 3-digit (lng) degree field.
///
/// # Examples
/// ```
/// use tiger_core::nmea::generator::decimal_to_dm;
/// let (dm, dir) = decimal_to_dm(48.1173, false);
/// assert_eq!(dir, 'N');
/// assert!(dm.starts_with("4807."));
/// ```
pub fn decimal_to_dm(degrees: f64, is_longitude: bool) -> (String, char) {
    let direction = if is_longitude {
        if degrees >= 0.0 { 'E' } else { 'W' }
    } else {
        if degrees >= 0.0 { 'N' } else { 'S' }
    };

    let abs_deg = degrees.abs();
    let deg_int = abs_deg.floor() as u32;
    let minutes = (abs_deg - deg_int as f64) * 60.0;

    let formatted = if is_longitude {
        format!("{:03}{:07.4}", deg_int, minutes)
    } else {
        format!("{:02}{:07.4}", deg_int, minutes)
    };

    (formatted, direction)
}

/// Convert decimal degrees to NMEA degrees-minutes format (string only).
///
/// Returns the DDMM.MMMM (latitude) or DDDMM.MMMM (longitude) string
/// without the direction character. Uses absolute value of degrees.
///
/// # Parameters
/// - `degrees`: Decimal degrees (positive or negative)
/// - `is_longitude`: If true, uses 3-digit degree field (DDD); otherwise 2-digit (DD)
///
/// # Examples
/// ```
/// use tiger_core::nmea::generator::decimal_to_dm_string;
/// let dm = decimal_to_dm_string(48.1173, false);
/// assert!(dm.starts_with("4807."));
/// ```
pub fn decimal_to_dm_string(degrees: f64, is_longitude: bool) -> String {
    let (dm, _) = decimal_to_dm(degrees, is_longitude);
    dm
}


// ─────────────────────────────────────────────────────────────────────────────
// GPGGA — GPS Fix Data
// ─────────────────────────────────────────────────────────────────────────────

/// Generate a `$GPGGA` sentence (GPS fix data).
///
/// Format: `$GPGGA,HHMMSS.SS,DDMM.MMMM,N/S,DDDMM.MMMM,E/W,1,SS,H.H,ALT.A,M,0.0,M,,*XX`
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees (-90 to 90)
/// - `lng`: Longitude in decimal degrees (-180 to 180)
/// - `alt`: Altitude in meters above mean sea level
/// - `sats`: Number of satellites in use (0-99)
/// - `time`: UTC time for the fix
///
/// # Returns
/// A complete NMEA sentence string with checksum.
pub fn generate_gpgga(lat: f64, lng: f64, alt: f64, sats: u8, time: &NaiveTime) -> String {
    let (lat_dm, lat_dir) = decimal_to_dm(lat, false);
    let (lng_dm, lng_dir) = decimal_to_dm(lng, true);

    let time_str = format!(
        "{:02}{:02}{:02}.{:02}",
        time.hour(),
        time.minute(),
        time.second(),
        time.nanosecond() / 10_000_000 // centiseconds
    );

    // HDOP: approximate from satellite count (more sats = lower HDOP)
    let hdop = if sats >= 12 {
        0.7
    } else if sats >= 8 {
        0.9
    } else if sats >= 5 {
        1.3
    } else {
        2.5
    };

    let body = format!(
        "GPGGA,{},{},{},{},{},1,{:02},{:.1},{:.1},M,0.0,M,,",
        time_str, lat_dm, lat_dir, lng_dm, lng_dir, sats, hdop, alt
    );

    format_nmea_sentence(&body)
}

// ─────────────────────────────────────────────────────────────────────────────
// GPRMC — Recommended Minimum Navigation Information
// ─────────────────────────────────────────────────────────────────────────────

/// Generate a `$GPRMC` sentence (recommended minimum).
///
/// Format: `$GPRMC,HHMMSS.SS,A,DDMM.MMMM,N/S,DDDMM.MMMM,E/W,SPD,BRG,DDMMYY,,,A*XX`
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees
/// - `lng`: Longitude in decimal degrees
/// - `speed_knots`: Speed over ground in knots
/// - `bearing`: Course over ground in degrees (0-360)
/// - `time`: UTC time
/// - `date`: UTC date
///
/// # Returns
/// A complete NMEA sentence string with checksum.
pub fn generate_gprmc(
    lat: f64,
    lng: f64,
    speed_knots: f32,
    bearing: f32,
    time: &NaiveTime,
    date: &NaiveDate,
) -> String {
    let (lat_dm, lat_dir) = decimal_to_dm(lat, false);
    let (lng_dm, lng_dir) = decimal_to_dm(lng, true);

    let time_str = format!(
        "{:02}{:02}{:02}.{:02}",
        time.hour(),
        time.minute(),
        time.second(),
        time.nanosecond() / 10_000_000
    );

    let date_str = format!(
        "{:02}{:02}{:02}",
        date.day(),
        date.month(),
        date.year() % 100
    );

    let body = format!(
        "GPRMC,{},A,{},{},{},{},{:.1},{:.1},{},,,A",
        time_str, lat_dm, lat_dir, lng_dm, lng_dir, speed_knots, bearing, date_str
    );

    format_nmea_sentence(&body)
}


// ─────────────────────────────────────────────────────────────────────────────
// GPGSV — GPS Satellites in View
// ─────────────────────────────────────────────────────────────────────────────

/// Generate `$GPGSV` sentences (GPS satellites in view).
///
/// Each sentence contains at most 4 satellites. Multiple sentences are generated
/// if there are more than 4 GPS satellites.
///
/// Format per satellite: `svid,elevation,azimuth,cn0`
///
/// # Parameters
/// - `satellites`: Slice of satellite info (only GPS constellation satellites are used)
///
/// # Returns
/// A vector of complete NMEA sentences with checksums.
pub fn generate_gpgsv(satellites: &[SatelliteInfo]) -> Vec<String> {
    // Filter to GPS-only satellites
    let gps_sats: Vec<&SatelliteInfo> = satellites
        .iter()
        .filter(|s| s.constellation == Constellation::Gps)
        .collect();

    generate_gsv_sentences("GPGSV", &gps_sats)
}

/// Generate `$GLGSV` sentences (GLONASS satellites in view).
///
/// Same format as GPGSV but for GLONASS constellation.
pub fn generate_glgsv(satellites: &[SatelliteInfo]) -> Vec<String> {
    let glonass_sats: Vec<&SatelliteInfo> = satellites
        .iter()
        .filter(|s| s.constellation == Constellation::Glonass)
        .collect();

    generate_gsv_sentences("GLGSV", &glonass_sats)
}

/// Internal helper to generate GSV sentences for any constellation prefix.
fn generate_gsv_sentences(prefix: &str, sats: &[&SatelliteInfo]) -> Vec<String> {
    if sats.is_empty() {
        // Even with no satellites, emit one sentence indicating 0 in view
        let body = format!("{},1,1,00", prefix);
        return vec![format_nmea_sentence(&body)];
    }

    let total_sats = sats.len();
    let total_msgs = (total_sats + 3) / 4; // ceil(total / 4)
    let mut sentences = Vec::with_capacity(total_msgs);

    for msg_idx in 0..total_msgs {
        let start = msg_idx * 4;
        let end = std::cmp::min(start + 4, total_sats);
        let chunk = &sats[start..end];

        let mut body = format!(
            "{},{},{},{:02}",
            prefix,
            total_msgs,
            msg_idx + 1,
            total_sats
        );

        for sat in chunk {
            body.push_str(&format!(
                ",{:02},{:02},{:03},{:02}",
                sat.svid, sat.elevation, sat.azimuth, sat.cn0_dbhz
            ));
        }

        sentences.push(format_nmea_sentence(&body));
    }

    sentences
}


// ─────────────────────────────────────────────────────────────────────────────
// GPGSA — GPS DOP and Active Satellites
// ─────────────────────────────────────────────────────────────────────────────

/// Generate a `$GPGSA` sentence (DOP and active satellites).
///
/// Format: `$GPGSA,A,3,sv1,sv2,...,sv12,PDOP,HDOP,VDOP*XX`
///
/// The sentence lists up to 12 active satellite PRN numbers and provides
/// dilution of precision values.
///
/// # Parameters
/// - `satellites`: Slice of satellite info (GPS satellites used for fix)
///
/// # Returns
/// A complete NMEA sentence string with checksum.
pub fn generate_gpgsa(satellites: &[SatelliteInfo]) -> String {
    let gps_sats: Vec<&SatelliteInfo> = satellites
        .iter()
        .filter(|s| s.constellation == Constellation::Gps)
        .take(12) // Max 12 satellite slots in GPGSA
        .collect();

    // Fix mode: 3 = 3D fix (if >= 4 sats), 2 = 2D fix (3 sats), 1 = no fix
    let fix_mode = if gps_sats.len() >= 4 {
        3
    } else if gps_sats.len() >= 3 {
        2
    } else {
        1
    };

    let mut body = format!("GPGSA,A,{}", fix_mode);

    // Add up to 12 satellite PRN numbers
    for i in 0..12 {
        if i < gps_sats.len() {
            body.push_str(&format!(",{:02}", gps_sats[i].svid));
        } else {
            body.push(',');
        }
    }

    // Calculate DOP values based on satellite geometry (simplified)
    let (pdop, hdop, vdop) = calculate_dop(gps_sats.len());
    body.push_str(&format!(",{:.1},{:.1},{:.1}", pdop, hdop, vdop));

    format_nmea_sentence(&body)
}

/// Generate a `$GPGSA` sentence with explicit PRN list and DOP values.
///
/// Format: `$GPGSA,A,3,prn1,prn2,...,PDOP,HDOP,VDOP*XX`
///
/// This is a convenience function that accepts raw PRN numbers and explicit
/// DOP values, useful when the caller already has computed DOP.
///
/// # Parameters
/// - `satellite_prns`: Slice of satellite PRN numbers (max 12 used)
/// - `pdop`: Position Dilution of Precision
/// - `hdop`: Horizontal Dilution of Precision
/// - `vdop`: Vertical Dilution of Precision
///
/// # Returns
/// A complete NMEA sentence string with checksum.
pub fn generate_gpgsa_explicit(satellite_prns: &[u8], pdop: f32, hdop: f32, vdop: f32) -> String {
    let prn_count = satellite_prns.len().min(12);

    // Fix mode: 3 = 3D fix (if >= 4 sats), 2 = 2D fix (3 sats), 1 = no fix
    let fix_mode = if prn_count >= 4 {
        3
    } else if prn_count >= 3 {
        2
    } else {
        1
    };

    let mut body = format!("GPGSA,A,{}", fix_mode);

    // Add up to 12 satellite PRN numbers
    for i in 0..12 {
        if i < prn_count {
            body.push_str(&format!(",{:02}", satellite_prns[i]));
        } else {
            body.push(',');
        }
    }

    body.push_str(&format!(",{:.1},{:.1},{:.1}", pdop, hdop, vdop));

    format_nmea_sentence(&body)
}

/// Calculate approximate DOP values based on satellite count.
///
/// In reality, DOP depends on satellite geometry, but for spoofing purposes
/// we use a reasonable approximation based on count.
fn calculate_dop(sat_count: usize) -> (f64, f64, f64) {
    let (pdop, hdop, vdop) = match sat_count {
        0..=2 => (99.9, 99.9, 99.9),
        3 => (4.0, 3.2, 2.4),
        4 => (3.0, 2.1, 2.1),
        5 => (2.5, 1.5, 2.0),
        6 => (2.1, 1.3, 1.7),
        7 => (1.8, 1.1, 1.4),
        8 => (1.5, 0.9, 1.2),
        9 => (1.3, 0.8, 1.0),
        10 => (1.2, 0.7, 0.9),
        11 => (1.1, 0.7, 0.8),
        _ => (1.0, 0.6, 0.8), // 12+
    };
    (pdop, hdop, vdop)
}


// ─────────────────────────────────────────────────────────────────────────────
// GNGGA — Combined GNSS Fix Data
// ─────────────────────────────────────────────────────────────────────────────

/// Generate a `$GNGGA` sentence (combined GNSS fix data).
///
/// Same format as GPGGA but uses the GN talker ID to indicate multi-constellation.
/// Uses all satellites regardless of constellation for the satellite count.
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees
/// - `lng`: Longitude in decimal degrees
/// - `alt`: Altitude in meters
/// - `satellites`: All satellites (all constellations)
/// - `time`: UTC time
///
/// # Returns
/// A complete NMEA sentence string with checksum.
pub fn generate_gngga(
    lat: f64,
    lng: f64,
    alt: f64,
    satellites: &[SatelliteInfo],
    time: &NaiveTime,
) -> String {
    let (lat_dm, lat_dir) = decimal_to_dm(lat, false);
    let (lng_dm, lng_dir) = decimal_to_dm(lng, true);

    let sats = satellites.len().min(99) as u8;

    let time_str = format!(
        "{:02}{:02}{:02}.{:02}",
        time.hour(),
        time.minute(),
        time.second(),
        time.nanosecond() / 10_000_000
    );

    let hdop = if sats >= 12 {
        0.7
    } else if sats >= 8 {
        0.9
    } else if sats >= 5 {
        1.3
    } else {
        2.5
    };

    let body = format!(
        "GNGGA,{},{},{},{},{},1,{:02},{:.1},{:.1},M,0.0,M,,",
        time_str, lat_dm, lat_dir, lng_dm, lng_dir, sats, hdop, alt
    );

    format_nmea_sentence(&body)
}

// ─────────────────────────────────────────────────────────────────────────────
// NmeaGeneratorImpl — Trait implementation
// ─────────────────────────────────────────────────────────────────────────────

/// Default NMEA generator implementation.
pub struct NmeaGeneratorImpl;

impl NmeaGeneratorImpl {
    pub fn new() -> Self {
        Self
    }

    /// Generate a default set of satellites for a given position.
    /// Produces GPS satellites and GLONASS satellites with
    /// plausible elevation/azimuth/CN0 values.
    pub fn generate_default_satellites(sat_count: u8) -> Vec<SatelliteInfo> {
        use rand::Rng;
        let mut rng = rand::thread_rng();
        let mut sats = Vec::new();

        let total = sat_count as usize;

        // GPS satellites (PRN 1-32)
        let gps_count = (total * 2 / 3).max(4).min(total);
        for i in 0..gps_count {
            let svid = (i as u32 % 32) + 1;
            let elevation = rng.gen_range(5..85);
            let azimuth = rng.gen_range(0..360);
            let cn0 = rng.gen_range(20..50);
            sats.push(SatelliteInfo {
                svid,
                elevation,
                azimuth,
                cn0_dbhz: cn0,
                constellation: Constellation::Gps,
            });
        }

        // GLONASS satellites (PRN 65-96)
        let glonass_count = total.saturating_sub(gps_count);
        for i in 0..glonass_count {
            let svid = 65 + (i as u32 % 24);
            let elevation = rng.gen_range(10..75);
            let azimuth = rng.gen_range(0..360);
            let cn0 = rng.gen_range(18..45);
            sats.push(SatelliteInfo {
                svid,
                elevation,
                azimuth,
                cn0_dbhz: cn0,
                constellation: Constellation::Glonass,
            });
        }

        sats
    }
}

impl super::NmeaGenerator for NmeaGeneratorImpl {
    fn generate_gpgga(&self, pos: &GeoPosition, satellites: &[SatelliteInfo]) -> String {
        let now = Utc::now().naive_utc().time();
        let sats = satellites.len().min(99) as u8;
        generate_gpgga(pos.latitude, pos.longitude, pos.altitude, sats, &now)
    }

    fn generate_gprmc(&self, pos: &GeoPosition) -> String {
        let now = Utc::now().naive_utc();
        let speed_knots = (pos.speed_kmh / 1.852) as f32;
        let time = now.time();
        let date = NaiveDate::from_ymd_opt(
            now.year(),
            now.month(),
            now.day(),
        ).unwrap();
        generate_gprmc(
            pos.latitude,
            pos.longitude,
            speed_knots,
            pos.bearing as f32,
            &time,
            &date,
        )
    }

    fn generate_gpgsv(&self, satellites: &[SatelliteInfo]) -> Vec<String> {
        generate_gpgsv(satellites)
    }

    fn generate_gpgsa(&self, satellites: &[SatelliteInfo]) -> String {
        generate_gpgsa(satellites)
    }

    fn generate_glgsv(&self, satellites: &[SatelliteInfo]) -> Vec<String> {
        generate_glgsv(satellites)
    }

    fn generate_gngga(&self, pos: &GeoPosition, satellites: &[SatelliteInfo]) -> String {
        let now = Utc::now().naive_utc().time();
        generate_gngga(pos.latitude, pos.longitude, pos.altitude, satellites, &now)
    }

    fn generate_all(&self, pos: &GeoPosition) -> Vec<String> {
        let satellites = NmeaGeneratorImpl::generate_default_satellites(10);
        let now = Utc::now().naive_utc();
        let speed_knots = (pos.speed_kmh / 1.852) as f32;
        let time = now.time();
        let date = NaiveDate::from_ymd_opt(
            now.year(),
            now.month(),
            now.day(),
        ).unwrap();

        let mut sentences = Vec::new();

        // GPGGA
        sentences.push(generate_gpgga(
            pos.latitude,
            pos.longitude,
            pos.altitude,
            satellites.len().min(99) as u8,
            &time,
        ));

        // GPRMC
        sentences.push(generate_gprmc(
            pos.latitude,
            pos.longitude,
            speed_knots,
            pos.bearing as f32,
            &time,
            &date,
        ));

        // GPGSV
        sentences.extend(generate_gpgsv(&satellites));

        // GPGSA
        sentences.push(generate_gpgsa(&satellites));

        // GLGSV
        sentences.extend(generate_glgsv(&satellites));

        // GNGGA
        sentences.push(generate_gngga(
            pos.latitude,
            pos.longitude,
            pos.altitude,
            &satellites,
            &time,
        ));

        sentences
    }

    fn generate_cell_info(
        &self,
        pos: &GeoPosition,
        operator_mcc_mnc: (u32, u32),
    ) -> Vec<super::CellInfo> {
        super::cell_gen::generate_cell_info(pos.latitude, pos.longitude, operator_mcc_mnc)
    }

    fn generate_wifi_scan(&self, pos: &GeoPosition) -> Vec<super::WifiAp> {
        super::wifi_gen::generate_wifi_scan(pos.latitude, pos.longitude)
    }
}


// ─────────────────────────────────────────────────────────────────────────────
// Unit Tests
// ─────────────────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;
    use crate::nmea::checksum::validate_nmea_checksum;

    #[test]
    fn test_decimal_to_dm_positive_latitude() {
        // 48.1173° N → 48° 07.038'
        let (dm, dir) = decimal_to_dm(48.1173, false);
        assert_eq!(dir, 'N');
        // 48 degrees, 7.038 minutes
        assert!(dm.starts_with("48"), "Expected to start with 48, got: {}", dm);
        // Verify format: DDMM.MMMM
        assert_eq!(dm.len(), 10); // "DD" + "MM.MMMM" = 2 + 7 + 1(dot) = 10
    }

    #[test]
    fn test_decimal_to_dm_negative_latitude() {
        // -33.8688° → 33° 52.128' S
        let (dm, dir) = decimal_to_dm(-33.8688, false);
        assert_eq!(dir, 'S');
        assert!(dm.starts_with("33"), "Expected to start with 33, got: {}", dm);
    }

    #[test]
    fn test_decimal_to_dm_positive_longitude() {
        // 11.5167° E → 011° 31.002'
        let (dm, dir) = decimal_to_dm(11.5167, true);
        assert_eq!(dir, 'E');
        // Longitude has 3-digit degree field: DDD
        assert!(dm.starts_with("011"), "Expected to start with 011, got: {}", dm);
        assert_eq!(dm.len(), 11); // "DDD" + "MM.MMMM" = 3 + 7 + 1(dot) = 11
    }

    #[test]
    fn test_decimal_to_dm_negative_longitude() {
        // -122.4194° → 122° 25.164' W
        let (dm, dir) = decimal_to_dm(-122.4194, true);
        assert_eq!(dir, 'W');
        assert!(dm.starts_with("122"), "Expected to start with 122, got: {}", dm);
    }

    #[test]
    fn test_decimal_to_dm_zero_latitude() {
        let (dm, dir) = decimal_to_dm(0.0, false);
        assert_eq!(dir, 'N');
        assert!(dm.starts_with("00"), "Expected to start with 00, got: {}", dm);
    }

    #[test]
    fn test_decimal_to_dm_zero_longitude() {
        let (dm, dir) = decimal_to_dm(0.0, true);
        assert_eq!(dir, 'E');
        assert!(dm.starts_with("000"), "Expected to start with 000, got: {}", dm);
    }

    #[test]
    fn test_generate_gpgga_checksum_valid() {
        let time = NaiveTime::from_hms_opt(12, 34, 56).unwrap();
        let sentence = generate_gpgga(48.1173, 11.5167, 545.4, 8, &time);

        assert!(sentence.starts_with("$GPGGA,"));
        assert!(validate_nmea_checksum(&sentence), "Invalid checksum: {}", sentence);
    }

    #[test]
    fn test_generate_gpgga_format() {
        let time = NaiveTime::from_hms_nano_opt(9, 27, 50, 0).unwrap();
        let sentence = generate_gpgga(53.3613, -6.5056, 61.7, 8, &time);

        assert!(sentence.starts_with("$GPGGA,092750.00,"));
        assert!(sentence.contains(",N,"));
        assert!(sentence.contains(",W,"));
        assert!(sentence.contains(",1,")); // Fix quality = 1 (GPS fix)
        assert!(sentence.contains(",08,")); // 8 satellites
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_generate_gprmc_checksum_valid() {
        let time = NaiveTime::from_hms_opt(12, 35, 19).unwrap();
        let date = NaiveDate::from_ymd_opt(2024, 3, 23).unwrap();
        let sentence = generate_gprmc(48.1173, 11.5167, 22.4, 84.4, &time, &date);

        assert!(sentence.starts_with("$GPRMC,"));
        assert!(sentence.contains(",A,")); // Status = Active
        assert!(validate_nmea_checksum(&sentence), "Invalid checksum: {}", sentence);
    }

    #[test]
    fn test_generate_gprmc_date_format() {
        let time = NaiveTime::from_hms_opt(12, 35, 19).unwrap();
        let date = NaiveDate::from_ymd_opt(2024, 3, 23).unwrap();
        let sentence = generate_gprmc(48.1173, 11.5167, 0.0, 0.0, &time, &date);

        // Date should be DDMMYY = 230324
        assert!(sentence.contains("230324"), "Date not found in: {}", sentence);
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_generate_gpgsv_single_message() {
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 40, azimuth: 83, cn0_dbhz: 46, constellation: Constellation::Gps },
            SatelliteInfo { svid: 2, elevation: 17, azimuth: 308, cn0_dbhz: 41, constellation: Constellation::Gps },
            SatelliteInfo { svid: 12, elevation: 7, azimuth: 344, cn0_dbhz: 39, constellation: Constellation::Gps },
        ];

        let sentences = generate_gpgsv(&sats);
        assert_eq!(sentences.len(), 1);
        assert!(sentences[0].starts_with("$GPGSV,"));
        assert!(validate_nmea_checksum(&sentences[0]), "Invalid checksum: {}", sentences[0]);
    }

    #[test]
    fn test_generate_gpgsv_multiple_messages() {
        let sats: Vec<SatelliteInfo> = (1..=8)
            .map(|i| SatelliteInfo {
                svid: i,
                elevation: 30 + i,
                azimuth: i * 45,
                cn0_dbhz: 35 + i,
                constellation: Constellation::Gps,
            })
            .collect();

        let sentences = generate_gpgsv(&sats);
        assert_eq!(sentences.len(), 2); // 8 sats / 4 per message = 2 messages

        for sentence in &sentences {
            assert!(sentence.starts_with("$GPGSV,"));
            assert!(validate_nmea_checksum(sentence), "Invalid checksum: {}", sentence);
        }

        // First message should indicate total=2, msg=1
        assert!(sentences[0].contains("$GPGSV,2,1,08,"));
        // Second message should indicate total=2, msg=2
        assert!(sentences[1].contains("$GPGSV,2,2,08,"));
    }

    #[test]
    fn test_generate_gpgsv_empty() {
        let sentences = generate_gpgsv(&[]);
        assert_eq!(sentences.len(), 1);
        assert!(validate_nmea_checksum(&sentences[0]));
    }

    #[test]
    fn test_generate_gpgsv_filters_non_gps() {
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 40, azimuth: 83, cn0_dbhz: 46, constellation: Constellation::Gps },
            SatelliteInfo { svid: 65, elevation: 30, azimuth: 120, cn0_dbhz: 40, constellation: Constellation::Glonass },
        ];

        let sentences = generate_gpgsv(&sats);
        // Should only contain 1 GPS satellite
        assert_eq!(sentences.len(), 1);
        assert!(sentences[0].contains(",01,")); // 01 satellites in view
    }

    #[test]
    fn test_generate_gpgsa_checksum_valid() {
        let sats = vec![
            SatelliteInfo { svid: 4, elevation: 45, azimuth: 90, cn0_dbhz: 42, constellation: Constellation::Gps },
            SatelliteInfo { svid: 5, elevation: 60, azimuth: 180, cn0_dbhz: 45, constellation: Constellation::Gps },
            SatelliteInfo { svid: 9, elevation: 30, azimuth: 270, cn0_dbhz: 38, constellation: Constellation::Gps },
            SatelliteInfo { svid: 12, elevation: 75, azimuth: 45, cn0_dbhz: 48, constellation: Constellation::Gps },
            SatelliteInfo { svid: 24, elevation: 20, azimuth: 315, cn0_dbhz: 35, constellation: Constellation::Gps },
        ];

        let sentence = generate_gpgsa(&sats);
        assert!(sentence.starts_with("$GPGSA,A,3,")); // A=auto, 3=3D fix
        assert!(validate_nmea_checksum(&sentence), "Invalid checksum: {}", sentence);
    }

    #[test]
    fn test_generate_gpgsa_fix_mode() {
        // Less than 3 sats → no fix (mode 1)
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 45, azimuth: 90, cn0_dbhz: 42, constellation: Constellation::Gps },
            SatelliteInfo { svid: 2, elevation: 60, azimuth: 180, cn0_dbhz: 45, constellation: Constellation::Gps },
        ];
        let sentence = generate_gpgsa(&sats);
        assert!(sentence.contains("$GPGSA,A,1,"), "Expected no-fix mode: {}", sentence);

        // Exactly 3 sats → 2D fix (mode 2)
        let sats3 = vec![
            SatelliteInfo { svid: 1, elevation: 45, azimuth: 90, cn0_dbhz: 42, constellation: Constellation::Gps },
            SatelliteInfo { svid: 2, elevation: 60, azimuth: 180, cn0_dbhz: 45, constellation: Constellation::Gps },
            SatelliteInfo { svid: 3, elevation: 30, azimuth: 270, cn0_dbhz: 38, constellation: Constellation::Gps },
        ];
        let sentence3 = generate_gpgsa(&sats3);
        assert!(sentence3.contains("$GPGSA,A,2,"), "Expected 2D fix mode: {}", sentence3);
    }

    #[test]
    fn test_generate_gngga_checksum_valid() {
        let time = NaiveTime::from_hms_opt(14, 30, 0).unwrap();
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 45, azimuth: 90, cn0_dbhz: 42, constellation: Constellation::Gps },
            SatelliteInfo { svid: 65, elevation: 30, azimuth: 120, cn0_dbhz: 40, constellation: Constellation::Glonass },
        ];

        let sentence = generate_gngga(37.7749, -122.4194, 10.0, &sats, &time);
        assert!(sentence.starts_with("$GNGGA,"));
        assert!(validate_nmea_checksum(&sentence), "Invalid checksum: {}", sentence);
    }

    #[test]
    fn test_generate_glgsv_filters_glonass() {
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 40, azimuth: 83, cn0_dbhz: 46, constellation: Constellation::Gps },
            SatelliteInfo { svid: 65, elevation: 30, azimuth: 120, cn0_dbhz: 40, constellation: Constellation::Glonass },
            SatelliteInfo { svid: 66, elevation: 55, azimuth: 200, cn0_dbhz: 38, constellation: Constellation::Glonass },
        ];

        let sentences = generate_glgsv(&sats);
        assert_eq!(sentences.len(), 1);
        assert!(sentences[0].starts_with("$GLGSV,"));
        assert!(sentences[0].contains(",02,")); // 2 GLONASS satellites
        assert!(validate_nmea_checksum(&sentences[0]));
    }

    #[test]
    fn test_all_generated_sentences_have_valid_checksums() {
        let time = NaiveTime::from_hms_opt(10, 0, 0).unwrap();
        let date = NaiveDate::from_ymd_opt(2024, 6, 15).unwrap();

        let sats: Vec<SatelliteInfo> = (1..=10)
            .map(|i| SatelliteInfo {
                svid: i,
                elevation: 20 + i * 5,
                azimuth: i * 36,
                cn0_dbhz: 30 + i,
                constellation: Constellation::Gps,
            })
            .collect();

        let sentences = vec![
            generate_gpgga(40.7128, -74.0060, 10.0, 10, &time),
            generate_gprmc(40.7128, -74.0060, 5.0, 180.0, &time, &date),
            generate_gpgsa(&sats),
            generate_gngga(40.7128, -74.0060, 10.0, &sats, &time),
        ];

        let gpgsv = generate_gpgsv(&sats);

        for sentence in sentences.iter().chain(gpgsv.iter()) {
            assert!(
                validate_nmea_checksum(sentence),
                "Invalid checksum in sentence: {}",
                sentence
            );
        }
    }

    #[test]
    fn test_coordinate_conversion_accuracy() {
        // Test known conversion: 48° 07.038' N = 48.1173°
        let (dm, dir) = decimal_to_dm(48.1173, false);
        assert_eq!(dir, 'N');
        // Parse back: first 2 chars are degrees, rest is minutes
        let deg: f64 = dm[..2].parse().unwrap();
        let min: f64 = dm[2..].parse().unwrap();
        let reconstructed = deg + min / 60.0;
        assert!((reconstructed - 48.1173).abs() < 0.0001,
            "Reconstruction error: {} vs 48.1173", reconstructed);
    }

    #[test]
    fn test_coordinate_conversion_longitude_accuracy() {
        // Test: -122.4194° W
        let (dm, dir) = decimal_to_dm(-122.4194, true);
        assert_eq!(dir, 'W');
        let deg: f64 = dm[..3].parse().unwrap();
        let min: f64 = dm[3..].parse().unwrap();
        let reconstructed = deg + min / 60.0;
        assert!((reconstructed - 122.4194).abs() < 0.0001,
            "Reconstruction error: {} vs 122.4194", reconstructed);
    }

    #[test]
    fn test_nmea_checksum_reexport() {
        // Verify the checksum function works correctly
        let body = "GPGGA,123456.00,4807.0380,N,01131.0000,E,1,08,0.9,545.4,M,0.0,M,,";
        let cs = nmea_checksum(body);
        // Checksum should be non-zero for non-trivial body
        assert_ne!(cs, 0);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests for generate_gpgsa_explicit
    // ─────────────────────────────────────────────────────────────────────────

    #[test]
    fn test_generate_gpgsa_explicit_checksum_valid() {
        let prns: Vec<u8> = vec![4, 5, 9, 12, 24];
        let sentence = generate_gpgsa_explicit(&prns, 2.5, 1.3, 2.1);
        assert!(sentence.starts_with("$GPGSA,A,3,")); // 5 sats → 3D fix
        assert!(validate_nmea_checksum(&sentence), "Invalid checksum: {}", sentence);
    }

    #[test]
    fn test_generate_gpgsa_explicit_dop_values() {
        let prns: Vec<u8> = vec![1, 2, 3, 4, 5, 6];
        let sentence = generate_gpgsa_explicit(&prns, 1.8, 1.0, 1.5);
        // Verify DOP values appear in the sentence
        assert!(sentence.contains(",1.8,1.0,1.5*"), "DOP values not found in: {}", sentence);
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_generate_gpgsa_explicit_max_12_prns() {
        // More than 12 PRNs should be truncated to 12
        let prns: Vec<u8> = (1..=15).collect();
        let sentence = generate_gpgsa_explicit(&prns, 1.0, 0.6, 0.8);
        assert!(validate_nmea_checksum(&sentence));
        // Should still be a valid sentence
        assert!(sentence.starts_with("$GPGSA,A,3,"));
    }

    #[test]
    fn test_generate_gpgsa_explicit_empty_prns() {
        let prns: Vec<u8> = vec![];
        let sentence = generate_gpgsa_explicit(&prns, 99.9, 99.9, 99.9);
        assert!(sentence.contains("$GPGSA,A,1,")); // No fix
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_generate_gpgsa_explicit_known_vector() {
        // Known test vector: $GPGSA,A,3,04,05,,09,12,,,24,,,,,2.5,1.3,2.1*39
        let prns: Vec<u8> = vec![4, 5, 9, 12, 24];
        let sentence = generate_gpgsa_explicit(&prns, 2.5, 1.3, 2.1);
        // Verify structure: A,3 (auto mode, 3D fix), then PRNs in slots, then DOP
        assert!(sentence.starts_with("$GPGSA,A,3,04,05,09,12,24,"));
        assert!(sentence.contains(",2.5,1.3,2.1*"));
        assert!(validate_nmea_checksum(&sentence));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests for decimal_to_dm_string
    // ─────────────────────────────────────────────────────────────────────────

    #[test]
    fn test_decimal_to_dm_string_latitude() {
        let dm = decimal_to_dm_string(48.1173, false);
        assert!(dm.starts_with("48"));
        assert_eq!(dm.len(), 10); // DDMM.MMMM
    }

    #[test]
    fn test_decimal_to_dm_string_longitude() {
        let dm = decimal_to_dm_string(-122.4194, true);
        assert!(dm.starts_with("122"));
        assert_eq!(dm.len(), 11); // DDDMM.MMMM
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Known NMEA test vectors
    // ─────────────────────────────────────────────────────────────────────────

    #[test]
    fn test_known_gpgga_vector() {
        // Known reference: position at 48°07.038'N, 011°31.000'E, alt 545.4m
        let time = NaiveTime::from_hms_nano_opt(12, 34, 56, 0).unwrap();
        let sentence = generate_gpgga(48.1173, 11.5167, 545.4, 8, &time);

        // Verify sentence structure
        assert!(sentence.starts_with("$GPGGA,123456.00,"));
        assert!(sentence.contains(",N,")); // Northern hemisphere
        assert!(sentence.contains(",E,")); // Eastern hemisphere
        assert!(sentence.contains(",1,")); // GPS fix quality
        assert!(sentence.contains(",08,")); // 8 satellites
        assert!(sentence.contains(",545.4,M,")); // Altitude
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_known_gprmc_vector() {
        // Known reference: moving at 22.4 knots, bearing 84.4°
        let time = NaiveTime::from_hms_nano_opt(12, 35, 19, 0).unwrap();
        let date = NaiveDate::from_ymd_opt(1994, 3, 23).unwrap();
        let sentence = generate_gprmc(48.1173, 11.5167, 22.4, 84.4, &time, &date);

        assert!(sentence.starts_with("$GPRMC,123519.00,A,"));
        assert!(sentence.contains(",N,")); // Northern hemisphere
        assert!(sentence.contains(",E,")); // Eastern hemisphere
        assert!(sentence.contains(",22.4,")); // Speed
        assert!(sentence.contains(",84.4,")); // Bearing
        assert!(sentence.contains(",230394,")); // Date: 23 Mar 94
        assert!(sentence.contains(",,,A*")); // Mode indicator
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_known_gpgsv_vector() {
        // Known reference: 8 satellites, 2 messages
        let sats = vec![
            SatelliteInfo { svid: 1, elevation: 40, azimuth: 83, cn0_dbhz: 46, constellation: Constellation::Gps },
            SatelliteInfo { svid: 2, elevation: 17, azimuth: 308, cn0_dbhz: 41, constellation: Constellation::Gps },
            SatelliteInfo { svid: 12, elevation: 7, azimuth: 344, cn0_dbhz: 39, constellation: Constellation::Gps },
            SatelliteInfo { svid: 14, elevation: 22, azimuth: 228, cn0_dbhz: 45, constellation: Constellation::Gps },
            SatelliteInfo { svid: 18, elevation: 67, azimuth: 150, cn0_dbhz: 50, constellation: Constellation::Gps },
        ];

        let sentences = generate_gpgsv(&sats);
        assert_eq!(sentences.len(), 2); // 5 sats → 2 messages (4 + 1)

        // First message: total=2, msg=1, 5 sats total, first 4 sats
        assert!(sentences[0].contains("$GPGSV,2,1,05,"));
        assert!(sentences[0].contains(",01,40,083,46,")); // Sat 1
        assert!(validate_nmea_checksum(&sentences[0]));

        // Second message: total=2, msg=2, remaining 1 sat
        assert!(sentences[1].contains("$GPGSV,2,2,05,"));
        assert!(validate_nmea_checksum(&sentences[1]));
    }

    #[test]
    fn test_sentence_field_count_gpgga() {
        // GPGGA should have exactly 14 comma-separated fields (15 parts)
        let time = NaiveTime::from_hms_opt(10, 0, 0).unwrap();
        let sentence = generate_gpgga(40.0, -74.0, 100.0, 8, &time);

        // Extract body between $ and *
        let body_start = sentence.find('$').unwrap() + 1;
        let body_end = sentence.find('*').unwrap();
        let body = &sentence[body_start..body_end];
        let fields: Vec<&str> = body.split(',').collect();

        // GPGGA has 15 fields: talker+type, time, lat, N/S, lng, E/W, quality, sats, hdop, alt, M, geoid, M, age, station
        assert_eq!(fields.len(), 15, "GPGGA field count wrong: {:?}", fields);
    }

    #[test]
    fn test_sentence_field_count_gprmc() {
        // GPRMC should have exactly 12 comma-separated fields (13 parts)
        let time = NaiveTime::from_hms_opt(10, 0, 0).unwrap();
        let date = NaiveDate::from_ymd_opt(2024, 1, 1).unwrap();
        let sentence = generate_gprmc(40.0, -74.0, 5.0, 180.0, &time, &date);

        let body_start = sentence.find('$').unwrap() + 1;
        let body_end = sentence.find('*').unwrap();
        let body = &sentence[body_start..body_end];
        let fields: Vec<&str> = body.split(',').collect();

        // GPRMC has 13 fields: talker+type, time, status, lat, N/S, lng, E/W, speed, course, date, mag_var, var_dir, mode
        assert_eq!(fields.len(), 13, "GPRMC field count wrong: {:?}", fields);
    }

    #[test]
    fn test_checksum_xor_correctness_manual() {
        // Manually verify XOR checksum for a known body
        let body = "GPGGA,123456.00,4807.0380,N,01131.0000,E,1,08,0.9,545.4,M,0.0,M,,";
        let expected: u8 = body.bytes().fold(0u8, |acc, b| acc ^ b);
        assert_eq!(nmea_checksum(body), expected);

        // Verify the formatted sentence contains the correct hex checksum
        let sentence = format_nmea_sentence(body);
        let hex_part = &sentence[sentence.find('*').unwrap() + 1..];
        let parsed_cs = u8::from_str_radix(hex_part, 16).unwrap();
        assert_eq!(parsed_cs, expected);
    }

    #[test]
    fn test_southern_hemisphere_and_western_coordinates() {
        // Buenos Aires: -34.6037, -58.3816
        let time = NaiveTime::from_hms_opt(15, 0, 0).unwrap();
        let sentence = generate_gpgga(-34.6037, -58.3816, 25.0, 10, &time);

        assert!(sentence.contains(",S,")); // Southern hemisphere
        assert!(sentence.contains(",W,")); // Western hemisphere
        assert!(validate_nmea_checksum(&sentence));
    }

    #[test]
    fn test_extreme_coordinates() {
        // North Pole: 90.0, 0.0
        let time = NaiveTime::from_hms_opt(0, 0, 0).unwrap();
        let sentence = generate_gpgga(90.0, 0.0, 0.0, 4, &time);
        assert!(validate_nmea_checksum(&sentence));

        // South Pole: -90.0, 0.0
        let sentence2 = generate_gpgga(-90.0, 0.0, 0.0, 4, &time);
        assert!(validate_nmea_checksum(&sentence2));

        // Date line: 0.0, 180.0
        let sentence3 = generate_gpgga(0.0, 180.0, 0.0, 4, &time);
        assert!(validate_nmea_checksum(&sentence3));

        // Date line: 0.0, -180.0
        let sentence4 = generate_gpgga(0.0, -180.0, 0.0, 4, &time);
        assert!(validate_nmea_checksum(&sentence4));
    }

    #[test]
    fn test_generate_default_satellites_consistency() {
        let sats = NmeaGeneratorImpl::generate_default_satellites(10);
        assert_eq!(sats.len(), 10);

        // Verify GPS satellites have valid PRN range (1-32)
        for sat in sats.iter().filter(|s| s.constellation == Constellation::Gps) {
            assert!(sat.svid >= 1 && sat.svid <= 32, "Invalid GPS PRN: {}", sat.svid);
            assert!(sat.elevation <= 90, "Invalid elevation: {}", sat.elevation);
            assert!(sat.azimuth < 360, "Invalid azimuth: {}", sat.azimuth);
            assert!(sat.cn0_dbhz <= 99, "Invalid CN0: {}", sat.cn0_dbhz);
        }

        // Verify GLONASS satellites have valid PRN range (65-96)
        for sat in sats.iter().filter(|s| s.constellation == Constellation::Glonass) {
            assert!(sat.svid >= 65 && sat.svid <= 88, "Invalid GLONASS PRN: {}", sat.svid);
        }
    }
}
