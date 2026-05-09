//! Correlated fingerprint generator implementation.
//!
//! Queries the DeviceDB for a matching real device entry, then generates
//! all correlated fields (IMEI, MAC, serial, android_id, etc.) ensuring
//! cross-field consistency.

use std::sync::Arc;

use anyhow::{Context, Result};
use rand::Rng;

use crate::device_db::{DeviceDatabase, DeviceDatabaseImpl, DeviceEntry, DeviceQuery};
use super::{
    build_fp, consistency, imei, mac, sim,
    CameraFacing, CameraInfo, CorrelatedFingerprint, FingerprintGenerator,
    GenerateConstraints, SensorInfo,
};
use tiger_obfstr::obfstr;

/// Concrete implementation of `FingerprintGenerator` backed by a `DeviceDatabaseImpl`.
///
/// Generates correlated device fingerprints by:
/// 1. Querying the DeviceDB for a matching real device
/// 2. Generating IMEI pair from the device's TAC
/// 3. Generating MAC pair from the device's WiFi/BT OUI
/// 4. Generating serial from brand pattern
/// 5. Generating android_id, gsf_id, drm_id
/// 6. Formatting Build.FINGERPRINT
/// 7. Validating cross-field consistency
pub struct FingerprintGeneratorImpl {
    db: Arc<DeviceDatabaseImpl>,
}

impl FingerprintGeneratorImpl {
    /// Create a new generator with the given device database.
    pub fn new(db: Arc<DeviceDatabaseImpl>) -> Self {
        Self { db }
    }

    /// Select a device entry from the database matching the given constraints.
    fn select_device(&self, constraints: &GenerateConstraints) -> Result<DeviceEntry> {
        let query = DeviceQuery {
            brand: constraints.brand.clone(),
            model: constraints.model.clone(),
            min_sdk: constraints.min_sdk,
            max_sdk: constraints.max_sdk,
            min_year: constraints.min_year,
            max_year: constraints.max_year,
            fts_query: None,
            limit: Some(1),
        };

        let results = self.db.query_matching(&query)
            .context("Failed to query device database")?;

        if let Some(entry) = results.into_iter().next() {
            Ok(entry)
        } else {
            // Fallback: get a random device if no match found
            self.db.random_device(constraints.brand.as_deref())
                .context("No matching device found in database")
        }
    }

    /// Pick the first TAC code from a comma-separated list.
    fn pick_tac(tac_codes: &str) -> Result<&str> {
        let tacs: Vec<&str> = tac_codes.split(',').map(|s| s.trim()).collect();
        if tacs.is_empty() || tacs[0].is_empty() {
            anyhow::bail!("Device has no TAC codes");
        }
        // Pick a random TAC from available ones
        let mut rng = rand::thread_rng();
        let idx = rng.gen_range(0..tacs.len());
        Ok(tacs[idx])
    }

    /// Pick the first OUI from a comma-separated list.
    fn pick_oui(oui_list: &str) -> Result<&str> {
        let ouis: Vec<&str> = oui_list.split(',').map(|s| s.trim()).collect();
        if ouis.is_empty() || ouis[0].is_empty() {
            anyhow::bail!("Device has no OUI prefixes");
        }
        let mut rng = rand::thread_rng();
        let idx = rng.gen_range(0..ouis.len());
        Ok(ouis[idx])
    }

    /// Generate a 16-character hex android_id.
    fn generate_android_id() -> String {
        let mut rng = rand::thread_rng();
        let bytes: [u8; 8] = rng.gen();
        bytes.iter().map(|b| format!("{:02x}", b)).collect()
    }

    /// Generate a 19-digit decimal GSF ID.
    fn generate_gsf_id() -> String {
        let mut rng = rand::thread_rng();
        // GSF ID is a 19-digit decimal number (fits in u64 range)
        // First digit must not be 0 to ensure exactly 19 digits
        let first: u64 = rng.gen_range(1..10);
        let rest: u64 = rng.gen_range(0..1_000_000_000_000_000_000);
        format!("{}{:018}", first, rest)
    }

