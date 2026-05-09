//! Data types for the risk scoring engine.
//!
//! Defines the input (`ApkAnalysis`), output (`RiskScore`), and classification
//! (`SpoofingLevel`) types used by both the WASM-based scorer and the built-in
//! heuristic fallback.

use serde::{Deserialize, Serialize};

/// Level of code obfuscation detected in the target APK.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ObfuscationLevel {
    /// No obfuscation detected (readable class/method names).
    None,
    /// Light obfuscation (ProGuard-style renaming, basic control flow).
    Light,
    /// Heavy obfuscation (string encryption, reflection, native packing).
    Heavy,
}

/// Analysis results from scanning a target APK.
///
/// This struct captures all the signals used by the scoring engine to evaluate
/// how aggressively an app performs device fingerprinting.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApkAnalysis {
    /// Sensitive API calls found in DEX bytecode.
    /// Examples: "TelephonyManager", "Build.SERIAL", "Settings.Secure.ANDROID_ID",
    /// "WifiInfo.getMacAddress", "SensorManager", "PackageManager.getInstalledPackages"
    pub sensitive_api_calls: Vec<String>,

    /// Known fingerprinting SDK identifiers detected in the APK.
    /// Examples: "appsflyer", "adjust", "firebase_analytics", "tongdun", "shumei"
    pub sdk_fingerprints: Vec<String>,

    /// Total number of permissions declared in AndroidManifest.xml.
    pub permission_count: u32,

    /// Native library names found in lib/ directory.
    /// Examples: "libfraud.so", "libsec.so", "libdeviceid.so"
    pub native_libraries: Vec<String>,

    /// Detected obfuscation level of the APK's code.
    pub obfuscation_level: ObfuscationLevel,

    /// Whether the app includes root/su detection logic.
    pub has_root_detection: bool,

    /// Whether the app implements SSL certificate pinning.
    pub has_ssl_pinning: bool,

    /// Total method count across all DEX files.
    pub dex_method_count: u32,
}

impl ApkAnalysis {
    /// Creates an empty analysis (no signals detected).
    pub fn empty() -> Self {
        Self {
            sensitive_api_calls: Vec::new(),
            sdk_fingerprints: Vec::new(),
            permission_count: 0,
            native_libraries: Vec::new(),
            obfuscation_level: ObfuscationLevel::None,
            has_root_detection: false,
            has_ssl_pinning: false,
            dex_method_count: 0,
        }
    }
}

/// Breakdown of the computed risk score by category.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RiskScore {
    /// Overall risk score, clamped to [0, 100].
    pub total: u32,
    /// Score contribution from sensitive API usage (max 40).
    pub api_score: u32,
    /// Score contribution from known fingerprinting SDKs (max 30).
    pub sdk_score: u32,
    /// Score contribution from permission count (max 15).
    pub permission_score: u32,
    /// Score contribution from native libraries and security features (max 15).
    pub native_score: u32,
}

/// Recommended spoofing intensity level based on the risk score.
///
/// Maps a numeric score to a qualitative level that determines which
/// hook categories should be activated for the target app.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SpoofingLevel {
    /// Score 0–25: Device model only. App does minimal fingerprinting.
    Minimal,
    /// Score 26–50: Device + SIM + basic IDs. Moderate fingerprinting.
    Moderate,
    /// Score 51–75: All identifiers + sensors. Aggressive fingerprinting.
    Aggressive,
    /// Score 76–100: All hooks + anti-detection + network. Maximum fingerprinting.
    Maximum,
}

impl SpoofingLevel {
    /// Maps a risk score (0–100) to the corresponding spoofing level.
    ///
    /// # Ranges
    /// - 0–25  → `Minimal`
    /// - 26–50 → `Moderate`
    /// - 51–75 → `Aggressive`
    /// - 76–100 → `Maximum`
    ///
    /// Scores above 100 are treated as `Maximum`.
    pub fn from_score(score: u32) -> Self {
        match score {
            0..=25 => SpoofingLevel::Minimal,
            26..=50 => SpoofingLevel::Moderate,
            51..=75 => SpoofingLevel::Aggressive,
            _ => SpoofingLevel::Maximum,
        }
    }
}
