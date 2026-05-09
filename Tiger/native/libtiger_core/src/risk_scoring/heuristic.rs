//! Built-in heuristic scorer — fallback when WASM plugin is unavailable.
//!
//! Scores a target app's fingerprinting aggressiveness based on static APK
//! analysis signals. The total score is always clamped to [0, 100].

use super::types::{ApkAnalysis, ObfuscationLevel, RiskScore};

/// Known sensitive API categories that indicate device fingerprinting.
///
/// Each unique category detected contributes points to the API score.
const SENSITIVE_API_CATEGORIES: &[&str] = &[
    "TelephonyManager",
    "Build.",
    "Settings.Secure",
    "WifiInfo",
    "SensorManager",
    "PackageManager.getInstalledPackages",
];

/// Known fingerprinting SDK identifiers.
///
/// Each detected SDK contributes points to the SDK score.
const KNOWN_FINGERPRINTING_SDKS: &[&str] = &[
    "appsflyer",
    "adjust",
    "firebase_analytics",
    "tongdun",
    "shumei",
];

/// Built-in heuristic scorer that evaluates APK fingerprinting risk
/// without requiring a WASM plugin.
///
/// Scoring breakdown:
/// - API score: max 40 points (sensitive API call categories)
/// - SDK score: max 30 points (known fingerprinting SDKs)
/// - Permission score: max 15 points (based on permission count)
/// - Native score: max 15 points (native libs, root detection, SSL pinning)
pub struct BuiltinHeuristicScorer;

impl BuiltinHeuristicScorer {
    /// Creates a new scorer instance.
    pub fn new() -> Self {
        Self
    }

    /// Scores the given APK analysis and returns a bounded `RiskScore`.
    ///
    /// The total score is always in [0, 100], with each sub-score capped
    /// at its respective maximum.
    pub fn score(&self, analysis: &ApkAnalysis) -> RiskScore {
        let api_score = self.compute_api_score(analysis);
        let sdk_score = self.compute_sdk_score(analysis);
        let permission_score = self.compute_permission_score(analysis);
        let native_score = self.compute_native_score(analysis);

        // Sum sub-scores and clamp total to [0, 100]
        let raw_total = api_score + sdk_score + permission_score + native_score;
        let total = raw_total.min(100);

        RiskScore {
            total,
            api_score,
            sdk_score,
            permission_score,
            native_score,
        }
    }

    /// Computes the API score (max 40 points).
    ///
    /// Counts how many distinct sensitive API categories are referenced
    /// in the APK's DEX bytecode. Each unique category match adds points,
    /// distributed evenly across the 6 known categories.
    ///
    /// Points per category: floor(40 / 6) = 6, with remainder distributed
    /// to first categories. Simplified: each category = ~7 points, capped at 40.
    fn compute_api_score(&self, analysis: &ApkAnalysis) -> u32 {
        if analysis.sensitive_api_calls.is_empty() {
            return 0;
        }

        // Count unique category matches
        let mut matched_categories = 0u32;
        for category in SENSITIVE_API_CATEGORIES {
            let has_match = analysis
                .sensitive_api_calls
                .iter()
                .any(|call| call.contains(category));
            if has_match {
                matched_categories += 1;
            }
        }

        // Each matched category contributes ~7 points (40 / 6 ≈ 6.67)
        // We use 7 points per category, capped at 40
        let score = matched_categories * 7;
        score.min(40)
    }

    /// Computes the SDK score (max 30 points).
    ///
    /// Checks for known fingerprinting SDKs in the APK's detected SDK list.
    /// Each detected SDK adds 6 points (30 / 5 = 6).
    fn compute_sdk_score(&self, analysis: &ApkAnalysis) -> u32 {
        if analysis.sdk_fingerprints.is_empty() {
            return 0;
        }

        let mut matched_sdks = 0u32;
        for known_sdk in KNOWN_FINGERPRINTING_SDKS {
            let has_match = analysis
                .sdk_fingerprints
                .iter()
                .any(|sdk| sdk.to_lowercase().contains(known_sdk));
            if has_match {
                matched_sdks += 1;
            }
        }

        // Each matched SDK contributes 6 points (30 / 5 = 6)
        let score = matched_sdks * 6;
        score.min(30)
    }

    /// Computes the permission score (max 15 points).
    ///
    /// Apps with more permissions tend to be more aggressive in data collection.
    /// Scoring is progressive:
    /// - 0–5 permissions: 0 points (normal app)
    /// - 6–10 permissions: 1 point per permission above 5
    /// - 11–20 permissions: 5 + 1 point per permission above 10
    /// - 21+ permissions: capped at 15
    fn compute_permission_score(&self, analysis: &ApkAnalysis) -> u32 {
        let count = analysis.permission_count;
        let score = if count <= 5 {
            0
        } else if count <= 10 {
            count - 5
        } else if count <= 20 {
            5 + (count - 10)
        } else {
            15
        };
        score.min(15)
    }

