//! Profile data structures accessible from WASM plugins.
//!
//! These types represent the device Profile that plugins can read via
//! `tiger_get_profile()` and related host functions. The data is serialized
//! as JSON by the host and deserialized by the plugin.
//!
//! Since this is a `#![no_std]` crate, we provide simple byte-level access
//! rather than full JSON parsing. Plugin authors who need structured access
//! can use a no_std JSON parser (e.g., `serde-json-core`).

/// Represents a field value returned from the Tiger runtime.
///
/// Profile fields are returned as raw bytes. The interpretation depends
/// on the field type (string, integer, boolean, etc.).
#[derive(Clone, Copy)]
pub struct FieldValue {
    /// Raw bytes of the field value.
    pub data: [u8; 1024],
    /// Actual length of valid data in `data`.
    pub len: u32,
}

impl FieldValue {
    /// Create an empty FieldValue.
    pub const fn empty() -> Self {
        Self {
            data: [0u8; 1024],
            len: 0,
        }
    }

    /// Get the valid data slice.
    pub fn as_bytes(&self) -> &[u8] {
        &self.data[..self.len as usize]
    }

    /// Check if this field value is empty (not found or zero-length).
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    /// Try to interpret the value as a UTF-8 string slice.
    ///
    /// Returns `None` if the data is not valid UTF-8.
    pub fn as_str(&self) -> Option<&str> {
        core::str::from_utf8(self.as_bytes()).ok()
    }

    /// Try to interpret the value as a u32 (decimal ASCII).
    pub fn as_u32(&self) -> Option<u32> {
        let s = self.as_str()?;
        let mut result: u32 = 0;
        let bytes = s.as_bytes();
        let mut i = 0;
        while i < bytes.len() {
            let digit = bytes[i].wrapping_sub(b'0');
            if digit > 9 {
                return None;
            }
            result = result.checked_mul(10)?.checked_add(digit as u32)?;
            i += 1;
        }
        Some(result)
    }

    /// Try to interpret the value as a boolean ("true" / "false").
    pub fn as_bool(&self) -> Option<bool> {
        match self.as_str()? {
            "true" | "1" => Some(true),
            "false" | "0" => Some(false),
            _ => None,
        }
    }
}

/// Well-known profile field names.
///
/// Use these constants with `tiger_get_profile()` to access specific fields.
pub mod fields {
    // =========================================================================
    // Build.* fields
    // =========================================================================

    /// `android.os.Build.BRAND` — Device brand (e.g., "samsung", "xiaomi")
    pub const BUILD_BRAND: &[u8] = b"build.brand";

    /// `android.os.Build.MODEL` — Device model (e.g., "SM-G998B")
    pub const BUILD_MODEL: &[u8] = b"build.model";

    /// `android.os.Build.MANUFACTURER` — Manufacturer name
    pub const BUILD_MANUFACTURER: &[u8] = b"build.manufacturer";

    /// `android.os.Build.PRODUCT` — Product name
    pub const BUILD_PRODUCT: &[u8] = b"build.product";

    /// `android.os.Build.DEVICE` — Device codename
    pub const BUILD_DEVICE: &[u8] = b"build.device";

    /// `android.os.Build.HARDWARE` — Hardware name
    pub const BUILD_HARDWARE: &[u8] = b"build.hardware";

    /// `android.os.Build.BOARD` — Board name
    pub const BUILD_BOARD: &[u8] = b"build.board";

    /// `android.os.Build.DISPLAY` — Display string
    pub const BUILD_DISPLAY: &[u8] = b"build.display";

    /// `android.os.Build.FINGERPRINT` — Full build fingerprint
    pub const BUILD_FINGERPRINT: &[u8] = b"build.fingerprint";

    /// `android.os.Build.SERIAL` — Device serial number
    pub const BUILD_SERIAL: &[u8] = b"build.serial";

    /// `android.os.Build.HOST` — Build host
    pub const BUILD_HOST: &[u8] = b"build.host";

