//! WiFi scan result generation correlated to geographic position.
//!
//! Generates WiFi APs with:
//! - Valid OUI prefixes from common router manufacturers (TP-Link, Huawei, Xiaomi, Netgear, etc.)
//! - RSSI range: -30 to -90 dBm (strongest first)
//! - Diverse SSIDs: Chinese names, English names, hidden networks
//! - Frequencies: mix of 2.4GHz (2412-2472) and 5GHz (5180-5825)
//! - Security: WPA2 (most), WPA3, Open (1-2)
//! - Deterministic for same lat/lng (hash-based seed)

use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};

use super::{WifiAp, WifiSecurity};

/// Common router OUI prefixes (first 3 bytes of MAC address).
/// Each entry: (OUI bytes, manufacturer name for reference).
const ROUTER_OUIS: &[([u8; 3], &str)] = &[
    ([0xF4, 0xF5, 0xD8], "TP-Link"),
    ([0x50, 0xD4, 0xF7], "TP-Link"),
    ([0xEC, 0x17, 0x2F], "TP-Link"),
    ([0x88, 0x25, 0x93], "TP-Link"),
    ([0xE4, 0xF3, 0xF5], "Huawei"),
    ([0x48, 0x46, 0xFB], "Huawei"),
    ([0x70, 0x8C, 0xB6], "Huawei"),
    ([0xCC, 0xA2, 0x23], "Huawei"),
    ([0x64, 0x09, 0x80], "Xiaomi"),
    ([0x28, 0x6C, 0x07], "Xiaomi"),
    ([0x78, 0x11, 0xDC], "Xiaomi"),
    ([0xFC, 0x64, 0xBA], "Xiaomi"),
    ([0xA4, 0x2B, 0x8C], "Netgear"),
    ([0xC4, 0x04, 0x15], "Netgear"),
    ([0x20, 0xE5, 0x2A], "Netgear"),
    ([0x00, 0x1E, 0x58], "D-Link"),
    ([0xC8, 0xBE, 0x19], "D-Link"),
    ([0x34, 0xCE, 0x00], "ZTE"),
    ([0x00, 0x25, 0x12], "ZTE"),
    ([0x2C, 0x95, 0x7F], "zte"),
    ([0xDC, 0xFE, 0x18], "ASUS"),
    ([0x04, 0xD4, 0xC4], "ASUS"),
    ([0x10, 0xC3, 0x7B], "ASUS"),
    ([0x00, 0x26, 0x5A], "Tenda"),
    ([0xC8, 0x3A, 0x35], "Tenda"),
];

/// SSID templates for Chinese-style networks.
const CHINESE_SSID_TEMPLATES: &[&str] = &[
    "中国移动",
    "ChinaNet",
    "CMCC",
    "ChinaUnicom",
    "中国联通",
    "中国电信",
    "和WiFi",
    "MERCURY",
];

/// SSID templates for English-style networks.
const ENGLISH_SSID_TEMPLATES: &[&str] = &[
    "HOME",
    "TP-LINK",
    "HUAWEI",
    "Xiaomi",
    "NETGEAR",
    "ASUS",
    "Tenda",
    "D-Link",
    "WiFi",
    "MyNetwork",
];

/// 2.4GHz channel center frequencies (channels 1-13).
const FREQ_2G: &[u32] = &[
    2412, 2417, 2422, 2427, 2432, 2437, 2442, 2447, 2452, 2457, 2462, 2467, 2472,
];

/// 5GHz channel center frequencies (common channels).
const FREQ_5G: &[u32] = &[
    5180, 5200, 5220, 5240, 5260, 5280, 5300, 5320,
    5500, 5520, 5540, 5560, 5580, 5600, 5620, 5640,
    5660, 5680, 5700, 5720, 5745, 5765, 5785, 5805, 5825,
];

/// Generate WiFi scan results correlated to a geographic position.
///
/// Produces 8-12 WiFi access points with valid BSSIDs (real OUI prefixes),
/// reasonable signal strengths, and diverse SSIDs. Results are deterministic
/// for the same lat/lng coordinates (hash-based seeding).
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees
/// - `lng`: Longitude in decimal degrees
///
/// # Returns
/// A vector of `WifiAp` entries (8-12 APs), sorted by signal strength (strongest first).
pub fn generate_wifi_scan(lat: f64, lng: f64) -> Vec<WifiAp> {
    // Create a deterministic seed from lat/lng
    let seed = location_seed(lat, lng);

    // Determine AP count: 8-12
    let ap_count = 8 + (seed_u32(seed, 0) % 5) as usize; // 8..=12

    let mut aps = Vec::with_capacity(ap_count);

    for i in 0..ap_count {
        let ap_seed = seed.wrapping_add(i as u64 * 6971);

        // Generate BSSID with valid OUI
        let bssid = generate_bssid(ap_seed, i);

        // Generate SSID
        let ssid = generate_ssid(ap_seed, i, ap_count);

        // Generate RSSI: -30 to -90 dBm, generally decreasing
        let rssi = generate_rssi(ap_seed, i, ap_count);

        // Generate frequency: mix of 2.4GHz and 5GHz
        let frequency = generate_frequency(ap_seed, i);

        // Generate security type
        let security = generate_security(ap_seed, i, ap_count);

        aps.push(WifiAp {
            bssid,
            ssid,
            rssi,
            frequency,
            security,
        });
    }

    // Sort by signal strength (strongest first)
    aps.sort_by(|a, b| b.rssi.cmp(&a.rssi));

    aps
}