    /// Generate 32 random bytes for DRM ID.
    fn generate_drm_id() -> Vec<u8> {
        let mut rng = rand::thread_rng();
        let mut bytes = vec![0u8; 32];
        rng.fill(bytes.as_mut_slice());
        bytes
    }

    /// Parse sensors JSON into SensorInfo vec.
    fn parse_sensors(json: &str) -> Vec<SensorInfo> {
        serde_json::from_str::<Vec<serde_json::Value>>(json)
            .unwrap_or_default()
            .into_iter()
            .map(|v| SensorInfo {
                name: v.get("name").and_then(|n| n.as_str()).unwrap_or("Unknown").to_string(),
                vendor: v.get("vendor").and_then(|n| n.as_str()).unwrap_or("Unknown").to_string(),
                sensor_type: v.get("type").and_then(|n| n.as_u64()).unwrap_or(0) as u32,
                resolution: v.get("resolution").and_then(|n| n.as_f64()).unwrap_or(0.001) as f32,
                max_range: v.get("max_range").and_then(|n| n.as_f64()).unwrap_or(39.2266) as f32,
                power: v.get("power").and_then(|n| n.as_f64()).unwrap_or(0.5) as f32,
            })
            .collect()
    }

    /// Parse cameras JSON into CameraInfo vec.
    fn parse_cameras(json: &str) -> Vec<CameraInfo> {
        serde_json::from_str::<Vec<serde_json::Value>>(json)
            .unwrap_or_default()
            .into_iter()
            .map(|v| CameraInfo {
                id: v.get("id").and_then(|n| n.as_str()).unwrap_or("0").to_string(),
                facing: match v.get("facing").and_then(|n| n.as_str()).unwrap_or("back") {
                    "front" => CameraFacing::Front,
                    "external" => CameraFacing::External,
                    _ => CameraFacing::Back,
                },
                megapixels: v.get("megapixels").and_then(|n| n.as_f64()).unwrap_or(12.0) as f32,
                focal_length: v.get("focal_length").and_then(|n| n.as_f64()).unwrap_or(4.25) as f32,
                aperture: v.get("aperture").and_then(|n| n.as_f64()).unwrap_or(1.8) as f32,
                sensor_width_mm: v.get("sensor_width_mm").and_then(|n| n.as_f64()).unwrap_or(6.17) as f32,
                sensor_height_mm: v.get("sensor_height_mm").and_then(|n| n.as_f64()).unwrap_or(4.55) as f32,
            })
            .collect()
    }

    /// Determine supported ABIs based on hardware/architecture.
    fn get_supported_abis(hardware: &str) -> (Vec<String>, Vec<String>, Vec<String>) {
        let is_64bit = true; // All modern Android devices are 64-bit
        let is_arm = hardware != "x86" && hardware != "x86_64";

        if is_arm && is_64bit {
            (
                vec!["arm64-v8a".to_string(), "armeabi-v7a".to_string(), "armeabi".to_string()],
                vec!["armeabi-v7a".to_string(), "armeabi".to_string()],
                vec!["arm64-v8a".to_string()],
            )
        } else if is_arm {
            (
                vec!["armeabi-v7a".to_string(), "armeabi".to_string()],
                vec!["armeabi-v7a".to_string(), "armeabi".to_string()],
                vec![],
            )
        } else {
            (
                vec!["x86_64".to_string(), "x86".to_string()],
                vec!["x86".to_string()],
                vec!["x86_64".to_string()],
            )
        }
    }
}