    /// `android.os.Build.ID` — Build ID
    pub const BUILD_ID: &[u8] = b"build.id";

    /// `android.os.Build.TAGS` — Build tags (e.g., "release-keys")
    pub const BUILD_TAGS: &[u8] = b"build.tags";

    /// `android.os.Build.TYPE` — Build type (e.g., "user")
    pub const BUILD_TYPE: &[u8] = b"build.type";

    /// `android.os.Build.BOOTLOADER` — Bootloader version
    pub const BUILD_BOOTLOADER: &[u8] = b"build.bootloader";

    /// `android.os.Build.RADIO` — Radio firmware version
    pub const BUILD_RADIO: &[u8] = b"build.radio";

    /// `android.os.Build.VERSION.SDK_INT` — SDK version integer
    pub const VERSION_SDK_INT: &[u8] = b"version.sdk_int";

    /// `android.os.Build.VERSION.RELEASE` — Android version string (e.g., "14")
    pub const VERSION_RELEASE: &[u8] = b"version.release";

    /// `android.os.Build.VERSION.SECURITY_PATCH` — Security patch date
    pub const VERSION_SECURITY_PATCH: &[u8] = b"version.security_patch";

    /// `android.os.Build.VERSION.INCREMENTAL` — Incremental build number
    pub const VERSION_INCREMENTAL: &[u8] = b"version.incremental";

    // =========================================================================
    // Device identifiers
    // =========================================================================

    /// IMEI (International Mobile Equipment Identity)
    pub const IMEI: &[u8] = b"device.imei";

    /// IMEI for slot 2 (dual-SIM)
    pub const IMEI_SLOT2: &[u8] = b"device.imei_slot2";

    /// MEID (Mobile Equipment Identifier, CDMA)
    pub const MEID: &[u8] = b"device.meid";

    /// Android ID (Settings.Secure.ANDROID_ID)
    pub const ANDROID_ID: &[u8] = b"device.android_id";

    /// WiFi MAC address
    pub const MAC_WIFI: &[u8] = b"device.mac_wifi";

    /// Bluetooth MAC address
    pub const MAC_BLUETOOTH: &[u8] = b"device.mac_bluetooth";

    /// Google Services Framework ID
    pub const GSF_ID: &[u8] = b"device.gsf_id";

    /// Widevine DRM device unique ID
    pub const DRM_ID: &[u8] = b"device.drm_id";

    // =========================================================================
    // SIM / Carrier fields
    // =========================================================================

    /// SIM operator (MCC+MNC, e.g., "46000")
    pub const SIM_OPERATOR: &[u8] = b"sim.operator";

    /// SIM operator name (e.g., "中国移动")
    pub const SIM_OPERATOR_NAME: &[u8] = b"sim.operator_name";

    /// SIM country ISO (e.g., "cn")
    pub const SIM_COUNTRY_ISO: &[u8] = b"sim.country_iso";

    /// SIM serial number (ICCID)
    pub const SIM_SERIAL: &[u8] = b"sim.serial";

    /// Subscriber ID (IMSI)
    pub const SIM_SUBSCRIBER_ID: &[u8] = b"sim.subscriber_id";

    /// Phone number (line 1)
    pub const SIM_PHONE_NUMBER: &[u8] = b"sim.phone_number";

    /// Network operator (MCC+MNC)
    pub const NETWORK_OPERATOR: &[u8] = b"sim.network_operator";

    /// Network operator name
    pub const NETWORK_OPERATOR_NAME: &[u8] = b"sim.network_operator_name";

    /// Network type (e.g., "LTE", "NR")
    pub const NETWORK_TYPE: &[u8] = b"sim.network_type";

    // =========================================================================
    // Display fields
    // =========================================================================

    /// Screen width in pixels
    pub const DISPLAY_WIDTH: &[u8] = b"display.width";

    /// Screen height in pixels
    pub const DISPLAY_HEIGHT: &[u8] = b"display.height";

    /// Screen density DPI
    pub const DISPLAY_DENSITY_DPI: &[u8] = b"display.density_dpi";

