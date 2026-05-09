//! SQLite wrapper for the device fingerprint database.
//!
//! Uses `rusqlite` with FTS5 for full-text search by brand/model.
//! Implements the `DeviceDatabase` trait defined in `mod.rs`.

use anyhow::{Context, Result};
use rusqlite::{params, Connection, OpenFlags};
use std::sync::Mutex;

use super::{DeviceDatabase, DeviceEntry, DeviceQuery};
use tiger_obfstr::obfstr;

/// Concrete implementation of `DeviceDatabase` backed by SQLite + FTS5.
///
/// Thread-safe via internal `Mutex<Connection>`. For single-threaded use,
/// the mutex overhead is negligible.
pub struct DeviceDatabaseImpl {
    conn: Mutex<Connection>,
}

impl DeviceDatabaseImpl {
    /// Open or create the device database at the given path.
    ///
    /// If the database file does not exist, it will be created with the
    /// required schema (including FTS5 virtual table).
    pub fn open(path: &str) -> Result<Self> {
        let conn = Connection::open_with_flags(
            path,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_CREATE
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )
        .with_context(|| format!("Failed to open device database at: {}", path))?;

        let db = Self { conn: Mutex::new(conn) };
        db.initialize_schema()?;
        Ok(db)
    }

    /// Open an in-memory database (useful for testing).
    pub fn open_in_memory() -> Result<Self> {
        let conn = Connection::open_in_memory()
            .context("Failed to open in-memory device database")?;

        let db = Self { conn: Mutex::new(conn) };
        db.initialize_schema()?;
        Ok(db)
    }

    /// Create the database schema if it doesn't already exist.
    fn initialize_schema(&self) -> Result<()> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let schema = format!(
            "{}\n{}\n{}\n{}",
            &*obfstr!("CREATE TABLE IF NOT EXISTS device_fingerprints (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                brand           TEXT NOT NULL,
                model           TEXT NOT NULL,
                manufacturer    TEXT NOT NULL,
                product         TEXT NOT NULL,
                device          TEXT NOT NULL,
                hardware        TEXT NOT NULL,
                board           TEXT NOT NULL,
                build_id        TEXT NOT NULL DEFAULT '',
                fingerprint     TEXT NOT NULL,
                version_release TEXT NOT NULL,
                version_sdk     INTEGER NOT NULL,
                security_patch  TEXT NOT NULL DEFAULT '',
                incremental     TEXT NOT NULL DEFAULT '',
                codename        TEXT NOT NULL DEFAULT 'REL',
                tac             TEXT NOT NULL DEFAULT '',
                serial_pattern  TEXT NOT NULL DEFAULT '',
                wifi_oui        TEXT NOT NULL DEFAULT '',
                bt_oui          TEXT NOT NULL DEFAULT '',
                screen_width    INTEGER NOT NULL DEFAULT 0,
                screen_height   INTEGER NOT NULL DEFAULT 0,
                density         REAL NOT NULL DEFAULT 0.0,
                density_dpi     INTEGER NOT NULL DEFAULT 0,
                refresh_rate    REAL NOT NULL DEFAULT 60.0,
                gpu_vendor      TEXT NOT NULL DEFAULT '',
                gpu_renderer    TEXT NOT NULL DEFAULT '',
                sensors_json    TEXT NOT NULL DEFAULT '[]',
                cameras_json    TEXT NOT NULL DEFAULT '[]',
                fonts_json      TEXT NOT NULL DEFAULT '[]',
                ua_template     TEXT NOT NULL DEFAULT '',
                year            INTEGER NOT NULL DEFAULT 0,
                region          TEXT NOT NULL DEFAULT '',
                build_type      TEXT NOT NULL DEFAULT 'user',
                tags            TEXT NOT NULL DEFAULT 'release-keys',
                cpu_model       TEXT NOT NULL DEFAULT '',
                cpu_cores       INTEGER NOT NULL DEFAULT 0,
                cpu_freq_mhz    INTEGER NOT NULL DEFAULT 0,
                ram_mb          INTEGER NOT NULL DEFAULT 0,
                storage_gb      INTEGER NOT NULL DEFAULT 0,
                bootloader      TEXT NOT NULL DEFAULT '',
                radio           TEXT NOT NULL DEFAULT ''
            );"),
            &*obfstr!("CREATE VIRTUAL TABLE IF NOT EXISTS device_fts USING fts5(
                brand,
                model,
                manufacturer,
                content=device_fingerprints,
                content_rowid=id
            );"),
            &*obfstr!("CREATE TABLE IF NOT EXISTS db_metadata (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );"),
            &*obfstr!("INSERT OR IGNORE INTO db_metadata (key, value) VALUES ('version', '1');"),
        );
        conn.execute_batch(&schema)
            .context("Failed to initialize device database schema")?;

