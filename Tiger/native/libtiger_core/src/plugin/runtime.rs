//! Wasmtime runtime initialization and plugin lifecycle management.
//!
//! Configures Wasmtime with:
//! - No threads (single-threaded WASM execution)
//! - SIMD enabled for performance
//! - Fuel consumption for CPU limiting
//! - Epoch interruption for timeout enforcement

use std::collections::{HashMap, HashSet};
use std::sync::RwLock;

use anyhow::{bail, Context, Result};
use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use wasmtime::{Engine, Instance, Linker, Module, Store};

use super::{Capability, PluginEngine, PluginManifest, PluginResult};
use tiger_obfstr::obfstr;

/// Default fuel limit per plugin invocation (1,000,000 instructions).
const DEFAULT_FUEL_LIMIT: u64 = 1_000_000;

/// Information about a loaded plugin (returned by list_plugins).
#[derive(Debug, Clone)]
pub struct PluginInfo {
    /// Unique plugin identifier.
    pub id: String,
    /// Human-readable plugin name.
    pub name: String,
    /// Semantic version string.
    pub version: String,
    /// Capabilities granted to this plugin.
    pub capabilities: HashSet<Capability>,
}

/// Internal state for a loaded plugin instance.
struct PluginInstance {
    /// Plugin identifier.
    pub id: String,
    /// Human-readable name.
    pub name: String,
    /// Version string.
    pub version: String,
    /// Capabilities granted.
    pub capabilities: HashSet<Capability>,
    /// Compiled WASM module.
    #[allow(dead_code)]
    module: Module,
    /// Wasmtime store holding instance state.
    #[allow(dead_code)]
    store: Store<PluginState>,
    /// Instantiated WASM module.
    #[allow(dead_code)]
    instance: Instance,
}

/// Per-plugin store state (fuel tracking, etc.).
#[derive(Default)]
struct PluginState {
    /// Plugin ID for identification in callbacks.
    #[allow(dead_code)]
    plugin_id: String,
}

/// Concrete implementation of the WASM plugin engine using Wasmtime.
///
/// Manages the Wasmtime engine, compiled modules, and plugin instances.
/// Thread-safe via `RwLock` on the plugins map.
pub struct PluginEngineImpl {
    /// Shared Wasmtime engine (thread-safe, can be cloned cheaply).
    engine: Engine,
    /// Map of plugin_id → PluginInstance, protected by RwLock.
    plugins: RwLock<HashMap<String, PluginInstance>>,
}

impl PluginEngineImpl {
    /// Create a new PluginEngineImpl with a configured Wasmtime engine.
    ///
    /// Engine configuration:
    /// - `wasm_threads(false)` — No multi-threading in WASM
    /// - `wasm_simd(true)` — SIMD instructions enabled
    /// - `consume_fuel(true)` — Fuel-based CPU limiting
    /// - `epoch_interruption(true)` — Epoch-based timeout interruption
    pub fn new() -> Result<Self> {
        let mut config = wasmtime::Config::new();
        config.wasm_threads(false);
        config.wasm_simd(true);
        config.consume_fuel(true);
        config.epoch_interruption(true);

        let engine = Engine::new(&config)
            .context("Failed to create Wasmtime engine with configured settings")?;

        Ok(Self {
            engine,
            plugins: RwLock::new(HashMap::new()),
        })
    }