    /// Screen refresh rate (Hz)
    pub const DISPLAY_REFRESH_RATE: &[u8] = b"display.refresh_rate";

    // =========================================================================
    // Location fields
    // =========================================================================

    /// Latitude (decimal degrees as string)
    pub const LOCATION_LAT: &[u8] = b"location.latitude";

    /// Longitude (decimal degrees as string)
    pub const LOCATION_LNG: &[u8] = b"location.longitude";

    /// Altitude (meters as string)
    pub const LOCATION_ALT: &[u8] = b"location.altitude";

    // =========================================================================
    // Hardware fields
    // =========================================================================

    /// CPU model/name
    pub const CPU_MODEL: &[u8] = b"hardware.cpu_model";

    /// CPU core count
    pub const CPU_CORES: &[u8] = b"hardware.cpu_cores";

    /// Total RAM in bytes (as string)
    pub const RAM_TOTAL: &[u8] = b"hardware.ram_total";

    /// Total storage in bytes (as string)
    pub const STORAGE_TOTAL: &[u8] = b"hardware.storage_total";

    /// Battery capacity (mAh as string)
    pub const BATTERY_CAPACITY: &[u8] = b"hardware.battery_capacity";

    /// GPU renderer string
    pub const GPU_RENDERER: &[u8] = b"hardware.gpu_renderer";

    /// GPU vendor string
    pub const GPU_VENDOR: &[u8] = b"hardware.gpu_vendor";
}

/// Device Profile — a structured view of the current spoofing configuration.
///
/// This struct provides a high-level interface for plugins that want to
/// access multiple profile fields at once. It's populated by calling
/// `tiger_get_profile()` for each field.
///
/// For simple single-field access, use `tiger_get_profile(field_name)` directly.
pub struct DeviceProfile {
    /// Build brand
    pub brand: FieldValue,
    /// Build model
    pub model: FieldValue,
    /// Build fingerprint
    pub fingerprint: FieldValue,
    /// IMEI
    pub imei: FieldValue,
    /// WiFi MAC
    pub mac_wifi: FieldValue,
    /// Android ID
    pub android_id: FieldValue,
    /// SDK version
    pub sdk_int: FieldValue,
}

impl DeviceProfile {
    /// Create an empty DeviceProfile (all fields unset).
    pub const fn empty() -> Self {
        Self {
            brand: FieldValue::empty(),
            model: FieldValue::empty(),
            fingerprint: FieldValue::empty(),
            imei: FieldValue::empty(),
            mac_wifi: FieldValue::empty(),
            android_id: FieldValue::empty(),
            sdk_int: FieldValue::empty(),
        }
    }

    /// Load the profile from the Tiger runtime by querying each field.
    ///
    /// This calls `tiger_get_profile()` for each well-known field.
    pub fn load() -> Self {
        let mut profile = Self::empty();

        if let Some(buf) = crate::tiger_get_profile(fields::BUILD_BRAND) {
            profile.brand.data = buf;
            // Note: actual length tracking requires the host to report it.
            // In practice, the host writes the length via out_len parameter.
        }
        if let Some(buf) = crate::tiger_get_profile(fields::BUILD_MODEL) {
            profile.model.data = buf;
        }
        if let Some(buf) = crate::tiger_get_profile(fields::BUILD_FINGERPRINT) {
            profile.fingerprint.data = buf;
        }
        if let Some(buf) = crate::tiger_get_profile(fields::IMEI) {
            profile.imei.data = buf;
        }
        if let Some(buf) = crate::tiger_get_profile(fields::MAC_WIFI) {
            profile.mac_wifi.data = buf;
        }
        if let Some(buf) = crate::tiger_get_profile(fields::ANDROID_ID) {
            profile.android_id.data = buf;
        }
        if let Some(buf) = crate::tiger_get_profile(fields::VERSION_SDK_INT) {
            profile.sdk_int.data = buf;
        }

        profile
    }
}