/// Create a deterministic seed from lat/lng coordinates.
fn location_seed(lat: f64, lng: f64) -> u64 {
    // Use a fine grid (~100m resolution) for determinism
    let grid_lat = (lat * 1000.0).floor() as i64;
    let grid_lng = (lng * 1000.0).floor() as i64;

    let mut hasher = DefaultHasher::new();
    "wifi_scan_seed".hash(&mut hasher);
    grid_lat.hash(&mut hasher);
    grid_lng.hash(&mut hasher);
    hasher.finish()
}

/// Derive a u32 from a seed with an index for sub-field variation.
fn seed_u32(seed: u64, index: u32) -> u32 {
    let mut hasher = DefaultHasher::new();
    seed.hash(&mut hasher);
    index.hash(&mut hasher);
    hasher.finish() as u32
}

/// Generate a BSSID with a valid OUI prefix.
fn generate_bssid(ap_seed: u64, index: usize) -> String {
    // Select OUI from the list deterministically
    let oui_index = (ap_seed as usize).wrapping_add(index * 31) % ROUTER_OUIS.len();
    let oui = ROUTER_OUIS[oui_index].0;

    // Generate last 3 bytes from seed
    let nic_hash = seed_u32(ap_seed, 100 + index as u32);
    let nic = [
        ((nic_hash >> 16) & 0xFF) as u8,
        ((nic_hash >> 8) & 0xFF) as u8,
        (nic_hash & 0xFF) as u8,
    ];

    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        oui[0], oui[1], oui[2], nic[0], nic[1], nic[2]
    )
}

/// Generate an SSID based on index and seed.
///
/// Mix of Chinese names, English names, and hidden (empty) SSIDs.
fn generate_ssid(ap_seed: u64, index: usize, total: usize) -> String {
    // Last 1-2 APs are hidden (empty SSID)
    if index >= total - 1 || (index == total - 2 && seed_u32(ap_seed, 200) % 3 == 0) {
        return String::new();
    }

    let suffix_val = seed_u32(ap_seed, 300) % 10000;
    let suffix = format!("{:04X}", suffix_val);

    // First half: Chinese-style SSIDs, second half: English-style
    if index < total / 2 {
        let template_idx = (ap_seed as usize + index) % CHINESE_SSID_TEMPLATES.len();
        let template = CHINESE_SSID_TEMPLATES[template_idx];
        format!("{}-{}", template, &suffix[..4])
    } else {
        let template_idx = (ap_seed as usize + index) % ENGLISH_SSID_TEMPLATES.len();
        let template = ENGLISH_SSID_TEMPLATES[template_idx];
        format!("{}_{}", template, &suffix[..4])
    }
}

/// Generate RSSI value for an AP.
///
/// Range: -30 to -90 dBm, with earlier indices tending to be stronger.
fn generate_rssi(ap_seed: u64, index: usize, total: usize) -> i32 {
    // Spread APs across the -30 to -90 range
    let range = 60; // -30 to -90
    let base_offset = (index as i32 * range) / (total as i32);
    let jitter = (seed_u32(ap_seed, 400 + index as u32) % 10) as i32 - 5; // ±5 dBm
    let rssi = -30 - base_offset + jitter;
    rssi.clamp(-90, -30)
}

/// Generate frequency for an AP.
///
/// Mix of 2.4GHz (~60%) and 5GHz (~40%).
fn generate_frequency(ap_seed: u64, index: usize) -> u32 {
    let choice = seed_u32(ap_seed, 500 + index as u32);
    if choice % 10 < 6 {
        // 2.4GHz
        let ch_idx = (choice as usize / 10) % FREQ_2G.len();
        FREQ_2G[ch_idx]
    } else {
        // 5GHz
        let ch_idx = (choice as usize / 10) % FREQ_5G.len();
        FREQ_5G[ch_idx]
    }
}