    /// Computes the native score (max 15 points).
    ///
    /// Evaluates native library presence, root detection, and SSL pinning
    /// as indicators of sophisticated fingerprinting/anti-analysis:
    /// - Native libraries present: 5 points
    /// - Root/su detection: 4 points
    /// - SSL certificate pinning: 3 points
    /// - Heavy obfuscation: 3 points
    fn compute_native_score(&self, analysis: &ApkAnalysis) -> u32 {
        let mut score = 0u32;

        // Native libraries present (indicates native fingerprinting capability)
        if !analysis.native_libraries.is_empty() {
            score += 5;
        }

        // Root detection (indicates anti-analysis posture)
        if analysis.has_root_detection {
            score += 4;
        }

        // SSL pinning (indicates traffic protection / anti-MITM)
        if analysis.has_ssl_pinning {
            score += 3;
        }

        // Heavy obfuscation (indicates code protection investment)
        match analysis.obfuscation_level {
            ObfuscationLevel::Heavy => score += 3,
            ObfuscationLevel::Light => score += 1,
            ObfuscationLevel::None => {}
        }

        score.min(15)
    }
}

impl Default for BuiltinHeuristicScorer {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::risk_scoring::types::SpoofingLevel;

    fn make_scorer() -> BuiltinHeuristicScorer {
        BuiltinHeuristicScorer::new()
    }

    // --- Score boundedness tests ---

    #[test]
    fn empty_analysis_produces_zero_score() {
        let scorer = make_scorer();
        let analysis = ApkAnalysis::empty();
        let result = scorer.score(&analysis);

        assert_eq!(result.total, 0);
        assert_eq!(result.api_score, 0);
        assert_eq!(result.sdk_score, 0);
        assert_eq!(result.permission_score, 0);
        assert_eq!(result.native_score, 0);
    }

    #[test]
    fn maximum_inputs_produce_score_capped_at_100() {
        let scorer = make_scorer();
        let analysis = ApkAnalysis {
            sensitive_api_calls: vec![
                "TelephonyManager.getDeviceId".to_string(),
                "Build.SERIAL".to_string(),
                "Settings.Secure.getString".to_string(),
                "WifiInfo.getMacAddress".to_string(),
                "SensorManager.getSensorList".to_string(),
                "PackageManager.getInstalledPackages".to_string(),
            ],
            sdk_fingerprints: vec![
                "com.appsflyer.sdk".to_string(),
                "com.adjust.sdk".to_string(),
                "com.google.firebase_analytics".to_string(),
                "cn.tongdun.mobrisk".to_string(),
                "com.ishumei.shumei".to_string(),
            ],
            permission_count: 50,
            native_libraries: vec![
                "libfraud.so".to_string(),
                "libsec.so".to_string(),
            ],
            obfuscation_level: ObfuscationLevel::Heavy,
            has_root_detection: true,
            has_ssl_pinning: true,
            dex_method_count: 100_000,
        };

        let result = scorer.score(&analysis);

        assert!(result.total <= 100, "Total score {} exceeds 100", result.total);
        assert!(result.api_score <= 40, "API score {} exceeds 40", result.api_score);
        assert!(result.sdk_score <= 30, "SDK score {} exceeds 30", result.sdk_score);
        assert!(result.permission_score <= 15, "Permission score {} exceeds 15", result.permission_score);
        assert!(result.native_score <= 15, "Native score {} exceeds 15", result.native_score);
    }

    #[test]
    fn score_always_in_valid_range() {
        let scorer = make_scorer();

        // Test with various combinations
        let test_cases = vec![
            ApkAnalysis::empty(),
            ApkAnalysis {
                sensitive_api_calls: vec!["TelephonyManager.getDeviceId".to_string()],
                sdk_fingerprints: vec![],
                permission_count: 3,
                native_libraries: vec![],
                obfuscation_level: ObfuscationLevel::None,
                has_root_detection: false,
                has_ssl_pinning: false,
                dex_method_count: 5000,
            },
            ApkAnalysis {
                sensitive_api_calls: vec![
                    "TelephonyManager.getDeviceId".to_string(),
                    "Build.SERIAL".to_string(),
                    "Settings.Secure.getString".to_string(),
                ],
                sdk_fingerprints: vec!["appsflyer".to_string(), "adjust".to_string()],
                permission_count: 15,
                native_libraries: vec!["libsec.so".to_string()],
                obfuscation_level: ObfuscationLevel::Light,
                has_root_detection: true,
                has_ssl_pinning: false,
                dex_method_count: 30_000,
            },
        ];

        for analysis in test_cases {
            let result = scorer.score(&analysis);
            assert!(result.total <= 100, "Total {} > 100", result.total);
            assert!(result.api_score <= 40);
            assert!(result.sdk_score <= 30);
            assert!(result.permission_score <= 15);
            assert!(result.native_score <= 15);
        }
    }

