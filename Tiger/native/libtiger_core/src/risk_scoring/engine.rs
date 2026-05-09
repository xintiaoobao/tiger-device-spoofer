//! WASM-based Risk Scoring Engine.
//!
//! Provides a two-path scoring architecture:
//! 1. **WASM plugin** (primary): Executes a user-updatable scoring algorithm
//!    in the Wasmtime sandbox. Allows scoring logic updates without app releases.
//! 2. **Built-in heuristic** (fallback): Falls back to `BuiltinHeuristicScorer`
//!    when no WASM module is loaded or execution fails.
//!
//! ## Runtime Bonus
//!
//! When the eBPF monitor detects a target app making requests to known
//! fingerprinting endpoints, the engine applies a runtime bonus:
//! `bonus = min(endpoint_count * 10, 30)`, total capped at 100.
//!
//! ## Requirements
//! - 9.4: WASM plugin execution via Wasmtime sandbox
//! - 9.7: Fallback to built-in heuristic on WASM failure
//! - 9.8: Runtime bonus from eBPF endpoint detection

use anyhow::{Context, Result};
use wasmtime::{Engine, Module, Store};

use super::heuristic::BuiltinHeuristicScorer;
use super::types::{ApkAnalysis, RiskScore};

/// Error types specific to the WASM scoring engine.
#[derive(Debug, thiserror::Error)]
pub enum ScoringError {
    /// WASM module has no exported "memory".
    #[error("WASM module does not export 'memory'")]
    NoMemory,

    /// WASM module does not export the expected `score_app` function.
    #[error("WASM module does not export 'score_app' function")]
    NoScoreFunction,