    /// Verify Ed25519 signature of WASM bytes using the manifest's signature.
    ///
    /// The signature field in the manifest is hex-encoded (128 hex chars = 64 bytes).
    /// The public key is derived from the plugin author's registered key (for now,
    /// we use a hardcoded development key; production will use a key registry).
    fn verify_signature(wasm_bytes: &[u8], manifest: &PluginManifest) -> Result<()> {
        let sig_bytes = hex::decode(&manifest.signature)
            .context("Plugin signature is not valid hex")?;

        if sig_bytes.len() != 64 {
            bail!(
                "{} {} {}",
                &*obfstr!("Plugin signature must be 64 bytes (128 hex chars), got"),
                sig_bytes.len(),
                &*obfstr!("bytes"),
            );
        }

        // For development/testing: use a well-known dev signing key.
        // In production, this would be looked up from a key registry by author.
        let public_key_bytes = Self::get_signing_public_key();

        let verifying_key = VerifyingKey::from_bytes(&public_key_bytes)
            .map_err(|e| anyhow::anyhow!("Invalid Ed25519 public key: {}", e))?;

        let sig_arr: [u8; 64] = sig_bytes
            .try_into()
            .map_err(|_| anyhow::anyhow!("Signature length mismatch"))?;
        let signature = Signature::from_bytes(&sig_arr);

        verifying_key
            .verify(wasm_bytes, &signature)
            .map_err(|e| anyhow::anyhow!("Plugin signature verification failed: {}", e))?;

        Ok(())
    }

    /// Get the public key used for plugin signature verification.
    ///
    /// Returns the 32-byte Ed25519 public key.
    /// In production, this would be loaded from a secure key store.
    fn get_signing_public_key() -> [u8; 32] {
        // Development signing public key — derived from the dev signing key.
        // The signing key bytes are [0x01..0x20], and this is the corresponding
        // Ed25519 public key (verifying key).
        // This MUST be replaced with a proper key management system in production.
        use ed25519_dalek::SigningKey;
        let signing_key = SigningKey::from_bytes(&Self::dev_signing_key_bytes());
        signing_key.verifying_key().to_bytes()
    }

    /// Development signing key bytes (private key).
    /// Used only for deriving the public key in dev mode.
    /// In production, only the public key would be stored.
    fn dev_signing_key_bytes() -> [u8; 32] {
        [
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e,
            0x0f, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c,
            0x1d, 0x1e, 0x1f, 0x20,
        ]
    }

    /// Validate that all declared capabilities are recognized.
    fn validate_capabilities(capabilities: &[Capability]) -> Result<()> {
        // All variants of the Capability enum are valid by construction (Rust enum).
        // This check ensures the list is non-empty (a plugin must declare at least one capability).
        if capabilities.is_empty() {
            bail!("Plugin must declare at least one capability");
        }
        Ok(())
    }

    /// Load a plugin into the engine.
    ///
    /// Steps:
    /// 1. Verify Ed25519 signature over wasm_bytes
    /// 2. Validate capabilities
    /// 3. Compile WASM module
    /// 4. Create Store with fuel limit (1,000,000)
    /// 5. Instantiate module
    /// 6. Call plugin's `tiger_init()` export if present
    /// 7. Store in plugins HashMap
    pub fn load_plugin(&self, wasm_bytes: &[u8], manifest: &PluginManifest) -> Result<()> {
        // Step 1: Verify signature
        Self::verify_signature(wasm_bytes, manifest)
            .context("Plugin signature verification failed")?;

        // Step 2: Validate capabilities
        Self::validate_capabilities(&manifest.capabilities)
            .context("Plugin capability validation failed")?;

        // Step 3: Compile WASM module
        let module = Module::new(&self.engine, wasm_bytes)
            .context("Failed to compile WASM module")?;

        // Step 4: Create Store with fuel limit
        let mut store = Store::new(
            &self.engine,
            PluginState {
                plugin_id: manifest.id.clone(),
            },
        );
        store.set_fuel(DEFAULT_FUEL_LIMIT)
            .context("Failed to set fuel limit on store")?;

        // Configure epoch interruption: trap when deadline is reached
        store.epoch_deadline_trap();
        // Set initial epoch deadline (1 tick in the future)
        store.set_epoch_deadline(1);

        // Step 5: Instantiate module (with empty linker for now; host functions added in task 6.3)
        let linker: Linker<PluginState> = Linker::new(&self.engine);
        let instance = linker
            .instantiate(&mut store, &module)
            .context("Failed to instantiate WASM module")?;

        // Step 6: Call tiger_init() if exported
        if let Some(init_func) = instance.get_typed_func::<(), ()>(&mut store, &*obfstr!("tiger_init")).ok() {
            init_func
                .call(&mut store, ())
                .context("Plugin tiger_init() call failed")?;
        }

        // Step 7: Store in plugins map
        let plugin_instance = PluginInstance {
            id: manifest.id.clone(),
            name: manifest.name.clone(),
            version: manifest.version.clone(),
            capabilities: manifest.capabilities.iter().cloned().collect(),
            module,
            store,
            instance,
        };

        let mut plugins = self.plugins.write().map_err(|e| {
            anyhow::anyhow!("Failed to acquire write lock on plugins: {}", e)
        })?;

        if plugins.contains_key(&manifest.id) {
            bail!(
                "Plugin '{}' is already loaded. Unload it first or use hot_swap.",
                manifest.id
            );
        }

        plugins.insert(manifest.id.clone(), plugin_instance);
        Ok(())
    }