    // --- SpoofingLevel mapping tests ---

    #[test]
    fn spoofing_level_boundary_0() {
        assert_eq!(SpoofingLevel::from_score(0), SpoofingLevel::Minimal);
    }

    #[test]
    fn spoofing_level_boundary_25() {
        assert_eq!(SpoofingLevel::from_score(25), SpoofingLevel::Minimal);
    }

    #[test]
    fn spoofing_level_boundary_26() {
        assert_eq!(SpoofingLevel::from_score(26), SpoofingLevel::Moderate);
    }

    #[test]
    fn spoofing_level_boundary_50() {
        assert_eq!(SpoofingLevel::from_score(50), SpoofingLevel::Moderate);
    }

    #[test]
    fn spoofing_level_boundary_51() {
        assert_eq!(SpoofingLevel::from_score(51), SpoofingLevel::Aggressive);
    }

    #[test]
    fn spoofing_level_boundary_75() {
        assert_eq!(SpoofingLevel::from_score(75), SpoofingLevel::Aggressive);
    }

    #[test]
    fn spoofing_level_boundary_76() {
        assert_eq!(SpoofingLevel::from_score(76), SpoofingLevel::Maximum);
    }

    #[test]
    fn spoofing_level_boundary_100() {
        assert_eq!(SpoofingLevel::from_score(100), SpoofingLevel::Maximum);
    }

    #[test]
    fn spoofing_level_above_100_is_maximum() {
        // Scores above 100 should still map to Maximum
        assert_eq!(SpoofingLevel::from_score(101), SpoofingLevel::Maximum);
        assert_eq!(SpoofingLevel::from_score(255), SpoofingLevel::Maximum);
    }

    // --- Sub-score computation tests ---

    #[test]
    fn api_score_counts_unique_categories() {
        let scorer = make_scorer();

        // Two calls in the same category should only count once
        let analysis = ApkAnalysis {
            sensitive_api_calls: vec![
                "TelephonyManager.getDeviceId".to_string(),
                "TelephonyManager.getSubscriberId".to_string(), // same category
            ],
            ..ApkAnalysis::empty()
        };
        let result = scorer.score(&analysis);
        assert_eq!(result.api_score, 7); // 1 category × 7 points

        // Two different categories
        let analysis2 = ApkAnalysis {
            sensitive_api_calls: vec![
                "TelephonyManager.getDeviceId".to_string(),
                "Build.SERIAL".to_string(),
            ],
            ..ApkAnalysis::empty()
        };
        let result2 = scorer.score(&analysis2);
        assert_eq!(result2.api_score, 14); // 2 categories × 7 points
    }

    #[test]
    fn sdk_score_counts_unique_sdks() {
        let scorer = make_scorer();

        let analysis = ApkAnalysis {
            sdk_fingerprints: vec![
                "com.appsflyer.AppsFlyerLib".to_string(),
                "com.adjust.sdk.Adjust".to_string(),
            ],
            ..ApkAnalysis::empty()
        };
        let result = scorer.score(&analysis);
        assert_eq!(result.sdk_score, 12); // 2 SDKs × 6 points
    }

    #[test]
    fn permission_score_progressive() {
        let scorer = make_scorer();

        // 5 permissions → 0 points
        let a1 = ApkAnalysis { permission_count: 5, ..ApkAnalysis::empty() };
        assert_eq!(scorer.score(&a1).permission_score, 0);

        // 8 permissions → 3 points
        let a2 = ApkAnalysis { permission_count: 8, ..ApkAnalysis::empty() };
        assert_eq!(scorer.score(&a2).permission_score, 3);

        // 15 permissions → 5 + 5 = 10 points
        let a3 = ApkAnalysis { permission_count: 15, ..ApkAnalysis::empty() };
        assert_eq!(scorer.score(&a3).permission_score, 10);

        // 25 permissions → capped at 15
        let a4 = ApkAnalysis { permission_count: 25, ..ApkAnalysis::empty() };
        assert_eq!(scorer.score(&a4).permission_score, 15);
    }

    #[test]
    fn native_score_components() {
        let scorer = make_scorer();

        // Only native libs
        let a1 = ApkAnalysis {
            native_libraries: vec!["libfoo.so".to_string()],
            ..ApkAnalysis::empty()
        };
        assert_eq!(scorer.score(&a1).native_score, 5);

        // Native libs + root detection + SSL pinning + heavy obfuscation
        let a2 = ApkAnalysis {
            native_libraries: vec!["libfoo.so".to_string()],
            has_root_detection: true,
            has_ssl_pinning: true,
            obfuscation_level: ObfuscationLevel::Heavy,
            ..ApkAnalysis::empty()
        };
        // 5 + 4 + 3 + 3 = 15 (exactly at cap)
        assert_eq!(scorer.score(&a2).native_score, 15);
    }
}
