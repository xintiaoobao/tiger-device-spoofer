//! WASM Plugin Engine module.
//!
//! Provides a Wasmtime-based plugin runtime with:
//! - Sandboxed execution (no filesystem, no network, memory-limited)
//! - Capability-based access control
//! - Hot-swap atomic plugin replacement (CAS-based, lock-free)
//! - Inter-plugin message bus (serialized, no shared memory)
//! - tigerdk host function ABI for plugin development
//!
//! Sub-modules:
//! - `runtime`: Wasmtime engine initialization and plugin lifecycle
//! - `sandbox`: Capability enforcement and resource limits
//! - `host_functions`: Host functions exposed to WASM plugins (tigerdk ABI)
//! - `message_bus`: Inter-plugin communication channel
//! - `hot_swap`: Atomic plugin replacement with in-flight call tracking

pub mod runtime;
pub mod sandbox;
pub mod host_functions;
pub mod message_bus;
pub mod hot_swap;

use serde::{Deserialize, Serialize};

/// Plugin manifest declaring capabilities and metadata.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PluginManifest {
    /// Unique plugin identifier.
    pub id: String,
    /// Human-readable plugin name.
    pub name: String,
    /// Semantic version string.
    pub version: String,
    /// Author information.
    pub author: String,
    /// Capabilities this plugin requires (e.g., "modify_imei", "modify_mac").
    pub capabilities: Vec<Capability>,
    /// Ed25519 signature of the WASM binary (hex-encoded).
    pub signature: String,
}

/// Plugin capability declaration.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum Capability {
    /// Can modify IMEI values.
    ModifyImei,
    /// Can modify MAC addresses.
    ModifyMac,
    /// Can modify Build.* fields.
    ModifyBuild,
    /// Can modify location data.
    ModifyLocation,
    /// Can modify SIM/carrier info.
    ModifySim,
    /// Can register custom hook handlers.
    RegisterHook,
    /// Can access device database (read-only).
    ReadDeviceDb,
    /// Can access fingerprint generation tools.
    UseFingerprint,
    /// Can send inter-plugin messages.
    SendMessage,
    /// Can receive inter-plugin messages.
    ReceiveMessage,
}

/// Result of a plugin operation.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum PluginResult {
    /// Operation succeeded.
    Ok,
    /// Plugin loaded successfully with the given instance ID.
    Loaded { instance_id: String },
    /// Operation failed with error message.
    Error { message: String },
}

/// Core trait for the WASM plugin engine.
///
/// Manages plugin lifecycle: load → execute → hot-swap → unload.
/// All plugins run in isolated Wasmtime sandboxes with enforced resource limits.
///
/// # Safety
/// - Plugins cannot access host memory directly
/// - Plugins cannot perform I/O (filesystem, network) without explicit capability
/// - Resource consumption is bounded (memory, CPU fuel)
/// - Hot-swap is atomic (CAS-based, no mixed old/new state)
pub trait PluginEngine: Send + Sync {
    /// Load a WASM plugin into the engine.
    ///
    /// Performs:
    /// 1. Ed25519 signature verification
    /// 2. Capability check against user permissions
    /// 3. WASM module compilation
    /// 4. Sandbox instantiation with resource limits
    /// 5. Hook handler registration
    fn load_plugin(&mut self, wasm_bytes: &[u8], manifest: &PluginManifest) -> anyhow::Result<PluginResult>;

    /// Unload a plugin, releasing all resources and unregistering hooks.
    fn unload_plugin(&mut self, plugin_id: &str) -> anyhow::Result<PluginResult>;

    /// Hot-swap a running plugin with a new version atomically.
    ///
    /// Uses CAS (Compare-And-Swap) to ensure every hook invocation executes
    /// either entirely the old or entirely the new logic — never a mix.
    fn hot_swap(&mut self, plugin_id: &str, new_wasm_bytes: &[u8]) -> anyhow::Result<PluginResult>;

    /// List all currently loaded plugins.
    fn list_plugins(&self) -> Vec<String>;

    /// Check if a plugin is currently loaded.
    fn is_loaded(&self, plugin_id: &str) -> bool;
}