    /// Unload a plugin, releasing all resources.
    ///
    /// Removes the plugin from the HashMap, which drops the Store and Instance,
    /// releasing all WASM memory and resources.
    pub fn unload_plugin(&self, plugin_id: &str) -> Result<()> {
        let mut plugins = self.plugins.write().map_err(|e| {
            anyhow::anyhow!("Failed to acquire write lock on plugins: {}", e)
        })?;

        if plugins.remove(plugin_id).is_none() {
            bail!("Plugin '{}' is not loaded", plugin_id);
        }

        Ok(())
    }

    /// List all currently loaded plugins with their metadata.
    pub fn list_plugins(&self) -> Vec<PluginInfo> {
        let plugins = self.plugins.read().unwrap_or_else(|e| e.into_inner());
        plugins
            .values()
            .map(|p| PluginInfo {
                id: p.id.clone(),
                name: p.name.clone(),
                version: p.version.clone(),
                capabilities: p.capabilities.clone(),
            })
            .collect()
    }

    /// Check if a specific plugin is loaded.
    pub fn is_loaded(&self, plugin_id: &str) -> bool {
        let plugins = self.plugins.read().unwrap_or_else(|e| e.into_inner());
        plugins.contains_key(plugin_id)
    }
}

/// Implement the PluginEngine trait for PluginEngineImpl.
impl PluginEngine for PluginEngineImpl {
    fn load_plugin(
        &mut self,
        wasm_bytes: &[u8],
        manifest: &PluginManifest,
    ) -> Result<PluginResult> {
        // Delegate to the inherent method (which takes &self)
        PluginEngineImpl::load_plugin(self, wasm_bytes, manifest)?;
        Ok(PluginResult::Loaded {
            instance_id: manifest.id.clone(),
        })
    }

    fn unload_plugin(&mut self, plugin_id: &str) -> Result<PluginResult> {
        PluginEngineImpl::unload_plugin(self, plugin_id)?;
        Ok(PluginResult::Ok)
    }

    fn hot_swap(
        &mut self,
        _plugin_id: &str,
        _new_wasm_bytes: &[u8],
    ) -> Result<PluginResult> {
        // TODO: Implement in task 6.5
        bail!("Hot-swap not yet implemented (task 6.5)")
    }

    fn list_plugins(&self) -> Vec<String> {
        let plugins = self.plugins.read().unwrap_or_else(|e| e.into_inner());
        plugins.keys().cloned().collect()
    }

    fn is_loaded(&self, plugin_id: &str) -> bool {
        PluginEngineImpl::is_loaded(self, plugin_id)
    }
}

