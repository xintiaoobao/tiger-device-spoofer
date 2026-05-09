//! Cell tower data generation correlated to geographic position.
//!
//! Generates CellIdentity (MCC/MNC/LAC/CID) and CellSignalStrength
//! consistent with the spoofed location. Supports LTE, NR (5G), GSM cell types.
//!
//! Key design decisions:
//! - 1 serving cell (registered=true, LTE, strongest signal -65 to -75 dBm)
//! - 3-5 neighbor cells (registered=false, weaker signals -80 to -100 dBm)
//! - LAC derived from lat/lng hash (deterministic for same location)
//! - CID derived from lat/lng hash with offset per cell
//! - Support LTE (primary), NR (5G), GSM cell types
//! - Signal strengths decrease for neighbor cells

use rand::Rng;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};

use super::{CellInfo, CellType};

/// Generate cell tower information correlated to a geographic position.
///
/// Produces 1 serving cell and 3-5 neighbor cells with signal strengths
/// that decrease with simulated distance. The cell IDs are deterministically
/// derived from the lat/lng so the same location always produces the same cells.
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees
/// - `lng`: Longitude in decimal degrees
/// - `operator_mcc_mnc`: Tuple of (MCC, MNC) for the operator
///
/// # Returns
/// A vector of `CellInfo` entries: 1 serving cell + 3-5 neighbors (total 4-6).
pub fn generate_cell_info(lat: f64, lng: f64, operator_mcc_mnc: (u32, u32)) -> Vec<CellInfo> {
    let mut rng = rand::thread_rng();
    let (mcc, mnc) = operator_mcc_mnc;

    // Determine neighbor count: 3-5
    let neighbor_count = rng.gen_range(3..=5u32);

    // Derive LAC/TAC from geographic area (grid of ~10km cells)
    let lac = derive_lac(lat, lng);

    // Derive base CID from lat/lng hash
    let base_cid = derive_cid(lat, lng);

    let mut cells = Vec::with_capacity((1 + neighbor_count) as usize);

    // --- Serving cell (LTE, strongest signal -65 to -75 dBm) ---
    let serving_signal = rng.gen_range(-75..=-65);
    cells.push(CellInfo {
        cell_type: CellType::Lte,
        mcc,
        mnc,
        lac,
        cid: base_cid,
        signal_dbm: serving_signal,
        registered: true,
    });

    // --- Neighbor cells (weaker signals -80 to -100 dBm, decreasing) ---
    // Sort neighbors by signal strength (strongest first)
    let mut neighbor_signals: Vec<i32> = (0..neighbor_count)
        .map(|i| {
            // Each subsequent neighbor is generally weaker
            let base = -80;
            let spread = -20; // range from -80 to -100
            let offset = (i as i32 * spread) / (neighbor_count as i32);
            let signal = base + offset + rng.gen_range(-3..=3);
            signal.clamp(-100, -80)
        })
        .collect();
    neighbor_signals.sort_by(|a, b| b.cmp(a)); // strongest first

    for (i, &signal) in neighbor_signals.iter().enumerate() {
        let cell_type = pick_neighbor_cell_type(i, &mut rng);
        // Each neighbor gets a unique CID offset from the base
        let neighbor_cid = base_cid.wrapping_add((i as u64 + 1) * 7919);
        // Neighbors may be on same or adjacent LAC
        let neighbor_lac = if rng.gen_bool(0.7) {
            lac
        } else {
            lac.wrapping_add(1)
        };

        cells.push(CellInfo {
            cell_type,
            mcc,
            mnc,
            lac: neighbor_lac,
            cid: neighbor_cid,
            signal_dbm: signal,
            registered: false,
        });
    }

    cells
}