/// Generate security type for an AP.
///
/// Distribution: WPA2 (most), WPA3 (some), Open (1-2 APs).
fn generate_security(ap_seed: u64, index: usize, total: usize) -> WifiSecurity {
    // Last 1-2 APs tend to be Open (public hotspots)
    if index == total - 1 {
        return WifiSecurity::Open;
    }
    if index == total - 2 && seed_u32(ap_seed, 600) % 4 == 0 {
        return WifiSecurity::Open;
    }

    let choice = seed_u32(ap_seed, 700 + index as u32) % 100;
    match choice {
        0..=69 => WifiSecurity::Wpa2,
        70..=89 => WifiSecurity::Wpa3,
        _ => WifiSecurity::Wpa2, // fallback to WPA2
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Unit Tests
// ─────────────────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_generate_wifi_scan_count() {
        // Should generate 8-12 APs
        let test_coords = vec![
            (39.9042, 116.4074),
            (31.2304, 121.4737),
            (22.3193, 114.1694),
            (35.6762, 139.6503),
            (40.7128, -74.0060),
        ];
        for (lat, lng) in test_coords {
            let aps = generate_wifi_scan(lat, lng);
            assert!(
                aps.len() >= 8 && aps.len() <= 12,
                "Expected 8-12 APs for ({}, {}), got {}",
                lat, lng, aps.len()
            );
        }
    }

    #[test]
    fn test_deterministic_for_same_location() {
        let aps1 = generate_wifi_scan(39.9042, 116.4074);
        let aps2 = generate_wifi_scan(39.9042, 116.4074);
        assert_eq!(aps1.len(), aps2.len());
        for (a, b) in aps1.iter().zip(aps2.iter()) {
            assert_eq!(a.bssid, b.bssid);
            assert_eq!(a.ssid, b.ssid);
            assert_eq!(a.rssi, b.rssi);
            assert_eq!(a.frequency, b.frequency);
            assert_eq!(a.security, b.security);
        }
    }

    #[test]
    fn test_different_locations_produce_different_results() {
        let aps1 = generate_wifi_scan(39.9042, 116.4074); // Beijing
        let aps2 = generate_wifi_scan(31.2304, 121.4737); // Shanghai
        // BSSIDs should differ
        let bssids1: Vec<&str> = aps1.iter().map(|a| a.bssid.as_str()).collect();
        let bssids2: Vec<&str> = aps2.iter().map(|a| a.bssid.as_str()).collect();
        assert_ne!(bssids1, bssids2, "Different locations should produce different BSSIDs");
    }

    #[test]
    fn test_bssid_format_valid() {
        let aps = generate_wifi_scan(48.8566, 2.3522);
        for ap in &aps {
            // BSSID should be XX:XX:XX:XX:XX:XX format
            let parts: Vec<&str> = ap.bssid.split(':').collect();
            assert_eq!(parts.len(), 6, "BSSID should have 6 octets: {}", ap.bssid);
            for part in &parts {
                assert_eq!(part.len(), 2, "Each octet should be 2 hex chars: {}", ap.bssid);
                assert!(
                    u8::from_str_radix(part, 16).is_ok(),
                    "Octet should be valid hex: {}",
                    part
                );
            }
        }
    }

    #[test]
    fn test_bssid_uses_known_oui() {
        let aps = generate_wifi_scan(37.7749, -122.4194);
        let known_ouis: Vec<[u8; 3]> = ROUTER_OUIS.iter().map(|(oui, _)| *oui).collect();

        for ap in &aps {
            let parts: Vec<&str> = ap.bssid.split(':').collect();
            let oui = [
                u8::from_str_radix(parts[0], 16).unwrap(),
                u8::from_str_radix(parts[1], 16).unwrap(),
                u8::from_str_radix(parts[2], 16).unwrap(),
            ];
            assert!(
                known_ouis.contains(&oui),
                "BSSID OUI {:02X}:{:02X}:{:02X} not in known list",
                oui[0], oui[1], oui[2]
            );
        }
    }

    #[test]
    fn test_rssi_range() {
        let aps = generate_wifi_scan(55.7558, 37.6173);
        for ap in &aps {
            assert!(
                ap.rssi >= -90 && ap.rssi <= -30,
                "RSSI should be -90 to -30 dBm, got {} for SSID '{}'",
                ap.rssi, ap.ssid
            );
        }
    }

    #[test]
    fn test_sorted_by_signal_strength() {
        let aps = generate_wifi_scan(51.5074, -0.1278);
        for i in 1..aps.len() {
            assert!(
                aps[i - 1].rssi >= aps[i].rssi,
                "APs should be sorted by RSSI (strongest first): {} vs {}",
                aps[i - 1].rssi, aps[i].rssi
            );
        }
    }

    #[test]
    fn test_frequency_valid_ranges() {
        let aps = generate_wifi_scan(34.0522, -118.2437);
        for ap in &aps {
            let is_2g = ap.frequency >= 2412 && ap.frequency <= 2472;
            let is_5g = ap.frequency >= 5180 && ap.frequency <= 5825;
            assert!(
                is_2g || is_5g,
                "Frequency {} not in valid 2.4GHz or 5GHz range for SSID '{}'",
                ap.frequency, ap.ssid
            );
        }
    }

    #[test]
    fn test_frequency_diversity() {
        // Should have both 2.4GHz and 5GHz APs
        let aps = generate_wifi_scan(39.9042, 116.4074);
        let has_2g = aps.iter().any(|ap| ap.frequency >= 2412 && ap.frequency <= 2472);
        let has_5g = aps.iter().any(|ap| ap.frequency >= 5180 && ap.frequency <= 5825);
        assert!(has_2g, "Should have at least one 2.4GHz AP");
        assert!(has_5g, "Should have at least one 5GHz AP");
    }

    #[test]
    fn test_security_diversity() {
        // Should have WPA2, WPA3, and Open across multiple locations
        let mut has_wpa2 = false;
        let mut has_wpa3 = false;
        let mut has_open = false;

        let coords = vec![
            (39.9042, 116.4074),
            (31.2304, 121.4737),
            (22.3193, 114.1694),
            (35.6762, 139.6503),
            (40.7128, -74.0060),
        ];

        for (lat, lng) in coords {
            let aps = generate_wifi_scan(lat, lng);
            for ap in &aps {
                match ap.security {
                    WifiSecurity::Wpa2 => has_wpa2 = true,
                    WifiSecurity::Wpa3 => has_wpa3 = true,
                    WifiSecurity::Open => has_open = true,
                    _ => {}
                }
            }
        }

        assert!(has_wpa2, "Should have WPA2 APs");
        assert!(has_wpa3, "Should have WPA3 APs");
        assert!(has_open, "Should have Open APs");
    }

    #[test]
    fn test_has_hidden_ssids() {
        // At least one AP should have empty SSID (hidden)
        let mut found_hidden = false;
        let coords = vec![
            (39.9042, 116.4074),
            (31.2304, 121.4737),
            (22.3193, 114.1694),
        ];
        for (lat, lng) in coords {
            let aps = generate_wifi_scan(lat, lng);
            if aps.iter().any(|ap| ap.ssid.is_empty()) {
                found_hidden = true;
                break;
            }
        }
        assert!(found_hidden, "Should have at least one hidden SSID across test locations");
    }

    #[test]
    fn test_ssid_diversity_chinese_and_english() {
        let aps = generate_wifi_scan(39.9042, 116.4074);
        let non_hidden: Vec<&WifiAp> = aps.iter().filter(|ap| !ap.ssid.is_empty()).collect();

        // Should have both Chinese-style and English-style SSIDs
        let has_chinese = non_hidden.iter().any(|ap| {
            CHINESE_SSID_TEMPLATES.iter().any(|t| ap.ssid.contains(t))
        });
        let has_english = non_hidden.iter().any(|ap| {
            ENGLISH_SSID_TEMPLATES.iter().any(|t| ap.ssid.contains(t))
        });

        assert!(has_chinese, "Should have Chinese-style SSIDs");
        assert!(has_english, "Should have English-style SSIDs");
    }

    #[test]
    fn test_at_least_one_open_ap() {
        // Each scan should have at least 1 open AP
        let aps = generate_wifi_scan(39.9042, 116.4074);
        let open_count = aps.iter().filter(|ap| ap.security == WifiSecurity::Open).count();
        assert!(
            open_count >= 1,
            "Should have at least 1 open AP, got {}",
            open_count
        );
    }

    #[test]
    fn test_wpa2_is_majority() {
        let aps = generate_wifi_scan(31.2304, 121.4737);
        let wpa2_count = aps.iter().filter(|ap| ap.security == WifiSecurity::Wpa2).count();
        let total = aps.len();
        // WPA2 should be at least 50% of APs
        assert!(
            wpa2_count * 2 >= total,
            "WPA2 should be majority: {}/{} APs",
            wpa2_count, total
        );
    }

    #[test]
    fn test_unique_bssids() {
        let aps = generate_wifi_scan(22.3193, 114.1694);
        let bssids: Vec<&str> = aps.iter().map(|a| a.bssid.as_str()).collect();
        let mut unique = bssids.clone();
        unique.sort();
        unique.dedup();
        assert_eq!(bssids.len(), unique.len(), "All BSSIDs should be unique");
    }
}