impl FingerprintGenerator for FingerprintGeneratorImpl {
    fn generate(&self, constraints: &GenerateConstraints) -> Result<CorrelatedFingerprint> {
        // 1. Query DeviceDB for matching device
        let entry = self.select_device(constraints)?;

        // 2. Generate IMEI pair from device's TAC
        let tac = Self::pick_tac(&entry.tac_codes)?;
        let (imei_slot0, imei_slot1) = imei::generate_imei_pair(tac)
            .context("Failed to generate IMEI pair")?;

        // 3. Generate MAC pair from device's WiFi/BT OUI
        let wifi_oui = Self::pick_oui(&entry.wifi_oui)?;
        let bt_oui = Self::pick_oui(&entry.bt_oui)?;
        let (mac_wifi, mac_bluetooth) = mac::generate_mac_pair(wifi_oui, bt_oui)
            .context("Failed to generate MAC pair")?;
        // Ethernet MAC uses same OUI as WiFi
        let mac_ethernet = mac::generate_mac(wifi_oui)
            .context("Failed to generate ethernet MAC")?;

        // 4. Generate serial from brand
        let serial = build_fp::generate_serial(&entry.brand);

        // 5. Generate android_id (16-char hex), gsf_id (19-digit decimal), drm_id (32 random bytes)
        let android_id = Self::generate_android_id();
        let gsf_id = Self::generate_gsf_id();
        let drm_id = Self::generate_drm_id();

        // 5b. Generate GAID (Google Advertising ID, UUID v4 format)
        let gaid = sim::generate_gaid();

        // 5c. Generate SIM operator data (dual-SIM)
        let sim_slot0 = sim::generate_sim_info(0);
        let sim_slot1 = Some(sim::generate_sim_info(1));

        // 6. Format Build.FINGERPRINT
        let fingerprint = build_fp::format_fingerprint(&entry);

        // 7. Determine ABIs
        let (supported_abis, supported_32_bit_abis, supported_64_bit_abis) =
            Self::get_supported_abis(&entry.hardware);

        // 8. Parse sensor and camera profiles
        let sensors = Self::parse_sensors(&entry.sensors_json);
        let cameras = Self::parse_cameras(&entry.cameras_json);

        // 9. Assemble CorrelatedFingerprint
        let fp = CorrelatedFingerprint {
            brand: entry.brand.clone(),
            model: entry.model.clone(),
            manufacturer: entry.manufacturer.clone(),
            product: entry.product.clone(),
            device: entry.device.clone(),
            hardware: entry.hardware.clone(),
            board: entry.board.clone(),
            display: entry.build_id.clone(),
            fingerprint,
            serial,
            host: format!("{}{}", entry.device, &*obfstr!(".runprod.svc")),
            id: entry.build_id.clone(),
            tags: entry.tags.clone(),
            build_type: entry.build_type.clone(),
            time: chrono::Utc::now().timestamp(),
            bootloader: entry.bootloader.clone(),
            radio: entry.radio.clone(),
            user: (&*obfstr!("android-build")).to_string(),
            cpu_abi: supported_abis.first().cloned().unwrap_or_default(),
            cpu_abi2: supported_abis.get(1).cloned().unwrap_or_default(),
            supported_abis,
            supported_32_bit_abis,
            supported_64_bit_abis,

            // Version fields
            sdk_int: entry.sdk_int,
            release: entry.version_release.clone(),
            security_patch: entry.security_patch.clone(),
            incremental: entry.incremental.clone(),
            codename: "REL".to_string(),
            base_os: String::new(),

            // Identifiers
            imei_slot0,
            imei_slot1,
            meid: String::new(), // MEID is CDMA-specific, often empty
            android_id,
            gsf_id,
            drm_id,

            // Advertising identifier
            gaid,

            // Network identifiers
            mac_wifi,
            mac_bluetooth,
            mac_ethernet,

            // SIM operator data
            sim_slot0,
            sim_slot1,

            // Display parameters
            screen_width: entry.screen_width,
            screen_height: entry.screen_height,
            density_dpi: entry.density_dpi,
            refresh_rate: entry.refresh_rate,

            // Hardware info
            cpu_model: entry.cpu_model.clone(),
            cpu_cores: entry.cpu_cores,
            cpu_freq_mhz: entry.cpu_freq_mhz,
            ram_mb: entry.ram_mb,
            storage_gb: entry.storage_gb,
            gpu_vendor: entry.gpu_vendor.clone(),
            gpu_renderer: entry.gpu_renderer.clone(),

            // Sensor and camera profiles
            sensors,
            cameras,
        };

        // 10. Validate consistency
        let issues = consistency::validate_consistency(&fp);
        if !issues.is_empty() {
            // Log issues but don't fail — the fingerprint is still usable
            // In production, these would be reported to the AI validator
            eprintln!(
                "[FingerprintGenerator] Consistency warnings for {}/{}: {:?}",
                fp.brand, fp.model, issues
            );
        }

        Ok(fp)
    }