// ============================================================================
// Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{SigningKey, Signer};

    /// Helper: Generate a test keypair using the same dev key as PluginEngineImpl.
    fn test_keypair() -> (SigningKey, [u8; 32]) {
        // Use the same dev signing key that PluginEngineImpl uses internally.
        let signing_key = SigningKey::from_bytes(&PluginEngineImpl::dev_signing_key_bytes());
        let public_key = signing_key.verifying_key().to_bytes();
        (signing_key, public_key)
    }

    /// Minimal valid WASM module in WAT format (does nothing, exports tiger_init).
    fn minimal_wasm_with_init() -> Vec<u8> {
        wat::parse_str(
            r#"
            (module
                (func (export "tiger_init"))
            )
            "#,
        )
        .expect("Failed to compile WAT to WASM")
    }

    /// Minimal valid WASM module without tiger_init export.
    fn minimal_wasm_no_init() -> Vec<u8> {
        wat::parse_str(
            r#"
            (module
                (func $noop)
            )
            "#,
        )
        .expect("Failed to compile WAT to WASM")
    }

    /// Create a signed manifest for testing.
    fn create_signed_manifest(
        signing_key: &SigningKey,
        wasm_bytes: &[u8],
        id: &str,
        capabilities: Vec<Capability>,
    ) -> PluginManifest {
        let signature = signing_key.sign(wasm_bytes);
        PluginManifest {
            id: id.to_string(),
            name: format!("Test Plugin {}", id),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities,
            signature: hex::encode(signature.to_bytes()),
        }
    }

    #[test]
    fn test_engine_creation() {
        let engine = PluginEngineImpl::new();
        assert!(engine.is_ok(), "Engine creation should succeed");
    }

    #[test]
    fn test_engine_config_properties() {
        let engine = PluginEngineImpl::new().unwrap();
        // Engine should be created with no plugins loaded
        assert!(engine.list_plugins().is_empty());
        assert!(!engine.is_loaded("nonexistent"));
    }

    #[test]
    fn test_load_plugin_with_init() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "test-plugin-1",
            vec![Capability::RegisterHook],
        );

        let result = engine.load_plugin(&wasm, &manifest);
        assert!(result.is_ok(), "Loading plugin with tiger_init should succeed: {:?}", result.err());
        assert!(engine.is_loaded("test-plugin-1"));
        assert_eq!(engine.list_plugins().len(), 1);
    }

    #[test]
    fn test_load_plugin_without_init() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_no_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "test-plugin-2",
            vec![Capability::ReadDeviceDb],
        );

        let result = engine.load_plugin(&wasm, &manifest);
        assert!(result.is_ok(), "Loading plugin without tiger_init should succeed: {:?}", result.err());
        assert!(engine.is_loaded("test-plugin-2"));
    }

    #[test]
    fn test_load_plugin_invalid_signature() {
        let engine = PluginEngineImpl::new().unwrap();
        let wasm = minimal_wasm_with_init();
        let manifest = PluginManifest {
            id: "bad-sig-plugin".to_string(),
            name: "Bad Signature Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "attacker@evil.com".to_string(),
            capabilities: vec![Capability::RegisterHook],
            // Invalid signature (all zeros)
            signature: "00".repeat(64),
        };

        let result = engine.load_plugin(&wasm, &manifest);
        assert!(result.is_err(), "Loading plugin with invalid signature should fail");
        assert!(!engine.is_loaded("bad-sig-plugin"));
    }

    #[test]
    fn test_load_plugin_invalid_signature_hex() {
        let engine = PluginEngineImpl::new().unwrap();
        let wasm = minimal_wasm_with_init();
        let manifest = PluginManifest {
            id: "bad-hex-plugin".to_string(),
            name: "Bad Hex Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities: vec![Capability::RegisterHook],
            signature: "not-valid-hex!@#$".to_string(),
        };

        let result = engine.load_plugin(&wasm, &manifest);
        assert!(result.is_err(), "Loading plugin with invalid hex signature should fail");
    }

    #[test]
    fn test_load_plugin_empty_capabilities() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(&signing_key, &wasm, "no-caps-plugin", vec![]);

        let result = engine.load_plugin(&wasm, &manifest);
        assert!(result.is_err(), "Loading plugin with no capabilities should fail");
    }

    #[test]
    fn test_load_duplicate_plugin() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "dup-plugin",
            vec![Capability::RegisterHook],
        );

        let result1 = engine.load_plugin(&wasm, &manifest);
        assert!(result1.is_ok());

        let result2 = engine.load_plugin(&wasm, &manifest);
        assert!(result2.is_err(), "Loading duplicate plugin should fail");
    }

    #[test]
    fn test_unload_plugin() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "unload-test",
            vec![Capability::RegisterHook],
        );

        engine.load_plugin(&wasm, &manifest).unwrap();
        assert!(engine.is_loaded("unload-test"));

        let result = engine.unload_plugin("unload-test");
        assert!(result.is_ok());
        assert!(!engine.is_loaded("unload-test"));
        assert!(engine.list_plugins().is_empty());
    }

    #[test]
    fn test_unload_nonexistent_plugin() {
        let engine = PluginEngineImpl::new().unwrap();
        let result = engine.unload_plugin("does-not-exist");
        assert!(result.is_err(), "Unloading nonexistent plugin should fail");
    }

    #[test]
    fn test_list_plugins_multiple() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();

        for i in 0..5 {
            let manifest = create_signed_manifest(
                &signing_key,
                &wasm,
                &format!("plugin-{}", i),
                vec![Capability::RegisterHook, Capability::ReadDeviceDb],
            );
            engine.load_plugin(&wasm, &manifest).unwrap();
        }

        let plugins = engine.list_plugins();
        assert_eq!(plugins.len(), 5);

        // Verify each plugin has correct metadata
        for info in &plugins {
            assert!(info.id.starts_with("plugin-"));
            assert_eq!(info.version, "1.0.0");
            assert!(info.capabilities.contains(&Capability::RegisterHook));
            assert!(info.capabilities.contains(&Capability::ReadDeviceDb));
        }
    }

    #[test]
    fn test_load_invalid_wasm() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let invalid_wasm = b"this is not valid wasm bytecode";
        let manifest = create_signed_manifest(
            &signing_key,
            invalid_wasm,
            "invalid-wasm",
            vec![Capability::RegisterHook],
        );

        let result = engine.load_plugin(invalid_wasm, &manifest);
        assert!(result.is_err(), "Loading invalid WASM should fail at compilation");
    }

    #[test]
    fn test_load_unload_reload() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "reload-test",
            vec![Capability::RegisterHook],
        );

        // Load
        engine.load_plugin(&wasm, &manifest).unwrap();
        assert!(engine.is_loaded("reload-test"));

        // Unload
        engine.unload_plugin("reload-test").unwrap();
        assert!(!engine.is_loaded("reload-test"));

        // Reload
        engine.load_plugin(&wasm, &manifest).unwrap();
        assert!(engine.is_loaded("reload-test"));
    }

    #[test]
    fn test_plugin_info_details() {
        let engine = PluginEngineImpl::new().unwrap();
        let (signing_key, _pub_key) = test_keypair();
        let wasm = minimal_wasm_with_init();
        let manifest = create_signed_manifest(
            &signing_key,
            &wasm,
            "info-test",
            vec![Capability::ModifyImei, Capability::ModifyMac, Capability::SendMessage],
        );

        engine.load_plugin(&wasm, &manifest).unwrap();

        let plugins = engine.list_plugins();
        assert_eq!(plugins.len(), 1);

        let info = &plugins[0];
        assert_eq!(info.id, "info-test");
        assert_eq!(info.name, "Test Plugin info-test");
        assert_eq!(info.version, "1.0.0");
        assert_eq!(info.capabilities.len(), 3);
        assert!(info.capabilities.contains(&Capability::ModifyImei));
        assert!(info.capabilities.contains(&Capability::ModifyMac));
        assert!(info.capabilities.contains(&Capability::SendMessage));
    }
}
