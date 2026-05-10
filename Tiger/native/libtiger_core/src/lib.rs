//! # libtiger_core
//!
//! Core native library for Tiger Device Spoofer.
//!
//! This crate provides:
//! - **Fingerprint Generation**: Correlated device identity generation from a 10K+ real device database
//! - **Cryptography**: AES-256-GCM, SM4-GCM (国密), HMAC, Argon2id KDF, Ed25519 verification
//! - **Plugin Engine**: Wasmtime-based WASM plugin runtime with sandbox isolation
//! - **AI Validation**: ONNX Runtime inference for fingerprint "naturalness" scoring
//! - **Device Database**: SQLite-backed device fingerprint database with FTS5 search
//! - **NMEA Generation**: GPS/GLONASS NMEA sentence generation with valid checksums
//! - **Cloud Sync**: E2E encrypted profile synchronization protocol

pub mod jni_bridge;
pub mod fingerprint;
pub mod crypto;
pub mod plugin;
pub mod ai;
pub mod device_db;
pub mod nmea;
pub mod cloud;
pub mod random_data;
pub mod security;
pub mod risk_scoring;
pub mod canvas_noise;

/// Re-export core traits for convenient access
pub use fingerprint::FingerprintGenerator;
pub use crypto::CryptoEngine;
pub use plugin::PluginEngine;
pub use ai::AiValidator;
pub use device_db::DeviceDatabase;
pub use nmea::NmeaGenerator;
pub use risk_scoring::{ApkAnalysis, BuiltinHeuristicScorer, RiskScore, RiskScoringEngine, SpoofingLevel};

/// Re-export string encryption macro and SecureString
pub use tiger_obfstr::obfstr;
pub use tiger_secure_string::SecureString;