/// Derive LAC/TAC from geographic coordinates.
///
/// Uses a grid-based approach where each ~10km square gets a unique LAC.
/// The LAC is in the range 1..65535 (valid for GSM/LTE).
fn derive_lac(lat: f64, lng: f64) -> u32 {
    // ~10km grid: 0.09 degrees latitude ≈ 10km
    let grid_lat = (lat / 0.09).floor() as i64;
    let grid_lng = (lng / 0.09).floor() as i64;

    let mut hasher = DefaultHasher::new();
    grid_lat.hash(&mut hasher);
    grid_lng.hash(&mut hasher);
    let hash = hasher.finish();

    // LAC range: 1..65535 (0 is reserved)
    ((hash % 65534) + 1) as u32
}

/// Derive Cell ID from lat/lng hash for consistency.
///
/// Same location always produces the same base CID.
/// CID range for LTE: 0..268435455 (28 bits).
fn derive_cid(lat: f64, lng: f64) -> u64 {
    // Use a finer grid than LAC (~500m resolution)
    let grid_lat = (lat * 200.0).floor() as i64;
    let grid_lng = (lng * 200.0).floor() as i64;

    let mut hasher = DefaultHasher::new();
    "cell_id_seed".hash(&mut hasher);
    grid_lat.hash(&mut hasher);
    grid_lng.hash(&mut hasher);
    let hash = hasher.finish();

    // LTE CID: 28 bits max (0..268435455)
    hash % 268_435_456
}

