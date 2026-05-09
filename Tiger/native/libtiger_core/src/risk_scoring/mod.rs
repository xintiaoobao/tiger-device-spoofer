//! # Risk Scoring Engine
//!
//! Evaluates target app fingerprinting aggressiveness and recommends
//! proportional spoofing intensity.
//!
//! ## Architecture
//!
//! The scoring engine has two paths:
//! 1. **WASM plugin** (primary): Executes a user-updatable scoring algorithm
//!    in the Wasmtime sandbox. Allows scoring logic updates without app releases.
//! 2. **Built-in heuristic** (fallback): A deterministic scorer that evaluates
//!    sensitive API usage, SDK fingerprints, permissions, and native indicators.
//!
//! ## Scoring Breakdown
//!
//! | Category    | Max Points | Signal                                      |
//! |-------------|-----------|---------------------------------------------|
//! | API Score   | 40        | Sensitive API call categories in DEX         |
//! | SDK Score   | 30        | Known fingerprinting SDK presence            |
//! | Permission  | 15        | Total permission count (progressive)         |
//! | Native      | 15        | Native libs, root detection, SSL pinning     |
//! | **Total**   | **100**   | Clamped to [0, 100]                         |
//!
//! ## Spoofing Level Mapping
//!
//! | Score Range | Level      | Description                              |
//! |-------------|-----------|------------------------------------------|
//! | 0–25        | Minimal   | Device model only                        |
//! | 26–50       | Moderate  | Device + SIM + basic IDs                 |
//! | 51–75       | Aggressive| All identifiers + sensors                |
//! | 76–100      | Maximum   | All hooks + anti-detection + network     |

pub mod types;
pub mod heuristic;
pub mod engine;

// Re-export primary types for convenient access
pub use types::{ApkAnalysis, ObfuscationLevel, RiskScore, SpoofingLevel};
pub use heuristic::BuiltinHeuristicScorer;
pub use engine::RiskScoringEngine;