        Ok(())
    }

    /// Insert a device entry into the database (and update FTS index).
    pub fn insert_device(&self, entry: &DeviceEntry) -> Result<i64> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        conn.execute(
            &*obfstr!("INSERT INTO device_fingerprints (
                brand, model, manufacturer, product, device, hardware, board,
                build_id, fingerprint, version_release, version_sdk, security_patch,
                incremental, codename, tac, serial_pattern, wifi_oui, bt_oui,
                screen_width, screen_height, density, density_dpi, refresh_rate,
                gpu_vendor, gpu_renderer, sensors_json, cameras_json, fonts_json,
                ua_template, year, region, build_type, tags,
                cpu_model, cpu_cores, cpu_freq_mhz, ram_mb, storage_gb,
                bootloader, radio
            ) VALUES (
                ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                ?8, ?9, ?10, ?11, ?12,
                ?13, ?14, ?15, ?16, ?17, ?18,
                ?19, ?20, ?21, ?22, ?23,
                ?24, ?25, ?26, ?27, ?28,
                ?29, ?30, ?31, ?32, ?33,
                ?34, ?35, ?36, ?37, ?38,
                ?39, ?40
            )"),
            params![
                entry.brand,
                entry.model,
                entry.manufacturer,
                entry.product,
                entry.device,
                entry.hardware,
                entry.board,
                entry.build_id,
                entry.fingerprint,
                entry.version_release,
                entry.sdk_int,
                entry.security_patch,
                entry.incremental,
                "REL", // codename - stored separately in DB but not in DeviceEntry struct
                entry.tac_codes,
                "", // serial_pattern
                entry.wifi_oui,
                entry.bt_oui,
                entry.screen_width,
                entry.screen_height,
                entry.density_dpi as f64 / 160.0, // density = dpi / 160
                entry.density_dpi,
                entry.refresh_rate,
                entry.gpu_vendor,
                entry.gpu_renderer,
                entry.sensors_json,
                entry.cameras_json,
                entry.fonts_json,
                entry.ua_template,
                entry.year,
                "", // region
                entry.build_type,
                entry.tags,
                entry.cpu_model,
                entry.cpu_cores,
                entry.cpu_freq_mhz,
                entry.ram_mb,
                entry.storage_gb,
                entry.bootloader,
                entry.radio,
            ],
        ).context("Failed to insert device entry")?;

        let rowid = conn.last_insert_rowid();

        // Update FTS index
        conn.execute(
            &*obfstr!("INSERT INTO device_fts (rowid, brand, model, manufacturer) VALUES (?1, ?2, ?3, ?4)"),
            params![rowid, entry.brand, entry.model, entry.manufacturer],
        ).context("Failed to update FTS index")?;

        Ok(rowid)
    }

    /// Update an existing device entry in the database (matched by `entry.id`).
    ///
    /// Also updates the FTS index for the entry.
    pub fn update_device(&self, entry: &DeviceEntry) -> Result<()> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let rows_affected = conn.execute(
            &*obfstr!("UPDATE device_fingerprints SET
                brand = ?1, model = ?2, manufacturer = ?3, product = ?4,
                device = ?5, hardware = ?6, board = ?7, build_id = ?8,
                fingerprint = ?9, version_release = ?10, version_sdk = ?11,
                security_patch = ?12, incremental = ?13, tac = ?14,
                wifi_oui = ?15, bt_oui = ?16, screen_width = ?17,
                screen_height = ?18, density_dpi = ?19, refresh_rate = ?20,
                gpu_vendor = ?21, gpu_renderer = ?22, sensors_json = ?23,
                cameras_json = ?24, fonts_json = ?25, ua_template = ?26,
                year = ?27, build_type = ?28, tags = ?29,
                cpu_model = ?30, cpu_cores = ?31, cpu_freq_mhz = ?32,
                ram_mb = ?33, storage_gb = ?34, bootloader = ?35, radio = ?36
            WHERE id = ?37"),
            params![
                entry.brand,
                entry.model,
                entry.manufacturer,
                entry.product,
                entry.device,
                entry.hardware,
                entry.board,
                entry.build_id,
                entry.fingerprint,
                entry.version_release,
                entry.sdk_int,
                entry.security_patch,
                entry.incremental,
                entry.tac_codes,
                entry.wifi_oui,
                entry.bt_oui,
                entry.screen_width,
                entry.screen_height,
                entry.density_dpi,
                entry.refresh_rate,
                entry.gpu_vendor,
                entry.gpu_renderer,
                entry.sensors_json,
                entry.cameras_json,
                entry.fonts_json,
                entry.ua_template,
                entry.year,
                entry.build_type,
                entry.tags,
                entry.cpu_model,
                entry.cpu_cores,
                entry.cpu_freq_mhz,
                entry.ram_mb,
                entry.storage_gb,
                entry.bootloader,
                entry.radio,
                entry.id,
            ],
        ).context("Failed to update device entry")?;

        if rows_affected == 0 {
            anyhow::bail!("No device found with id={}", entry.id);
        }

        // Update FTS index: delete old, insert new
        conn.execute(
            &*obfstr!("DELETE FROM device_fts WHERE rowid = ?1"),
            params![entry.id],
        ).context("Failed to delete old FTS entry")?;

        conn.execute(
            &*obfstr!("INSERT INTO device_fts (rowid, brand, model, manufacturer) VALUES (?1, ?2, ?3, ?4)"),
            params![entry.id, entry.brand, entry.model, entry.manufacturer],
        ).context("Failed to insert updated FTS entry")?;

        Ok(())
    }

    /// Delete a device entry from the database by ID.
    ///
    /// Also removes the corresponding FTS index entry.
    pub fn delete_device(&self, id: i64) -> Result<()> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;

        // Delete from FTS index first
        conn.execute(
            &*obfstr!("DELETE FROM device_fts WHERE rowid = ?1"),
            params![id],
        ).context("Failed to delete FTS entry")?;

        // Delete from main table
        conn.execute(
            &*obfstr!("DELETE FROM device_fingerprints WHERE id = ?1"),
            params![id],
        ).context("Failed to delete device entry")?;

        Ok(())
    }

    /// Set the database version in the `db_metadata` table.
    pub fn set_version(&self, version: u64) -> Result<()> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        conn.execute(
            &*obfstr!("INSERT OR REPLACE INTO db_metadata (key, value) VALUES ('version', ?1)"),
            params![version.to_string()],
        ).context("Failed to set database version")?;

        Ok(())
    }

    /// Map a SQLite row to a `DeviceEntry`.
    fn row_to_entry(row: &rusqlite::Row) -> rusqlite::Result<DeviceEntry> {
        Ok(DeviceEntry {
            id: row.get("id")?,
            brand: row.get("brand")?,
            model: row.get("model")?,
            manufacturer: row.get("manufacturer")?,
            product: row.get("product")?,
            device: row.get("device")?,
            hardware: row.get("hardware")?,
            board: row.get("board")?,
            build_id: row.get("build_id")?,
            fingerprint: row.get("fingerprint")?,
            version_release: row.get("version_release")?,
            sdk_int: row.get::<_, u32>("version_sdk")?,
            security_patch: row.get("security_patch")?,
            incremental: row.get("incremental")?,
            tac_codes: row.get("tac")?,
            wifi_oui: row.get("wifi_oui")?,
            bt_oui: row.get("bt_oui")?,
            screen_width: row.get("screen_width")?,
            screen_height: row.get("screen_height")?,
            density_dpi: row.get("density_dpi")?,
            refresh_rate: row.get("refresh_rate")?,
            gpu_vendor: row.get("gpu_vendor")?,
            gpu_renderer: row.get("gpu_renderer")?,
            sensors_json: row.get("sensors_json")?,
            cameras_json: row.get("cameras_json")?,
            fonts_json: row.get("fonts_json")?,
            ua_template: row.get("ua_template")?,
            year: row.get("year")?,
            build_type: row.get("build_type")?,
            tags: row.get("tags")?,
            cpu_model: row.get("cpu_model")?,
            cpu_cores: row.get("cpu_cores")?,
            cpu_freq_mhz: row.get("cpu_freq_mhz")?,
            ram_mb: row.get("ram_mb")?,
            storage_gb: row.get("storage_gb")?,
            bootloader: row.get("bootloader")?,
            radio: row.get("radio")?,
        })
    }

    /// Build a WHERE clause from query constraints.
    fn build_where_clause(query: &DeviceQuery) -> (String, Vec<Box<dyn rusqlite::types::ToSql>>) {
        let mut conditions: Vec<String> = Vec::new();
        let mut params: Vec<Box<dyn rusqlite::types::ToSql>> = Vec::new();

        if let Some(ref brand) = query.brand {
            conditions.push(format!("brand = ?{}", params.len() + 1));
            params.push(Box::new(brand.clone()));
        }
        if let Some(ref model) = query.model {
            conditions.push(format!("model LIKE ?{}", params.len() + 1));
            params.push(Box::new(format!("%{}%", model)));
        }
        if let Some(min_sdk) = query.min_sdk {
            conditions.push(format!("version_sdk >= ?{}", params.len() + 1));
            params.push(Box::new(min_sdk));
        }
        if let Some(max_sdk) = query.max_sdk {
            conditions.push(format!("version_sdk <= ?{}", params.len() + 1));
            params.push(Box::new(max_sdk));
        }
        if let Some(min_year) = query.min_year {
            conditions.push(format!("year >= ?{}", params.len() + 1));
            params.push(Box::new(min_year));
        }
        if let Some(max_year) = query.max_year {
            conditions.push(format!("year <= ?{}", params.len() + 1));
            params.push(Box::new(max_year));
        }

        let where_clause = if conditions.is_empty() {
            String::new()
        } else {
            format!("WHERE {}", conditions.join(" AND "))
        };

        (where_clause, params)
    }
}