/// Pick a cell type for a neighbor cell.
///
/// Distribution: ~50% LTE, ~25% NR (5G), ~25% GSM
fn pick_neighbor_cell_type(index: usize, rng: &mut impl Rng) -> CellType {
    // First neighbor is often LTE, subsequent ones vary
    if index == 0 {
        CellType::Lte
    } else {
        let roll = rng.gen_range(0..100u32);
        match roll {
            0..=49 => CellType::Lte,
            50..=74 => CellType::Nr,
            _ => CellType::Gsm,
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Unit Tests
// ─────────────────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_generate_cell_info_count_range() {
        // Total should be 4-6 (1 serving + 3-5 neighbors)
        for _ in 0..100 {
            let cells = generate_cell_info(39.9042, 116.4074, (460, 0));
            assert!(
                cells.len() >= 4 && cells.len() <= 6,
                "Expected 4-6 cells, got {}",
                cells.len()
            );
        }
    }

    #[test]
    fn test_serving_cell_is_first_and_registered() {
        let cells = generate_cell_info(31.2304, 121.4737, (460, 1));
        assert!(!cells.is_empty());
        assert!(cells[0].registered, "First cell should be registered (serving)");
        for cell in &cells[1..] {
            assert!(!cell.registered, "Neighbor cells should not be registered");
        }
    }

    #[test]
    fn test_serving_cell_signal_strength() {
        for _ in 0..100 {
            let cells = generate_cell_info(35.6762, 139.6503, (440, 10));
            let serving = &cells[0];
            assert!(
                serving.signal_dbm >= -75 && serving.signal_dbm <= -65,
                "Serving signal should be -75 to -65 dBm, got {}",
                serving.signal_dbm
            );
        }
    }

    #[test]
    fn test_neighbor_cell_signal_strength() {
        for _ in 0..100 {
            let cells = generate_cell_info(48.8566, 2.3522, (208, 1));
            for cell in &cells[1..] {
                assert!(
                    cell.signal_dbm >= -100 && cell.signal_dbm <= -80,
                    "Neighbor signal should be -100 to -80 dBm, got {}",
                    cell.signal_dbm
                );
            }
        }
    }

    #[test]
    fn test_neighbor_signals_generally_decrease() {
        // Over many runs, the first neighbor should tend to be stronger than the last
        let mut first_stronger_count = 0;
        for _ in 0..100 {
            let cells = generate_cell_info(40.7128, -74.0060, (310, 260));
            if cells.len() >= 3 {
                let first_neighbor = cells[1].signal_dbm;
                let last_neighbor = cells.last().unwrap().signal_dbm;
                if first_neighbor >= last_neighbor {
                    first_stronger_count += 1;
                }
            }
        }
        // Should be true most of the time (allowing for randomness)
        assert!(
            first_stronger_count > 60,
            "First neighbor should usually be stronger than last: {}/100",
            first_stronger_count
        );
    }

    #[test]
    fn test_mcc_mnc_propagated() {
        let cells = generate_cell_info(40.7128, -74.0060, (310, 260));
        for cell in &cells {
            assert_eq!(cell.mcc, 310);
            assert_eq!(cell.mnc, 260);
        }
    }

    #[test]
    fn test_serving_cell_is_lte() {
        let cells = generate_cell_info(22.3193, 114.1694, (454, 0));
        assert_eq!(cells[0].cell_type, CellType::Lte);
    }

    #[test]
    fn test_cell_types_diversity() {
        // Over many runs, we should see NR and GSM neighbors
        let mut has_nr = false;
        let mut has_gsm = false;
        let mut has_lte_neighbor = false;

        for _ in 0..200 {
            let cells = generate_cell_info(37.7749, -122.4194, (310, 410));
            for cell in &cells[1..] {
                match cell.cell_type {
                    CellType::Nr => has_nr = true,
                    CellType::Gsm => has_gsm = true,
                    CellType::Lte => has_lte_neighbor = true,
                    _ => {}
                }
            }
        }

        assert!(has_nr, "Should have generated at least one NR neighbor");
        assert!(has_gsm, "Should have generated at least one GSM neighbor");
        assert!(has_lte_neighbor, "Should have generated at least one LTE neighbor");
    }

    #[test]
    fn test_derive_lac_consistency() {
        let lac1 = derive_lac(39.9042, 116.4074);
        let lac2 = derive_lac(39.9042, 116.4074);
        assert_eq!(lac1, lac2);
    }

    #[test]
    fn test_derive_lac_different_locations() {
        let lac1 = derive_lac(39.9042, 116.4074); // Beijing
        let lac2 = derive_lac(31.2304, 121.4737); // Shanghai
        assert_ne!(lac1, lac2, "Different cities should have different LACs");
    }

    #[test]
    fn test_derive_lac_range() {
        let test_coords = vec![
            (0.0, 0.0),
            (90.0, 180.0),
            (-90.0, -180.0),
            (45.0, -45.0),
            (-33.8688, 151.2093),
        ];
        for (lat, lng) in test_coords {
            let lac = derive_lac(lat, lng);
            assert!(lac >= 1 && lac <= 65535, "LAC {} out of range for ({}, {})", lac, lat, lng);
        }
    }

    #[test]
    fn test_derive_cid_consistency() {
        let cid1 = derive_cid(39.9042, 116.4074);
        let cid2 = derive_cid(39.9042, 116.4074);
        assert_eq!(cid1, cid2);
    }

    #[test]
    fn test_derive_cid_range() {
        let test_coords = vec![
            (0.0, 0.0),
            (90.0, 180.0),
            (-90.0, -180.0),
            (45.123, -122.456),
        ];
        for (lat, lng) in test_coords {
            let cid = derive_cid(lat, lng);
            assert!(cid < 268_435_456, "CID {} exceeds 28-bit max for ({}, {})", cid, lat, lng);
        }
    }

    #[test]
    fn test_neighbor_cids_unique() {
        let cells = generate_cell_info(51.5074, -0.1278, (234, 15));
        let cids: Vec<u64> = cells.iter().map(|c| c.cid).collect();
        let mut unique_cids = cids.clone();
        unique_cids.sort();
        unique_cids.dedup();
        assert_eq!(cids.len(), unique_cids.len(), "All cell CIDs should be unique");
    }

    #[test]
    fn test_lac_valid_for_all_cells() {
        let cells = generate_cell_info(55.7558, 37.6173, (250, 1));
        for cell in &cells {
            assert!(cell.lac >= 1 && cell.lac <= 65535, "Invalid LAC: {}", cell.lac);
        }
    }
}