    fn validate_consistency(&self, fp: &CorrelatedFingerprint) -> Vec<String> {
        consistency::validate_consistency(fp)
    }

    fn generate_imei(&self, tac: &str) -> Result<String> {
        imei::generate_imei(tac)
    }

    fn generate_mac(&self, oui: &str) -> Result<String> {
        mac::generate_mac(oui)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::device_db::DeviceDatabaseImpl;
    use crate::fingerprint::build_fp::validate_fingerprint_format;
    use crate::fingerprint::imei::luhn_verify;
    use crate::fingerprint::mac::{is_locally_administered, validate_mac_format};
    use crate::fingerprint::sim::validate_gaid_format;

    /// Create a test database with sample device entries.
    fn create_test_db() -> Arc<DeviceDatabaseImpl> {
        let db = DeviceDatabaseImpl::open_in_memory()
            .expect("Failed to create in-memory test database");

        let devices = vec![
            sample_samsung_s23(),
            sample_pixel_8(),
            sample_xiaomi_14(),
        ];

        for device in &devices {
            db.insert_device(device).expect("Failed to insert test device");
        }

        Arc::new(db)
    }

    fn sample_samsung_s23() -> DeviceEntry {
        DeviceEntry {
            id: 0,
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
            tac_codes: "35397012,35397013".to_string(),
            wifi_oui: "9C:FC:01,A4:77:33".to_string(),
            bt_oui: "9C:FC:01".to_string(),
            screen_width: 1440,
            screen_height: 3088,
            density_dpi: 560,
            refresh_rate: 120.0,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno (TM) 740".to_string(),
            sensors_json: r#"[{"type":1,"vendor":"STM","name":"LSM6DSO Accelerometer","resolution":0.0012,"max_range":78.4532}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":200,"focal_length":6.3,"aperture":1.7}]"#.to_string(),
            fonts_json: r#"["Roboto","NotoSansCJK"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 14; SM-S918B)".to_string(),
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

    fn sample_pixel_8() -> DeviceEntry {
        DeviceEntry {
            id: 0,
            brand: "Google".to_string(),
            model: "Pixel 8 Pro".to_string(),
            manufacturer: "Google".to_string(),
            product: "husky".to_string(),
            device: "husky".to_string(),
            hardware: "tensor".to_string(),
            board: "zuma".to_string(),
            build_id: "AD1A.240405.003".to_string(),
            fingerprint: "google/husky/husky:14/AD1A.240405.003/11480754:user/release-keys".to_string(),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-04-05".to_string(),
            incremental: "11480754".to_string(),
            tac_codes: "35824011".to_string(),
            wifi_oui: "F4:F5:D8".to_string(),
            bt_oui: "F4:F5:D8".to_string(),
            screen_width: 1344,
            screen_height: 2992,
            density_dpi: 480,
            refresh_rate: 120.0,
            gpu_vendor: "ARM".to_string(),
            gpu_renderer: "Mali-G715 Immortalis MC10".to_string(),
            sensors_json: r#"[{"type":1,"vendor":"Bosch","name":"BMI260 Accelerometer"}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":50}]"#.to_string(),
            fonts_json: r#"["Roboto","NotoSans"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro)".to_string(),
            year: 2023,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Tensor G3".to_string(),
            cpu_cores: 9,
            cpu_freq_mhz: 2910,
            ram_mb: 12288,
            storage_gb: 128,
            bootloader: "slider.20240405.00".to_string(),
            radio: "g5300q-240405-240402-B-11453108".to_string(),
        }
    }

    fn sample_xiaomi_14() -> DeviceEntry {
        DeviceEntry {
            id: 0,
            brand: "Xiaomi".to_string(),
            model: "2311DRK48C".to_string(),
            manufacturer: "Xiaomi".to_string(),
            product: "houji".to_string(),
            device: "houji".to_string(),
            hardware: "qcom".to_string(),
            board: "pineapple".to_string(),
            build_id: "UKQ1.231003.002".to_string(),
            fingerprint: "Xiaomi/houji/houji:14/UKQ1.231003.002/V816.0.5.0.UNCCNXM:user/release-keys".to_string(),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-02-01".to_string(),
            incremental: "V816.0.5.0.UNCCNXM".to_string(),
            tac_codes: "86388004".to_string(),
            wifi_oui: "28:6C:07".to_string(),
            bt_oui: "28:6C:07".to_string(),
            screen_width: 1440,
            screen_height: 3200,
            density_dpi: 560,
            refresh_rate: 120.0,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno (TM) 750".to_string(),
            sensors_json: r#"[{"type":1,"vendor":"QTI","name":"sns_accel"}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":50}]"#.to_string(),
            fonts_json: r#"["Roboto","MiSans"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 14; 2311DRK48C)".to_string(),
            year: 2024,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Snapdragon 8 Gen 3".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 3300,
            ram_mb: 16384,
            storage_gb: 512,
            bootloader: "unknown".to_string(),
            radio: "".to_string(),
        }
    }

    // ─── Core generation tests ──────────────────────────────────────────────

    #[test]
    fn test_generate_unconstrained() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // Basic field presence checks
        assert!(!fp.brand.is_empty());
        assert!(!fp.model.is_empty());
        assert!(!fp.fingerprint.is_empty());
        assert!(!fp.serial.is_empty());
        assert!(!fp.android_id.is_empty());
        assert!(!fp.gsf_id.is_empty());
        assert_eq!(fp.drm_id.len(), 32);
    }

    #[test]
    fn test_generate_with_brand_constraint() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };

        let fp = gen.generate(&constraints).expect("Generation should succeed");
        assert_eq!(fp.brand, "Samsung");
        assert!(fp.fingerprint.to_lowercase().starts_with("samsung/"));
    }