impl DeviceDatabase for DeviceDatabaseImpl {
    fn query_matching(&self, query: &DeviceQuery) -> Result<Vec<DeviceEntry>> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let (where_clause, params) = Self::build_where_clause(query);
        let limit = query.limit.unwrap_or(100);

        let sql = format!(
            "{} {} {}",
            &*obfstr!("SELECT * FROM device_fingerprints"),
            where_clause,
            &*obfstr!("ORDER BY RANDOM() LIMIT ?"),
        );

        // Build the parameter list dynamically
        let mut param_refs: Vec<&dyn rusqlite::types::ToSql> = Vec::new();
        for p in &params {
            param_refs.push(p.as_ref());
        }
        param_refs.push(&limit);

        let mut stmt = conn.prepare(&sql)
            .context("Failed to prepare query_matching statement")?;

        let entries = stmt
            .query_map(param_refs.as_slice(), |row| {
                Self::row_to_entry(row)
            })
            .context("Failed to execute query_matching")?
            .collect::<rusqlite::Result<Vec<_>>>()
            .context("Failed to collect query_matching results")?;

        Ok(entries)
    }

    fn find_by_model(&self, model_query: &str) -> Result<Vec<DeviceEntry>> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        // Use FTS5 full-text search on the device_fts virtual table
        let fts_query = format!("\"{}\"", model_query.replace('"', "\"\""));

        let sql = obfstr!("SELECT df.* FROM device_fingerprints df INNER JOIN device_fts fts ON df.id = fts.rowid WHERE device_fts MATCH ?1 ORDER BY rank LIMIT 50");

        let mut stmt = conn.prepare(&*sql)
            .context("Failed to prepare FTS5 search statement")?;

        let entries = stmt
            .query_map(params![fts_query], |row| Self::row_to_entry(row))
            .context("Failed to execute FTS5 search")?
            .collect::<rusqlite::Result<Vec<_>>>()
            .context("Failed to collect FTS5 search results")?;

        Ok(entries)
    }

    fn random_device(&self, brand: Option<&str>) -> Result<DeviceEntry> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let entry = if let Some(brand_filter) = brand {
            let mut stmt = conn.prepare(
                &*obfstr!("SELECT * FROM device_fingerprints WHERE brand = ?1 ORDER BY RANDOM() LIMIT 1")
            ).context("Failed to prepare random_device statement")?;
            stmt.query_row(params![brand_filter], |row| Self::row_to_entry(row))
                .context("No device found for the specified brand")?
        } else {
            let mut stmt = conn.prepare(
                &*obfstr!("SELECT * FROM device_fingerprints ORDER BY RANDOM() LIMIT 1")
            ).context("Failed to prepare random_device statement")?;
            stmt.query_row([], |row| Self::row_to_entry(row))
                .context("No devices in database")?
        };

        Ok(entry)
    }

    fn model_exists(&self, brand: &str, model: &str) -> Result<bool> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let count: u32 = conn.query_row(
            &*obfstr!("SELECT COUNT(*) FROM device_fingerprints WHERE brand = ?1 AND model = ?2"),
            params![brand, model],
            |row| row.get(0),
        ).context("Failed to check model_exists")?;

        Ok(count > 0)
    }

    fn count(&self) -> Result<u64> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let count: u64 = conn.query_row(
            &*obfstr!("SELECT COUNT(*) FROM device_fingerprints"),
            [],
            |row| row.get(0),
        ).context("Failed to get device count")?;

        Ok(count)
    }

    fn version(&self) -> Result<u64> {
        let conn = self.conn.lock().map_err(|e| anyhow::anyhow!("Mutex poisoned: {}", e))?;
        let version: String = conn.query_row(
            &*obfstr!("SELECT value FROM db_metadata WHERE key = 'version'"),
            [],
            |row| row.get(0),
        ).context("Failed to get database version")?;

        version.parse::<u64>().context("Invalid version format in db_metadata")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Create a test database with sample device entries.
    fn create_test_db() -> DeviceDatabaseImpl {
        let db = DeviceDatabaseImpl::open_in_memory()
            .expect("Failed to create in-memory test database");

        // Insert sample devices
        let devices = vec![
            sample_samsung_s23(),
            sample_pixel_8(),
            sample_xiaomi_14(),
            sample_samsung_a54(),
            sample_oneplus_12(),
        ];

        for device in &devices {
            db.insert_device(device).expect("Failed to insert test device");
        }

        db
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
            sensors_json: r#"[{"type":1,"vendor":"STM","name":"LSM6DSO Accelerometer"}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":200}]"#.to_string(),
            fonts_json: r#"["Roboto","NotoSansCJK"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36".to_string(),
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
            ua_template: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36".to_string(),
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
            ua_template: "Mozilla/5.0 (Linux; Android 14; 2311DRK48C) AppleWebKit/537.36".to_string(),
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

    fn sample_samsung_a54() -> DeviceEntry {
        DeviceEntry {
            id: 0,
            brand: "Samsung".to_string(),
            model: "SM-A546B".to_string(),
            manufacturer: "samsung".to_string(),
            product: "a54x".to_string(),
            device: "a54x".to_string(),
            hardware: "exynos".to_string(),
            board: "s5e8835".to_string(),
            build_id: "TP1A.220624.014".to_string(),
            fingerprint: "samsung/a54x/a54x:13/TP1A.220624.014/A546BXXU5BWL1:user/release-keys".to_string(),
            version_release: "13".to_string(),
            sdk_int: 33,
            security_patch: "2023-12-01".to_string(),
            incremental: "A546BXXU5BWL1".to_string(),
            tac_codes: "35236013".to_string(),
            wifi_oui: "E8:50:8B".to_string(),
            bt_oui: "E8:50:8B".to_string(),
            screen_width: 1080,
            screen_height: 2340,
            density_dpi: 420,
            refresh_rate: 120.0,
            gpu_vendor: "ARM".to_string(),
            gpu_renderer: "Mali-G68 MC4".to_string(),
            sensors_json: r#"[{"type":1,"vendor":"STM","name":"LSM6DSO Accelerometer"}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":50}]"#.to_string(),
            fonts_json: r#"["Roboto","NotoSansCJK"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 13; SM-A546B) AppleWebKit/537.36".to_string(),
            year: 2023,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Exynos 1380".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 2400,
            ram_mb: 8192,
            storage_gb: 128,
            bootloader: "A546BXXU5BWL1".to_string(),
            radio: "A546BXXU5BWL1".to_string(),
        }
    }

    fn sample_oneplus_12() -> DeviceEntry {
        DeviceEntry {
            id: 0,
            brand: "OnePlus".to_string(),
            model: "CPH2583".to_string(),
            manufacturer: "OnePlus".to_string(),
            product: "aston".to_string(),
            device: "OP5913L1".to_string(),
            hardware: "qcom".to_string(),
            board: "pineapple".to_string(),
            build_id: "UKQ1.231003.002".to_string(),
            fingerprint: "OnePlus/CPH2583/OP5913L1:14/UKQ1.231003.002/T.18e3698_1-6:user/release-keys".to_string(),
            version_release: "14".to_string(),
            sdk_int: 34,
            security_patch: "2024-03-05".to_string(),
            incremental: "T.18e3698_1-6".to_string(),
            tac_codes: "86747604".to_string(),
            wifi_oui: "A0:36:BC".to_string(),
            bt_oui: "A0:36:BC".to_string(),
            screen_width: 1440,
            screen_height: 3168,
            density_dpi: 560,
            refresh_rate: 120.0,
            gpu_vendor: "Qualcomm".to_string(),
            gpu_renderer: "Adreno (TM) 750".to_string(),
            sensors_json: r#"[{"type":1,"vendor":"QTI","name":"sns_accel"}]"#.to_string(),
            cameras_json: r#"[{"id":"0","facing":"back","megapixels":50}]"#.to_string(),
            fonts_json: r#"["Roboto","NotoSans"]"#.to_string(),
            ua_template: "Mozilla/5.0 (Linux; Android 14; CPH2583) AppleWebKit/537.36".to_string(),
            year: 2024,
            build_type: "user".to_string(),
            tags: "release-keys".to_string(),
            cpu_model: "Snapdragon 8 Gen 3".to_string(),
            cpu_cores: 8,
            cpu_freq_mhz: 3300,
            ram_mb: 16384,
            storage_gb: 256,
            bootloader: "unknown".to_string(),
            radio: "".to_string(),
        }
    }

    #[test]
    fn test_open_in_memory() {
        let db = DeviceDatabaseImpl::open_in_memory();
        assert!(db.is_ok());
    }

    #[test]
    fn test_insert_and_count() {
        let db = create_test_db();
        let count = db.count().unwrap();
        assert_eq!(count, 5);
    }

    #[test]
    fn test_version() {
        let db = create_test_db();
        let version = db.version().unwrap();
        assert_eq!(version, 1);
    }

    #[test]
    fn test_model_exists() {
        let db = create_test_db();
        assert!(db.model_exists("Samsung", "SM-S918B").unwrap());
        assert!(db.model_exists("Google", "Pixel 8 Pro").unwrap());
        assert!(!db.model_exists("Samsung", "SM-S999Z").unwrap());
        assert!(!db.model_exists("Apple", "iPhone 15").unwrap());
    }

    #[test]
    fn test_random_device() {
        let db = create_test_db();

        // Random from all
        let entry = db.random_device(None).unwrap();
        assert!(!entry.brand.is_empty());
        assert!(!entry.model.is_empty());

        // Random from specific brand
        let entry = db.random_device(Some("Samsung")).unwrap();
        assert_eq!(entry.brand, "Samsung");

        // Non-existent brand should fail
        let result = db.random_device(Some("Apple"));
        assert!(result.is_err());
    }

    #[test]
    fn test_query_matching_by_brand() {
        let db = create_test_db();

        let query = DeviceQuery {
            brand: Some("Samsung".to_string()),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        assert_eq!(results.len(), 2); // S23 Ultra + A54
        for entry in &results {
            assert_eq!(entry.brand, "Samsung");
        }
    }

    #[test]
    fn test_query_matching_by_sdk() {
        let db = create_test_db();

        let query = DeviceQuery {
            min_sdk: Some(34),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        // S23 Ultra (34), Pixel 8 (34), Xiaomi 14 (34), OnePlus 12 (34)
        assert_eq!(results.len(), 4);
        for entry in &results {
            assert!(entry.sdk_int >= 34);
        }
    }

    #[test]
    fn test_query_matching_by_year_range() {
        let db = create_test_db();

        let query = DeviceQuery {
            min_year: Some(2024),
            max_year: Some(2024),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        // Xiaomi 14 (2024), OnePlus 12 (2024)
        assert_eq!(results.len(), 2);
        for entry in &results {
            assert_eq!(entry.year, 2024);
        }
    }

    #[test]
    fn test_query_matching_combined_constraints() {
        let db = create_test_db();

        let query = DeviceQuery {
            brand: Some("Samsung".to_string()),
            min_sdk: Some(34),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        // Only S23 Ultra (Samsung + SDK 34)
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].model, "SM-S918B");
    }

    #[test]
    fn test_query_matching_no_results() {
        let db = create_test_db();

        let query = DeviceQuery {
            brand: Some("Apple".to_string()),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        assert!(results.is_empty());
    }

    #[test]
    fn test_query_matching_with_limit() {
        let db = create_test_db();

        let query = DeviceQuery {
            limit: Some(2),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        assert_eq!(results.len(), 2);
    }

    #[test]
    fn test_find_by_model_fts5() {
        let db = create_test_db();

        // Search for "Samsung"
        let results = db.find_by_model("Samsung").unwrap();
        assert_eq!(results.len(), 2);
        for entry in &results {
            assert_eq!(entry.brand, "Samsung");
        }

        // Search for "Pixel"
        let results = db.find_by_model("Pixel").unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].model, "Pixel 8 Pro");

        // Search for "Xiaomi"
        let results = db.find_by_model("Xiaomi").unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].brand, "Xiaomi");
    }

    #[test]
    fn test_find_by_model_no_results() {
        let db = create_test_db();

        let results = db.find_by_model("Huawei").unwrap();
        assert!(results.is_empty());
    }

    #[test]
    fn test_device_entry_fields_integrity() {
        let db = create_test_db();

        let query = DeviceQuery {
            brand: Some("Samsung".to_string()),
            model: Some("SM-S918B".to_string()),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        assert_eq!(results.len(), 1);

        let entry = &results[0];
        assert_eq!(entry.brand, "Samsung");
        assert_eq!(entry.model, "SM-S918B");
        assert_eq!(entry.manufacturer, "samsung");
        assert_eq!(entry.product, "dm3q");
        assert_eq!(entry.device, "dm3q");
        assert_eq!(entry.hardware, "qcom");
        assert_eq!(entry.board, "kalama");
        assert_eq!(entry.sdk_int, 34);
        assert_eq!(entry.version_release, "14");
        assert_eq!(entry.screen_width, 1440);
        assert_eq!(entry.screen_height, 3088);
        assert_eq!(entry.density_dpi, 560);
        assert_eq!(entry.refresh_rate, 120.0);
        assert_eq!(entry.gpu_vendor, "Qualcomm");
        assert_eq!(entry.gpu_renderer, "Adreno (TM) 740");
        assert_eq!(entry.year, 2023);
        assert_eq!(entry.cpu_model, "Snapdragon 8 Gen 2");
        assert_eq!(entry.cpu_cores, 8);
        assert!(entry.fingerprint.contains("samsung/dm3q/dm3q:14"));
        assert!(entry.tac_codes.contains("35397012"));
    }

    #[test]
    fn test_open_file_database() {
        let tmp = tempfile::NamedTempFile::new().unwrap();
        let path = tmp.path().to_str().unwrap();

        // Open and insert
        {
            let db = DeviceDatabaseImpl::open(path).unwrap();
            db.insert_device(&sample_samsung_s23()).unwrap();
            assert_eq!(db.count().unwrap(), 1);
        }

        // Reopen and verify persistence
        {
            let db = DeviceDatabaseImpl::open(path).unwrap();
            assert_eq!(db.count().unwrap(), 1);
            assert!(db.model_exists("Samsung", "SM-S918B").unwrap());
        }
    }

    #[test]
    fn test_query_matching_by_model_partial() {
        let db = create_test_db();

        let query = DeviceQuery {
            model: Some("SM-".to_string()),
            ..Default::default()
        };
        let results = db.query_matching(&query).unwrap();
        // SM-S918B and SM-A546B
        assert_eq!(results.len(), 2);
    }
}
