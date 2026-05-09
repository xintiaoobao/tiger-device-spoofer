//! AI Validator module.
//!
//! Uses rule-based validation (with future ONNX Runtime support) to evaluate
//! the "naturalness" of generated device fingerprints. The validator scores
//! fingerprints 0–100 and identifies suspicious field combinations.
//!
//! Sub-modules:
//! - `validator`: Main `AiValidatorImpl` implementation
//! - `features`: Feature extraction from `CorrelatedFingerprint` to model input tensor
//! - `rules`: Rule-based consistency checks (SDK vs year, resolution vs model, etc.)

pub mod validator;
pub mod features;
pub mod rules;

use serde::{Deserialize, Serialize};
use crate::fingerprint::CorrelatedFingerprint;

// Re-export the concrete implementation for convenient access.
pub use validator::AiValidatorImpl;

/// Result of AI validation on a fingerprint.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ValidationResult {
    /// Naturalness score from 0 (clearly fake) to 100 (indistinguishable from real).
    pub score: u8,
    /// List of fields flagged as suspicious with explanations.
    pub suspicious_fields: Vec<SuspiciousField>,
}

/// A field flagged as suspicious by the AI validator.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SuspiciousField {
    /// The field name (e.g., "sdk_int", "screen_width").
    pub field: String,
    /// Human-readable explanation of why this field is suspicious.
    pub reason: String,
    /// Severity: 0.0 (minor) to 1.0 (critical).
    pub severity: f32,
}

/// Core trait for AI-based fingerprint validation.
///
/// Implementations evaluate whether a generated fingerprint looks "natural"
/// (i.e., indistinguishable from a real device) by checking:
/// 1. Statistical consistency (model-based scoring via ONNX)
/// 2. Rule-based checks (SDK version vs device year, resolution vs model, etc.)
/// 3. Cross-field correlation (sensor count, camera specs, GPU info)
pub trait AiValidator: Send + Sync {
    /// Validate a fingerprint and return a naturalness score + suspicious fields.
    ///
    /// Score interpretation:
    /// - 90–100: Excellent, virtually undetectable
    /// - 70–89: Good, passes most checks
    /// - 50–69: Fair, may trigger advanced detection
    /// - 0–49: Poor, likely to be flagged as fake
    fn validate(&self, fingerprint: &CorrelatedFingerprint) -> anyhow::Result<ValidationResult>;

    /// Check if the AI model is loaded and ready for inference.
    fn is_ready(&self) -> bool;

    /// Get the model version string.
    fn model_version(&self) -> &str;
}