    #[test]
    fn test_generate_imei_valid() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // Both IMEIs must be 15 digits and pass Luhn
        assert_eq!(fp.imei_slot0.len(), 15);
        assert_eq!(fp.imei_slot1.len(), 15);
        assert!(luhn_verify(&fp.imei_slot0), "IMEI slot0 failed Luhn: {}", fp.imei_slot0);
        assert!(luhn_verify(&fp.imei_slot1), "IMEI slot1 failed Luhn: {}", fp.imei_slot1);
        assert_ne!(fp.imei_slot0, fp.imei_slot1, "Dual-SIM IMEIs must differ");
    }

    #[test]
    fn test_generate_mac_valid() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // All MACs must be valid format and universally administered
        assert!(validate_mac_format(&fp.mac_wifi), "WiFi MAC invalid: {}", fp.mac_wifi);
        assert!(validate_mac_format(&fp.mac_bluetooth), "BT MAC invalid: {}", fp.mac_bluetooth);
        assert!(validate_mac_format(&fp.mac_ethernet), "Ethernet MAC invalid: {}", fp.mac_ethernet);

        assert!(!is_locally_administered(&fp.mac_wifi), "WiFi MAC should be universally administered");
        assert!(!is_locally_administered(&fp.mac_bluetooth), "BT MAC should be universally administered");
        assert!(!is_locally_administered(&fp.mac_ethernet), "Ethernet MAC should be universally administered");
    }

    #[test]
    fn test_generate_fingerprint_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        assert!(
            validate_fingerprint_format(&fp.fingerprint),
            "Build.FINGERPRINT format invalid: {}",
            fp.fingerprint
        );
    }

    #[test]
    fn test_generate_android_id_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // android_id: 16-char hex
        assert_eq!(fp.android_id.len(), 16, "android_id should be 16 chars");
        assert!(
            fp.android_id.chars().all(|c| c.is_ascii_hexdigit()),
            "android_id should be hex: {}",
            fp.android_id
        );
    }

    #[test]
    fn test_generate_gsf_id_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // gsf_id: 19-digit decimal
        assert_eq!(fp.gsf_id.len(), 19, "gsf_id should be 19 digits, got: {}", fp.gsf_id);
        assert!(
            fp.gsf_id.chars().all(|c| c.is_ascii_digit()),
            "gsf_id should be all digits: {}",
            fp.gsf_id
        );
        // First digit should not be 0
        assert_ne!(
            fp.gsf_id.chars().next().unwrap(),
            '0',
            "gsf_id first digit should not be 0"
        );
    }

    #[test]
    fn test_generate_consistency_validation() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };

        let fp = gen.generate(&constraints).expect("Generation should succeed");
        let issues = gen.validate_consistency(&fp);

        // A properly generated fingerprint should have no critical issues
        // (brand mismatch, IMEI format, MAC format are the critical ones)
        for issue in &issues {
            assert!(
                !issue.contains("Brand mismatch"),
                "Should not have brand mismatch: {}",
                issue
            );
            assert!(
                !issue.contains("IMEI slot0 invalid"),
                "Should not have IMEI format issue: {}",
                issue
            );
            assert!(
                !issue.contains("WiFi MAC invalid"),
                "Should not have MAC format issue: {}",
                issue
            );
        }
    }

    #[test]
    fn test_generate_serial_matches_brand() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);

        // Samsung serial should be 11 chars starting with 'R'
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };
        let fp = gen.generate(&constraints).expect("Generation should succeed");
        assert_eq!(fp.serial.len(), 11);
        assert!(fp.serial.starts_with('R'));

        // Google serial should be 10 chars
        let constraints = GenerateConstraints {
            brand: Some("Google".to_string()),
            ..Default::default()
        };
        let fp = gen.generate(&constraints).expect("Generation should succeed");
        assert_eq!(fp.serial.len(), 10);

        // Xiaomi serial should be 12 chars
        let constraints = GenerateConstraints {
            brand: Some("Xiaomi".to_string()),
            ..Default::default()
        };
        let fp = gen.generate(&constraints).expect("Generation should succeed");
        assert_eq!(fp.serial.len(), 12);
    }

    #[test]
    fn test_generate_supported_abis() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // All modern devices should have arm64-v8a or x86_64
        assert!(!fp.supported_abis.is_empty(), "supported_abis should not be empty");
        assert!(!fp.cpu_abi.is_empty(), "cpu_abi should not be empty");
    }

    #[test]
    fn test_generate_display_params() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        assert_eq!(fp.screen_width, 1440);
        assert_eq!(fp.screen_height, 3088);
        assert_eq!(fp.density_dpi, 560);
        assert_eq!(fp.refresh_rate, 120.0);
    }

    #[test]
    fn test_generate_multiple_unique() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };

        // Generate multiple fingerprints — identifiers should differ
        let fp1 = gen.generate(&constraints).expect("Generation 1 should succeed");
        let fp2 = gen.generate(&constraints).expect("Generation 2 should succeed");

        // Random fields should differ (statistically near-certain)
        assert_ne!(fp1.imei_slot0, fp2.imei_slot0, "IMEIs should be unique per generation");
        assert_ne!(fp1.android_id, fp2.android_id, "android_ids should be unique");
        assert_ne!(fp1.serial, fp2.serial, "serials should be unique");
    }

    // ─── Helper function tests ──────────────────────────────────────────────

    #[test]
    fn test_generate_android_id_format_standalone() {
        for _ in 0..100 {
            let id = FingerprintGeneratorImpl::generate_android_id();
            assert_eq!(id.len(), 16);
            assert!(id.chars().all(|c| c.is_ascii_hexdigit()));
        }
    }

    #[test]
    fn test_generate_gsf_id_format_standalone() {
        for _ in 0..100 {
            let id = FingerprintGeneratorImpl::generate_gsf_id();
            assert_eq!(id.len(), 19);
            assert!(id.chars().all(|c| c.is_ascii_digit()));
            assert_ne!(id.chars().next().unwrap(), '0');
        }
    }

    #[test]
    fn test_generate_drm_id_length() {
        let drm = FingerprintGeneratorImpl::generate_drm_id();
        assert_eq!(drm.len(), 32);
    }

    #[test]
    fn test_pick_tac_single() {
        let tac = FingerprintGeneratorImpl::pick_tac("35397012").unwrap();
        assert_eq!(tac, "35397012");
    }

    #[test]
    fn test_pick_tac_multiple() {
        let tac = FingerprintGeneratorImpl::pick_tac("35397012,35397013").unwrap();
        assert!(tac == "35397012" || tac == "35397013");
    }

    #[test]
    fn test_pick_tac_empty_fails() {
        assert!(FingerprintGeneratorImpl::pick_tac("").is_err());
    }

    #[test]
    fn test_pick_oui_single() {
        let oui = FingerprintGeneratorImpl::pick_oui("9C:FC:01").unwrap();
        assert_eq!(oui, "9C:FC:01");
    }

    #[test]
    fn test_pick_oui_multiple() {
        let oui = FingerprintGeneratorImpl::pick_oui("9C:FC:01,A4:77:33").unwrap();
        assert!(oui == "9C:FC:01" || oui == "A4:77:33");
    }

    #[test]
    fn test_pick_oui_empty_fails() {
        assert!(FingerprintGeneratorImpl::pick_oui("").is_err());
    }

    // ─── GAID generation tests ──────────────────────────────────────────────

    #[test]
    fn test_generate_gaid_valid_uuid_v4() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        assert!(
            validate_gaid_format(&fp.gaid),
            "GAID should be valid UUID v4 format: {}",
            fp.gaid
        );
    }

    #[test]
    fn test_generate_gaid_unique_per_generation() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp1 = gen.generate(&constraints).expect("Generation 1 should succeed");
        let fp2 = gen.generate(&constraints).expect("Generation 2 should succeed");

        assert_ne!(fp1.gaid, fp2.gaid, "GAIDs should be unique per generation");
    }

    // ─── SIM data generation tests ──────────────────────────────────────────

    #[test]
    fn test_generate_sim_slot0_present() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // SIM slot 0 should always be present
        assert!(!fp.sim_slot0.mcc.is_empty(), "SIM slot0 MCC should not be empty");
        assert!(!fp.sim_slot0.mnc.is_empty(), "SIM slot0 MNC should not be empty");
        assert!(!fp.sim_slot0.operator_name.is_empty(), "SIM slot0 operator should not be empty");
        assert!(!fp.sim_slot0.phone_number.is_empty(), "SIM slot0 phone should not be empty");
        assert!(!fp.sim_slot0.iccid.is_empty(), "SIM slot0 ICCID should not be empty");
        assert!(!fp.sim_slot0.imsi.is_empty(), "SIM slot0 IMSI should not be empty");
        assert_eq!(fp.sim_slot0.slot_index, 0);
    }

    #[test]
    fn test_generate_sim_slot1_present() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // SIM slot 1 should be present (dual-SIM)
        assert!(fp.sim_slot1.is_some(), "SIM slot1 should be present for dual-SIM");
        let sim1 = fp.sim_slot1.unwrap();
        assert!(!sim1.mcc.is_empty());
        assert!(!sim1.mnc.is_empty());
        assert_eq!(sim1.slot_index, 1);
    }

    #[test]
    fn test_generate_sim_mcc_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // MCC should be exactly 3 digits
        assert_eq!(fp.sim_slot0.mcc.len(), 3);
        assert!(fp.sim_slot0.mcc.chars().all(|c| c.is_ascii_digit()));
    }

    #[test]
    fn test_generate_sim_imsi_starts_with_mcc_mnc() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        let expected_prefix = format!("{}{}", fp.sim_slot0.mcc, fp.sim_slot0.mnc);
        assert!(
            fp.sim_slot0.imsi.starts_with(&expected_prefix),
            "IMSI '{}' should start with MCC+MNC '{}'",
            fp.sim_slot0.imsi, expected_prefix
        );
        assert_eq!(fp.sim_slot0.imsi.len(), 15, "IMSI should be 15 digits");
    }

    #[test]
    fn test_generate_sim_iccid_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        assert_eq!(fp.sim_slot0.iccid.len(), 20, "ICCID should be 20 digits");
        assert!(fp.sim_slot0.iccid.starts_with("89"), "ICCID should start with '89'");
        assert!(fp.sim_slot0.iccid.chars().all(|c| c.is_ascii_digit()));
    }

    #[test]
    fn test_generate_sim_phone_number_format() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        assert!(
            fp.sim_slot0.phone_number.starts_with('+'),
            "Phone number should start with '+': {}",
            fp.sim_slot0.phone_number
        );
        assert!(
            fp.sim_slot0.phone_number[1..].chars().all(|c| c.is_ascii_digit()),
            "Phone number after '+' should be all digits: {}",
            fp.sim_slot0.phone_number
        );
    }

    // ─── Completeness test (all fields non-empty) ───────────────────────────

    #[test]
    fn test_generate_all_fields_non_empty() {
        let db = create_test_db();
        let gen = FingerprintGeneratorImpl::new(db);
        let constraints = GenerateConstraints::default();

        let fp = gen.generate(&constraints).expect("Generation should succeed");

        // Build fields
        assert!(!fp.brand.is_empty(), "brand should not be empty");
        assert!(!fp.model.is_empty(), "model should not be empty");
        assert!(!fp.manufacturer.is_empty(), "manufacturer should not be empty");
        assert!(!fp.product.is_empty(), "product should not be empty");
        assert!(!fp.device.is_empty(), "device should not be empty");
        assert!(!fp.hardware.is_empty(), "hardware should not be empty");
        assert!(!fp.board.is_empty(), "board should not be empty");
        assert!(!fp.fingerprint.is_empty(), "fingerprint should not be empty");
        assert!(!fp.serial.is_empty(), "serial should not be empty");
        assert!(!fp.id.is_empty(), "id should not be empty");
        assert!(!fp.tags.is_empty(), "tags should not be empty");
        assert!(!fp.build_type.is_empty(), "build_type should not be empty");

        // Version fields
        assert!(fp.sdk_int > 0, "sdk_int should be > 0");
        assert!(!fp.release.is_empty(), "release should not be empty");
        assert!(!fp.incremental.is_empty(), "incremental should not be empty");

        // Identifiers
        assert!(!fp.imei_slot0.is_empty(), "imei_slot0 should not be empty");
        assert!(!fp.imei_slot1.is_empty(), "imei_slot1 should not be empty");
        assert!(!fp.android_id.is_empty(), "android_id should not be empty");
        assert!(!fp.gsf_id.is_empty(), "gsf_id should not be empty");
        assert!(!fp.drm_id.is_empty(), "drm_id should not be empty");
        assert!(!fp.gaid.is_empty(), "gaid should not be empty");

        // Network
        assert!(!fp.mac_wifi.is_empty(), "mac_wifi should not be empty");
        assert!(!fp.mac_bluetooth.is_empty(), "mac_bluetooth should not be empty");

        // SIM
        assert!(!fp.sim_slot0.mcc.is_empty(), "sim_slot0.mcc should not be empty");
        assert!(!fp.sim_slot0.phone_number.is_empty(), "sim_slot0.phone_number should not be empty");

        // Display
        assert!(fp.screen_width > 0, "screen_width should be > 0");
        assert!(fp.screen_height > 0, "screen_height should be > 0");
        assert!(fp.density_dpi > 0, "density_dpi should be > 0");

        // Hardware
        assert!(!fp.cpu_model.is_empty(), "cpu_model should not be empty");
        assert!(fp.cpu_cores > 0, "cpu_cores should be > 0");
        assert!(fp.ram_mb > 0, "ram_mb should be > 0");
    }
}
