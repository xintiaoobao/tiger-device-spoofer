//! NMEA sentence generation module.
//!
//! Generates valid GPS/GLONASS/BeiDou NMEA sentences with correct checksums
//! for location spoofing. All generated sentences are internally consistent
//! with the spoofed geographic position.
//!
//! Supported sentence types:
//! - `$GPGGA` — GPS fix data (position, quality, satellites, altitude)
//! - `$GPRMC` — Recommended minimum (position, speed, course, date)
//! - `$GPGSV` — GPS satellites in view
//! - `$GPGSA` — GPS DOP and active satellites
//! - `$GLGSV` — GLONASS satellites in view
//! - `$GNGGA` — Combined GNSS fix data
//!
//! Sub-modules:
//! - `generator`: NMEA sentence generation functions
//! - `cell_gen`: Cell tower data generation correlated to lat/lng
//! - `wifi_gen`: WiFi scan result generation correlated to lat/lng
//! - `checksum`: NMEA XOR checksum computation

pub mod generator;
pub mod cell_gen;
pub mod wifi_gen;
pub mod checksum;

use serde::{Deserialize, Serialize};

/// Geographic position for NMEA generation.
#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub struct GeoPosition {
    /// Latitude in decimal degrees (-90.0 to 90.0).
    pub latitude: f64,
    /// Longitude in decimal degrees (-180.0 to 180.0).
    pub longitude: f64,
    /// Altitude in meters above sea level.
    pub altitude: f64,
    /// Speed in km/h.
    pub speed_kmh: f64,
    /// Bearing/course in degrees (0-360).
    pub bearing: f64,
    /// Horizontal accuracy in meters.
    pub accuracy: f64,
}

/// Satellite information for NMEA GSV sentences.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SatelliteInfo {
    /// Satellite vehicle ID (PRN number).
    pub svid: u32,
    /// Elevation in degrees (0-90).
    pub elevation: u32,
    /// Azimuth in degrees (0-360).
    pub azimuth: u32,
    /// Signal-to-noise ratio in dB-Hz (0-99).
    pub cn0_dbhz: u32,
    /// Constellation type.
    pub constellation: Constellation,
}

/// GNSS constellation type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Constellation {
    /// GPS (USA).
    Gps,
    /// GLONASS (Russia).
    Glonass,
    /// BeiDou (China).
    Beidou,
    /// Galileo (EU).
    Galileo,
}

/// Cell tower information for location correlation.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CellInfo {
    /// Cell type.
    pub cell_type: CellType,
    /// Mobile Country Code.
    pub mcc: u32,
    /// Mobile Network Code.
    pub mnc: u32,
    /// Location Area Code (LAC) or Tracking Area Code (TAC).
    pub lac: u32,
    /// Cell ID.
    pub cid: u64,
    /// Signal strength in dBm.
    pub signal_dbm: i32,
    /// Is this the registered/serving cell?
    pub registered: bool,
}

/// Cell tower type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CellType {
    Gsm,
    Lte,
    Nr,  // 5G NR
    Wcdma,
}

/// WiFi access point scan result.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WifiAp {
    /// BSSID (MAC address of AP).
    pub bssid: String,
    /// SSID (network name).
    pub ssid: String,
    /// Signal strength in dBm (-30 to -90 typical).
    pub rssi: i32,
    /// Channel frequency in MHz.
    pub frequency: u32,
    /// Security type.
    pub security: WifiSecurity,
}

/// WiFi security type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum WifiSecurity {
    Open,
    Wep,
    Wpa,
    Wpa2,
    Wpa3,
}

/// Core trait for NMEA sentence generation.
///
/// Generates valid NMEA sentences with correct XOR checksums.
/// All sentences are internally consistent with the provided geographic position.
pub trait NmeaGenerator: Send + Sync {
    /// Generate a $GPGGA sentence (GPS fix data).
    fn generate_gpgga(&self, pos: &GeoPosition, satellites: &[SatelliteInfo]) -> String;

    /// Generate a $GPRMC sentence (recommended minimum).
    fn generate_gprmc(&self, pos: &GeoPosition) -> String;

    /// Generate $GPGSV sentences (GPS satellites in view).
    /// May return multiple sentences if more than 4 satellites.
    fn generate_gpgsv(&self, satellites: &[SatelliteInfo]) -> Vec<String>;

    /// Generate a $GPGSA sentence (DOP and active satellites).
    fn generate_gpgsa(&self, satellites: &[SatelliteInfo]) -> String;

    /// Generate $GLGSV sentences (GLONASS satellites in view).
    fn generate_glgsv(&self, satellites: &[SatelliteInfo]) -> Vec<String>;

    /// Generate a $GNGGA sentence (combined GNSS fix data).
    fn generate_gngga(&self, pos: &GeoPosition, satellites: &[SatelliteInfo]) -> String;

    /// Generate a complete set of NMEA sentences for the given position.
    /// Returns all sentence types in the correct order.
    fn generate_all(&self, pos: &GeoPosition) -> Vec<String>;

    /// Generate cell tower data correlated to the geographic position.
    fn generate_cell_info(&self, pos: &GeoPosition, operator_mcc_mnc: (u32, u32)) -> Vec<CellInfo>;

    /// Generate WiFi scan results correlated to the geographic position.
    fn generate_wifi_scan(&self, pos: &GeoPosition) -> Vec<WifiAp>;
}