    /// Failed to serialize ApkAnalysis to JSON for WASM input.
    #[error("Failed to serialize analysis: {0}")]
    SerializationError(#[from] serde_json::Error),

    /// WASM execution failed.
    #[error("WASM execution error: {0}")]
    WasmError(#[from] anyhow::Error),

    /// WASM memory write failed (input too large for allocated memory).
    #[error("Input data exceeds WASM memory capacity: need {needed} bytes, have {available}")]
    MemoryOverflow { needed: usize, available: usize },
}

/// WASM-based risk scoring engine with Wasmtime runtime.
///
/// Attempts to score apps using a loaded WASM scoring module. If no module
/// is loaded or execution fails, falls back to the built-in heuristic scorer.
///
/// # Thread Safety
///
/// The engine itself is `Send + Sync` (Wasmtime `Engine` and `Module` are both
/// thread-safe). Each scoring invocation creates its own `Store` and `Instance`,
/// so concurrent calls are safe.
pub struct RiskScoringEngine {
    /// Wasmtime engine instance (shared, thread-safe).
    wasm_engine: Engine,
    /// Optional compiled WASM scoring module.
    scoring_module: Option<Module>,
    /// Built-in heuristic scorer used as fallback.
    fallback_scorer: BuiltinHeuristicScorer,
}

impl RiskScoringEngine {
    /// Creates a new `RiskScoringEngine` with default Wasmtime configuration.
    ///
    /// The engine starts without a WASM module loaded, so all scoring will
    /// use the built-in heuristic until `load_scoring_module()` is called.
    ///
    /// # Errors
    ///
    /// Returns an error if the Wasmtime engine fails to initialize.
    pub fn new() -> Result<Self> {
        let mut config = wasmtime::Config::new();
        config.wasm_threads(false);
        config.wasm_simd(true);
        config.consume_fuel(true);

        let wasm_engine =
            Engine::new(&config).context("Failed to create Wasmtime engine for risk scoring")?;

        Ok(Self {
            wasm_engine,
            scoring_module: None,
            fallback_scorer: BuiltinHeuristicScorer::new(),
        })
    }

    /// Scores a target app's fingerprinting aggressiveness.
    ///
    /// Attempts WASM-based scoring first. If the WASM module is not loaded
    /// or execution fails, falls back to the built-in heuristic scorer.
    ///
    /// The returned `RiskScore` always has `total` in [0, 100].
    ///
    /// # Requirements
    /// - 9.4: WASM plugin execution
    /// - 9.7: Fallback to heuristic on failure
    pub fn score_app(&self, analysis: &ApkAnalysis) -> RiskScore {
        // Try WASM plugin first
        if let Some(ref module) = self.scoring_module {
            match self.execute_wasm_scorer(module, analysis) {
                Ok(score) => return score,
                Err(_e) => {
                    // WASM scorer failed, fall through to heuristic
                    // In production, this would log via encrypted diagnostics:
                    // log::warn!("WASM scorer failed, using fallback: {}", e);
                }
            }
        }

        // Fallback to built-in heuristic
        self.fallback_scorer.score(analysis)
    }

    /// Executes the WASM scoring module against the given analysis.
    ///
    /// Protocol:
    /// 1. Serialize `ApkAnalysis` to JSON bytes
    /// 2. Write JSON bytes to WASM linear memory at offset 0
    /// 3. Call exported `score_app(ptr: i32, len: i32) -> i32`
    /// 4. Parse the returned u32 as the raw score, clamp to [0, 100]
    /// 5. Construct a `RiskScore` using the raw score as total, with
    ///    sub-scores derived from the heuristic for breakdown detail
    ///
    /// # Errors
    ///
    /// Returns `ScoringError` if:
    /// - The module doesn't export `memory` or `score_app`
    /// - Serialization fails
    /// - Input exceeds WASM memory capacity
    /// - WASM execution traps or returns invalid data
    fn execute_wasm_scorer(
        &self,
        module: &Module,
        analysis: &ApkAnalysis,
    ) -> Result<RiskScore, ScoringError> {
        // Create a fresh store for this invocation (isolation per call)
        let mut store = Store::new(&self.wasm_engine, ());

        // Give the WASM module a fuel budget to prevent infinite loops
        store
            .set_fuel(1_000_000)
            .map_err(|e| ScoringError::WasmError(e.into()))?;

        // Instantiate the module (no imports needed for scoring modules)
        let instance = wasmtime::Instance::new(&mut store, module, &[])
            .map_err(|e| ScoringError::WasmError(e.into()))?;

        // Get the exported memory
        let memory = instance
            .get_memory(&mut store, "memory")
            .ok_or(ScoringError::NoMemory)?;

        // Serialize the analysis to JSON
        let input_bytes = serde_json::to_vec(analysis)?;

        // Verify memory capacity
        let mem_size = memory.data_size(&store);
        if input_bytes.len() > mem_size {
            return Err(ScoringError::MemoryOverflow {
                needed: input_bytes.len(),
                available: mem_size,
            });
        }

        // Write serialized data to WASM memory at offset 0
        memory
            .write(&mut store, 0, &input_bytes)
            .map_err(|e| ScoringError::WasmError(e.into()))?;

        // Get the exported score_app function: (ptr: i32, len: i32) -> i32
        let score_fn = instance
            .get_typed_func::<(i32, i32), i32>(&mut store, "score_app")
            .map_err(|_| ScoringError::NoScoreFunction)?;

        // Call the WASM scorer
        let raw_score = score_fn
            .call(&mut store, (0i32, input_bytes.len() as i32))
            .map_err(|e| ScoringError::WasmError(e.into()))?;

        // Clamp the raw score to [0, 100]
        let clamped_total = (raw_score.max(0) as u32).min(100);

        // For sub-score breakdown, use the heuristic scorer's logic
        // since the WASM module only returns a single total score
        let heuristic_score = self.fallback_scorer.score(analysis);

        Ok(RiskScore {
            total: clamped_total,
            api_score: heuristic_score.api_score,
            sdk_score: heuristic_score.sdk_score,
            permission_score: heuristic_score.permission_score,
            native_score: heuristic_score.native_score,
        })
    }

    /// Applies a runtime bonus to a risk score based on detected fingerprinting endpoints.
    ///
    /// When the eBPF monitor detects a target app making network requests to known
    /// fingerprinting endpoints (device-api.*, fingerprint.*, risk.*, antifraud.*),
    /// this function increases the score.
    ///
    /// # Formula
    /// - `bonus = min(endpoint_count * 10, 30)`
    /// - `new_total = min(score.total + bonus, 100)`
    ///
    /// # Requirements
    /// - 9.8: Runtime risk score bonus capped at +30, total ≤ 100
    pub fn apply_runtime_bonus(score: &mut RiskScore, endpoint_count: u32) {
        let bonus = (endpoint_count * 10).min(30);
        score.total = (score.total + bonus).min(100);
    }

    /// Loads a WASM scoring module from raw bytes.
    ///
    /// The module must export:
    /// - `memory`: Linear memory for input data
    /// - `score_app(ptr: i32, len: i32) -> i32`: Scoring function
    ///
    /// After loading, subsequent calls to `score_app()` will use the WASM module.
    ///
    /// # Errors
    ///
    /// Returns an error if the WASM bytes cannot be compiled into a valid module.
    pub fn load_scoring_module(&mut self, wasm_bytes: &[u8]) -> Result<()> {
        let module = Module::new(&self.wasm_engine, wasm_bytes)
            .context("Failed to compile WASM scoring module")?;
        self.scoring_module = Some(module);
        Ok(())
    }

    /// Returns whether a WASM scoring module is currently loaded.
    pub fn has_wasm_module(&self) -> bool {
        self.scoring_module.is_some()
    }

    /// Unloads the current WASM scoring module, reverting to heuristic-only scoring.
    pub fn unload_scoring_module(&mut self) {
        self.scoring_module = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::risk_scoring::types::{ApkAnalysis, ObfuscationLevel};

    /// Helper: create a minimal WAT (WebAssembly Text) module that exports
    /// a `score_app` function returning a fixed score.
    fn make_scoring_wat(return_score: i32) -> String {
        format!(
            r#"(module
                (memory (export "memory") 1)
                (func (export "score_app") (param i32 i32) (result i32)
                    i32.const {return_score}
                )
            )"#
        )
    }

    /// Helper: compile WAT to WASM bytes.
    fn wat_to_wasm(wat: &str) -> Vec<u8> {
        wat::parse_str(wat).expect("Failed to parse WAT")
    }

    #[test]
    fn new_engine_starts_without_wasm_module() {
        let engine = RiskScoringEngine::new().unwrap();
        assert!(!engine.has_wasm_module());
    }

    #[test]
    fn score_app_uses_heuristic_when_no_wasm_loaded() {
        let engine = RiskScoringEngine::new().unwrap();
        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);

        // Empty analysis should produce zero score from heuristic
        assert_eq!(score.total, 0);
    }

    #[test]
    fn load_valid_wasm_module_succeeds() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(42);
        let wasm = wat_to_wasm(&wat);

        let result = engine.load_scoring_module(&wasm);
        assert!(result.is_ok());
        assert!(engine.has_wasm_module());
    }

    #[test]
    fn load_invalid_wasm_module_fails() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let invalid_bytes = b"not a valid wasm module";

        let result = engine.load_scoring_module(invalid_bytes);
        assert!(result.is_err());
        assert!(!engine.has_wasm_module());
    }

    #[test]
    fn score_app_uses_wasm_when_module_loaded() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(75);
        let wasm = wat_to_wasm(&wat);
        engine.load_scoring_module(&wasm).unwrap();

        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);

        // WASM module returns 75 as the total score
        assert_eq!(score.total, 75);
    }

    #[test]
    fn wasm_score_clamped_to_100() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(200); // Exceeds max
        let wasm = wat_to_wasm(&wat);
        engine.load_scoring_module(&wasm).unwrap();

        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);

        assert_eq!(score.total, 100);
    }

    #[test]
    fn wasm_negative_score_clamped_to_zero() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(-10); // Negative
        let wasm = wat_to_wasm(&wat);
        engine.load_scoring_module(&wasm).unwrap();

        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);

        assert_eq!(score.total, 0);
    }

    #[test]
    fn fallback_on_wasm_missing_score_function() {
        let mut engine = RiskScoringEngine::new().unwrap();

        // Module without score_app export
        let wat = r#"(module
            (memory (export "memory") 1)
            (func (export "other_func") (result i32)
                i32.const 99
            )
        )"#;
        let wasm = wat_to_wasm(wat);
        engine.load_scoring_module(&wasm).unwrap();

        // Should fall back to heuristic (empty analysis → 0)
        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);
        assert_eq!(score.total, 0);
    }

    #[test]
    fn fallback_on_wasm_missing_memory() {
        let mut engine = RiskScoringEngine::new().unwrap();

        // Module without memory export
        let wat = r#"(module
            (func (export "score_app") (param i32 i32) (result i32)
                i32.const 50
            )
        )"#;
        let wasm = wat_to_wasm(wat);
        engine.load_scoring_module(&wasm).unwrap();

        // Should fall back to heuristic
        let analysis = ApkAnalysis::empty();
        let score = engine.score_app(&analysis);
        assert_eq!(score.total, 0);
    }

    #[test]
    fn unload_module_reverts_to_heuristic() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(80);
        let wasm = wat_to_wasm(&wat);
        engine.load_scoring_module(&wasm).unwrap();

        // Verify WASM is active
        let score = engine.score_app(&ApkAnalysis::empty());
        assert_eq!(score.total, 80);

        // Unload
        engine.unload_scoring_module();
        assert!(!engine.has_wasm_module());

        // Should use heuristic now
        let score = engine.score_app(&ApkAnalysis::empty());
        assert_eq!(score.total, 0);
    }

    // --- Runtime bonus tests ---

    #[test]
    fn runtime_bonus_zero_endpoints() {
        let mut score = RiskScore {
            total: 50,
            api_score: 20,
            sdk_score: 15,
            permission_score: 10,
            native_score: 5,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 0);
        assert_eq!(score.total, 50);
    }

    #[test]
    fn runtime_bonus_one_endpoint() {
        let mut score = RiskScore {
            total: 50,
            api_score: 20,
            sdk_score: 15,
            permission_score: 10,
            native_score: 5,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 1);
        assert_eq!(score.total, 60); // 50 + min(1*10, 30) = 60
    }

    #[test]
    fn runtime_bonus_two_endpoints() {
        let mut score = RiskScore {
            total: 50,
            api_score: 20,
            sdk_score: 15,
            permission_score: 10,
            native_score: 5,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 2);
        assert_eq!(score.total, 70); // 50 + min(2*10, 30) = 70
    }

    #[test]
    fn runtime_bonus_capped_at_30() {
        let mut score = RiskScore {
            total: 50,
            api_score: 20,
            sdk_score: 15,
            permission_score: 10,
            native_score: 5,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 5);
        assert_eq!(score.total, 80); // 50 + min(5*10, 30) = 80 (bonus capped at 30)
    }

    #[test]
    fn runtime_bonus_total_capped_at_100() {
        let mut score = RiskScore {
            total: 85,
            api_score: 35,
            sdk_score: 25,
            permission_score: 15,
            native_score: 10,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 3);
        assert_eq!(score.total, 100); // 85 + 30 = 115, capped at 100
    }

    #[test]
    fn runtime_bonus_large_endpoint_count() {
        let mut score = RiskScore {
            total: 40,
            api_score: 20,
            sdk_score: 10,
            permission_score: 5,
            native_score: 5,
        };
        RiskScoringEngine::apply_runtime_bonus(&mut score, 100);
        assert_eq!(score.total, 70); // 40 + min(100*10, 30) = 70 (bonus capped at 30)
    }

    #[test]
    fn score_app_with_real_analysis_via_wasm() {
        let mut engine = RiskScoringEngine::new().unwrap();
        let wat = make_scoring_wat(65);
        let wasm = wat_to_wasm(&wat);
        engine.load_scoring_module(&wasm).unwrap();

        let analysis = ApkAnalysis {
            sensitive_api_calls: vec![
                "TelephonyManager.getDeviceId".to_string(),
                "Build.SERIAL".to_string(),
            ],
            sdk_fingerprints: vec!["appsflyer".to_string()],
            permission_count: 12,
            native_libraries: vec!["libsec.so".to_string()],
            obfuscation_level: ObfuscationLevel::Light,
            has_root_detection: true,
            has_ssl_pinning: false,
            dex_method_count: 25_000,
        };

        let score = engine.score_app(&analysis);

        // WASM returns 65 as total
        assert_eq!(score.total, 65);
        // Sub-scores come from heuristic
        assert!(score.api_score <= 40);
        assert!(score.sdk_score <= 30);
        assert!(score.permission_score <= 15);
        assert!(score.native_score <= 15);
    }
}
