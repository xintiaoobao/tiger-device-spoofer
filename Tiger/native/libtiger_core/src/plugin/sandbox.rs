//! Plugin sandbox and capability enforcement.
//!
//! This module provides:
//! - Extended capability definitions for sandbox enforcement
//! - Manifest signature verification (Ed25519)
//! - Capability checking (requested vs. allowed)
//! - Resource limit constants and configuration
//! - `SandboxConfig` — high-level sandbox configuration struct
//! - `check_capability` — verify a plugin has a required capability
//! - `default_sandbox_config` — default: 16MB memory, 10^9 fuel, no filesystem, no network
//! - `validate_manifest_capabilities` — check manifest caps against user permissions
//!
//! Resource limits per plugin:
//! - Memory: 16 MB maximum
//! - CPU: 10^9 fuel units (instructions)
//! - No filesystem access (unless FileRead capability + whitelist)
//! - No network access (unless NetworkAccess capability, restricted)
//! - No access to other plugin memory

use std::collections::HashSet;

use anyhow::{bail, Context, Result};
use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use serde::{Deserialize, Serialize};

use super::{Capability, PluginManifest};
use tiger_obfstr::obfstr;

// ============================================================================
// Resource Limit Constants
// ============================================================================

/// Maximum memory per plugin instance: 16 MB (in bytes).
pub const MAX_MEMORY_BYTES: usize = 16 * 1024 * 1024;

/// Maximum memory per plugin instance in WebAssembly pages (1 page = 64 KiB).
/// 16 MB / 64 KiB = 256 pages.
pub const MAX_MEMORY_PAGES: u32 = 256;

/// Maximum fuel (instruction count) per plugin invocation: 10^9.
pub const MAX_FUEL: u64 = 1_000_000_000;

/// Default epoch deadline (number of engine ticks before interruption).
pub const DEFAULT_EPOCH_DEADLINE: u64 = 1;

// ============================================================================
// Sandbox Capability Enum
// ============================================================================

/// Capabilities that a plugin can request in its manifest.
///
/// Each capability grants access to a specific set of host functions or resources.
/// Restricted capabilities (`NetworkAccess`, `FileRead`) have additional constraints
/// enforced at runtime (whitelist, rate limiting, etc.).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum SandboxCapability {
    /// Can read the current active profile fields (read-only).
    ReadProfile,
    /// Can modify IMEI values via host functions.
    ModifyImei,
    /// Can modify MAC addresses via host functions.
    ModifyMac,
    /// Can modify Build.* fields via host functions.
    ModifyBuild,
    /// Can modify location data via host functions.
    ModifyLocation,
    /// Can register custom hook handlers in the Xposed layer.
    RegisterHook,
    /// Restricted: Can make outbound network requests (rate-limited, domain whitelist).
    NetworkAccess,
    /// Restricted: Can read files from a predefined whitelist of paths only.
    FileRead,
}

impl SandboxCapability {
    /// Returns true if this capability is restricted (requires extra runtime checks).
    pub fn is_restricted(&self) -> bool {
        matches!(self, SandboxCapability::NetworkAccess | SandboxCapability::FileRead)
    }

    /// Returns a human-readable description of this capability.
    pub fn description(&self) -> &'static str {
        match self {
            SandboxCapability::ReadProfile => "Read current profile fields",
            SandboxCapability::ModifyImei => "Modify IMEI values",
            SandboxCapability::ModifyMac => "Modify MAC addresses",
            SandboxCapability::ModifyBuild => "Modify Build.* fields",
            SandboxCapability::ModifyLocation => "Modify location data",
            SandboxCapability::RegisterHook => "Register custom hook handlers",
            SandboxCapability::NetworkAccess => "Network access (restricted, rate-limited)",
            SandboxCapability::FileRead => "File read access (restricted to whitelist)",
        }
    }
}

// ============================================================================
// Plugin Manifest (Sandbox-aware)
// ============================================================================

/// Plugin manifest with Ed25519 signature and capability declarations.
///
/// This is the sandbox-layer manifest that includes raw signature bytes
/// and a numeric version for precise version comparison.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SandboxPluginManifest {
    /// Unique plugin identifier (reverse-domain style recommended).
    pub id: String,
    /// Human-readable plugin name.
    pub name: String,
    /// Numeric version for ordering (monotonically increasing).
    pub version: u64,
    /// Author identifier (email or public key fingerprint).
    pub author: String,
    /// Set of capabilities this plugin requests.
    pub capabilities: HashSet<SandboxCapability>,
    /// Ed25519 signature over the WASM binary bytes (64 bytes raw).
    pub signature: Vec<u8>,
    /// Minimum Tiger version required (semver string).
    pub min_tiger_version: String,
}

// ============================================================================
// Signature Verification
// ============================================================================

/// Verify the Ed25519 signature of a plugin's WASM binary against its manifest.
///
/// # Arguments
/// * `manifest` - The plugin manifest containing the signature
/// * `wasm_bytes` - The raw WASM binary bytes that were signed
/// * `public_key` - The 32-byte Ed25519 public key of the trusted signer
///
/// # Returns
/// * `Ok(true)` if signature is valid
/// * `Ok(false)` if signature is cryptographically invalid (but well-formed)
/// * `Err(...)` if inputs are malformed (wrong key/signature length)
pub fn verify_manifest_signature(
    manifest: &SandboxPluginManifest,
    wasm_bytes: &[u8],
    public_key: &[u8; 32],
) -> Result<bool> {
    // Validate signature length
    if manifest.signature.len() != 64 {
        bail!(
            "Plugin signature must be exactly 64 bytes, got {} bytes",
            manifest.signature.len()
        );
    }

    // Parse the public key
    let verifying_key = VerifyingKey::from_bytes(public_key)
        .map_err(|e| anyhow::anyhow!("Invalid Ed25519 public key: {}", e))?;

    // Parse the signature
    let sig_bytes: [u8; 64] = manifest
        .signature
        .as_slice()
        .try_into()
        .context("Signature must be exactly 64 bytes")?;
    let signature = Signature::from_bytes(&sig_bytes);

    // Verify
    match verifying_key.verify(wasm_bytes, &signature) {
        Ok(()) => Ok(true),
        Err(_) => Ok(false),
    }
}

// ============================================================================
// Capability Enforcement
// ============================================================================

/// Check that all requested capabilities are within the allowed set.
///
/// This is called during plugin loading to ensure the plugin doesn't request
/// capabilities that the user hasn't granted.
///
/// # Arguments
/// * `requested` - Capabilities declared in the plugin manifest
/// * `allowed` - Capabilities the user has granted for this plugin
///
/// # Returns
/// * `Ok(())` if all requested capabilities are allowed
/// * `Err(...)` with details of denied capabilities
pub fn check_capabilities(
    requested: &HashSet<SandboxCapability>,
    allowed: &HashSet<SandboxCapability>,
) -> Result<()> {
    let denied: Vec<&SandboxCapability> = requested
        .iter()
        .filter(|cap| !allowed.contains(cap))
        .collect();

    if denied.is_empty() {
        Ok(())
    } else {
        let denied_descriptions: Vec<String> = denied
            .iter()
            .map(|cap| format!("  - {:?}: {}", cap, cap.description()))
            .collect();

        bail!(
            "Plugin requests {} denied capability(ies):\n{}",
            denied.len(),
            denied_descriptions.join("\n")
        );
    }
}

// ============================================================================
// Resource Limit Configuration
// ============================================================================

/// Configuration for plugin sandbox resource limits.
///
/// These limits are enforced by the Wasmtime runtime during plugin execution.
#[derive(Debug, Clone)]
pub struct ResourceLimits {
    /// Maximum memory in bytes (default: 16 MB).
    pub max_memory_bytes: usize,
    /// Maximum memory in WASM pages (default: 256 pages = 16 MB).
    pub max_memory_pages: u32,
    /// Maximum fuel (instruction count) per invocation (default: 10^9).
    pub max_fuel: u64,
    /// Epoch deadline for timeout interruption.
    pub epoch_deadline: u64,
    /// Whether network access is allowed (requires NetworkAccess capability).
    pub allow_network: bool,
    /// Whether file read is allowed (requires FileRead capability).
    pub allow_file_read: bool,
    /// Whitelisted file paths for FileRead capability.
    pub file_read_whitelist: Vec<String>,
}

impl Default for ResourceLimits {
    fn default() -> Self {
        Self {
            max_memory_bytes: MAX_MEMORY_BYTES,
            max_memory_pages: MAX_MEMORY_PAGES,
            max_fuel: MAX_FUEL,
            epoch_deadline: DEFAULT_EPOCH_DEADLINE,
            allow_network: false,
            allow_file_read: false,
            file_read_whitelist: Vec::new(),
        }
    }
}

impl ResourceLimits {
    /// Create resource limits from a set of granted capabilities.
    ///
    /// Automatically enables network/file access if the corresponding
    /// capabilities are present.
    pub fn from_capabilities(capabilities: &HashSet<SandboxCapability>) -> Self {
        let mut limits = Self::default();

        if capabilities.contains(&SandboxCapability::NetworkAccess) {
            limits.allow_network = true;
        }

        if capabilities.contains(&SandboxCapability::FileRead) {
            limits.allow_file_read = true;
            // Default whitelist: only Tiger's own data directory
            limits.file_read_whitelist = vec![
                (&*obfstr!("/data/data/com.tiger.mask/files/plugins/")).to_string(),
                (&*obfstr!("/data/data/com.tiger.mask/cache/plugins/")).to_string(),
            ];
        }

        limits
    }
}

// ============================================================================
// SandboxConfig — High-level sandbox configuration
// ============================================================================

/// High-level sandbox configuration for a plugin instance.
///
/// Combines memory limits, CPU fuel budget, and the set of capabilities
/// that the plugin is allowed to exercise.
#[derive(Debug, Clone)]
pub struct SandboxConfig {
    /// Maximum memory the plugin can allocate (in bytes).
    pub max_memory_bytes: usize,
    /// Maximum fuel (instruction count) per plugin invocation.
    pub max_fuel: u64,
    /// Set of capabilities allowed for this plugin.
    pub allowed_capabilities: HashSet<Capability>,
}

/// Returns the default sandbox configuration.
///
/// Defaults:
/// - Memory: 16 MB
/// - Fuel: 10^9 instructions
/// - No filesystem access
/// - No network access
/// - No capabilities granted (empty set)
pub fn default_sandbox_config() -> SandboxConfig {
    SandboxConfig {
        max_memory_bytes: MAX_MEMORY_BYTES,
        max_fuel: MAX_FUEL,
        allowed_capabilities: HashSet::new(),
    }
}

/// Verify that a plugin has a specific required capability.
///
/// # Arguments
/// * `plugin_caps` - Capabilities declared by the plugin
/// * `required` - The capability being checked
///
/// # Returns
/// * `Ok(())` if the plugin has the required capability
/// * `Err(...)` if the capability is missing
pub fn check_capability(plugin_caps: &[Capability], required: Capability) -> Result<()> {
    if plugin_caps.contains(&required) {
        Ok(())
    } else {
        bail!(
            "Plugin does not have required capability: {:?}. Declared capabilities: {:?}",
            required,
            plugin_caps
        )
    }
}

/// Validate that all capabilities declared in a plugin manifest are permitted
/// by the user's granted permission set.
///
/// This is the gate that prevents a plugin from exercising capabilities
/// the user hasn't explicitly approved.
///
/// # Arguments
/// * `manifest` - The plugin manifest containing declared capabilities
/// * `user_permissions` - The set of capabilities the user has granted
///
/// # Returns
/// * `Ok(())` if all manifest capabilities are within user permissions
/// * `Err(...)` listing the denied capabilities
pub fn validate_manifest_capabilities(
    manifest: &PluginManifest,
    user_permissions: &HashSet<Capability>,
) -> Result<()> {
    let denied: Vec<&Capability> = manifest
        .capabilities
        .iter()
        .filter(|cap| !user_permissions.contains(cap))
        .collect();

    if denied.is_empty() {
        Ok(())
    } else {
        let denied_list: Vec<String> = denied.iter().map(|c| format!("{:?}", c)).collect();
        bail!(
            "Plugin '{}' requests {} capability(ies) not granted by user: [{}]",
            manifest.name,
            denied.len(),
            denied_list.join(", ")
        )
    }
}

// ============================================================================
// Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};

    /// Generate a test Ed25519 keypair.
    fn test_keypair() -> (SigningKey, [u8; 32]) {
        let secret_bytes: [u8; 32] = [
            0xaa, 0xbb, 0xcc, 0xdd, 0x01, 0x02, 0x03, 0x04,
            0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c,
            0x0d, 0x0e, 0x0f, 0x10, 0x11, 0x12, 0x13, 0x14,
            0x15, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c,
        ];
        let signing_key = SigningKey::from_bytes(&secret_bytes);
        let public_key = signing_key.verifying_key().to_bytes();
        (signing_key, public_key)
    }

    /// Create a valid signed manifest for testing.
    fn create_test_manifest(
        signing_key: &SigningKey,
        wasm_bytes: &[u8],
        capabilities: HashSet<SandboxCapability>,
    ) -> SandboxPluginManifest {
        let signature = signing_key.sign(wasm_bytes);
        SandboxPluginManifest {
            id: "test-plugin".to_string(),
            name: "Test Plugin".to_string(),
            version: 1,
            author: "test@example.com".to_string(),
            capabilities,
            signature: signature.to_bytes().to_vec(),
            min_tiger_version: "1.0.0".to_string(),
        }
    }

    // ========================================================================
    // Signature Verification Tests
    // ========================================================================

    #[test]
    fn test_verify_valid_signature() {
        let (signing_key, public_key) = test_keypair();
        let wasm_bytes = b"fake wasm binary content for testing";
        let caps = HashSet::from([SandboxCapability::ReadProfile]);
        let manifest = create_test_manifest(&signing_key, wasm_bytes, caps);

        let result = verify_manifest_signature(&manifest, wasm_bytes, &public_key);
        assert!(result.is_ok());
        assert_eq!(result.unwrap(), true);
    }

    #[test]
    fn test_verify_invalid_signature_wrong_data() {
        let (signing_key, public_key) = test_keypair();
        let wasm_bytes = b"original wasm content";
        let caps = HashSet::from([SandboxCapability::ReadProfile]);
        let manifest = create_test_manifest(&signing_key, wasm_bytes, caps);

        // Verify against different data
        let tampered_bytes = b"tampered wasm content";
        let result = verify_manifest_signature(&manifest, tampered_bytes, &public_key);
        assert!(result.is_ok());
        assert_eq!(result.unwrap(), false);
    }

    #[test]
    fn test_verify_invalid_signature_wrong_key() {
        let (signing_key, _public_key) = test_keypair();
        let wasm_bytes = b"some wasm content";
        let caps = HashSet::from([SandboxCapability::ModifyImei]);
        let manifest = create_test_manifest(&signing_key, wasm_bytes, caps);

        // Use a different public key
        let wrong_key: [u8; 32] = [
            0xff, 0xfe, 0xfd, 0xfc, 0xfb, 0xfa, 0xf9, 0xf8,
            0xf7, 0xf6, 0xf5, 0xf4, 0xf3, 0xf2, 0xf1, 0xf0,
            0xef, 0xee, 0xed, 0xec, 0xeb, 0xea, 0xe9, 0xe8,
            0xe7, 0xe6, 0xe5, 0xe4, 0xe3, 0xe2, 0xe1, 0xe0,
        ];
        // This may fail with an error (invalid key) or return false
        let result = verify_manifest_signature(&manifest, wasm_bytes, &wrong_key);
        // Either an error (invalid point) or Ok(false) is acceptable
        match result {
            Ok(valid) => assert!(!valid),
            Err(_) => {} // Invalid key bytes is also acceptable
        }
    }

    #[test]
    fn test_verify_signature_wrong_length() {
        let caps = HashSet::from([SandboxCapability::ReadProfile]);
        let manifest = SandboxPluginManifest {
            id: "bad-sig".to_string(),
            name: "Bad Sig Plugin".to_string(),
            version: 1,
            author: "test@example.com".to_string(),
            capabilities: caps,
            signature: vec![0u8; 32], // Wrong length (should be 64)
            min_tiger_version: "1.0.0".to_string(),
        };

        let public_key = [0u8; 32];
        let result = verify_manifest_signature(&manifest, b"data", &public_key);
        assert!(result.is_err());
    }

    #[test]
    fn test_verify_signature_empty() {
        let caps = HashSet::from([SandboxCapability::ReadProfile]);
        let manifest = SandboxPluginManifest {
            id: "empty-sig".to_string(),
            name: "Empty Sig Plugin".to_string(),
            version: 1,
            author: "test@example.com".to_string(),
            capabilities: caps,
            signature: vec![], // Empty signature
            min_tiger_version: "1.0.0".to_string(),
        };

        let public_key = [0u8; 32];
        let result = verify_manifest_signature(&manifest, b"data", &public_key);
        assert!(result.is_err());
    }

    // ========================================================================
    // Capability Checking Tests
    // ========================================================================

    #[test]
    fn test_check_capabilities_all_allowed() {
        let requested = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::ModifyImei,
        ]);
        let allowed = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::ModifyImei,
            SandboxCapability::ModifyMac,
        ]);

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_ok());
    }

    #[test]
    fn test_check_capabilities_subset_allowed() {
        let requested = HashSet::from([SandboxCapability::ReadProfile]);
        let allowed = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::ModifyImei,
            SandboxCapability::ModifyMac,
            SandboxCapability::RegisterHook,
        ]);

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_ok());
    }

    #[test]
    fn test_check_capabilities_one_denied() {
        let requested = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::NetworkAccess,
        ]);
        let allowed = HashSet::from([SandboxCapability::ReadProfile]);

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(err_msg.contains("NetworkAccess"));
        assert!(err_msg.contains("1 denied"));
    }

    #[test]
    fn test_check_capabilities_multiple_denied() {
        let requested = HashSet::from([
            SandboxCapability::NetworkAccess,
            SandboxCapability::FileRead,
            SandboxCapability::ModifyLocation,
        ]);
        let allowed = HashSet::from([SandboxCapability::ReadProfile]);

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(err_msg.contains("3 denied"));
    }

    #[test]
    fn test_check_capabilities_empty_requested() {
        let requested = HashSet::new();
        let allowed = HashSet::from([SandboxCapability::ReadProfile]);

        // Empty requested set should pass (no capabilities needed)
        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_ok());
    }

    #[test]
    fn test_check_capabilities_empty_allowed() {
        let requested = HashSet::from([SandboxCapability::ReadProfile]);
        let allowed = HashSet::new();

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_err());
    }

    #[test]
    fn test_check_capabilities_both_empty() {
        let requested: HashSet<SandboxCapability> = HashSet::new();
        let allowed: HashSet<SandboxCapability> = HashSet::new();

        let result = check_capabilities(&requested, &allowed);
        assert!(result.is_ok());
    }

    // ========================================================================
    // Capability Properties Tests
    // ========================================================================

    #[test]
    fn test_restricted_capabilities() {
        assert!(SandboxCapability::NetworkAccess.is_restricted());
        assert!(SandboxCapability::FileRead.is_restricted());
        assert!(!SandboxCapability::ReadProfile.is_restricted());
        assert!(!SandboxCapability::ModifyImei.is_restricted());
        assert!(!SandboxCapability::ModifyMac.is_restricted());
        assert!(!SandboxCapability::ModifyBuild.is_restricted());
        assert!(!SandboxCapability::ModifyLocation.is_restricted());
        assert!(!SandboxCapability::RegisterHook.is_restricted());
    }

    #[test]
    fn test_capability_descriptions_non_empty() {
        let all_caps = [
            SandboxCapability::ReadProfile,
            SandboxCapability::ModifyImei,
            SandboxCapability::ModifyMac,
            SandboxCapability::ModifyBuild,
            SandboxCapability::ModifyLocation,
            SandboxCapability::RegisterHook,
            SandboxCapability::NetworkAccess,
            SandboxCapability::FileRead,
        ];

        for cap in &all_caps {
            let desc = cap.description();
            assert!(!desc.is_empty(), "{:?} should have a non-empty description", cap);
        }
    }

    // ========================================================================
    // Resource Limits Tests
    // ========================================================================

    #[test]
    fn test_default_resource_limits() {
        let limits = ResourceLimits::default();
        assert_eq!(limits.max_memory_bytes, 16 * 1024 * 1024);
        assert_eq!(limits.max_memory_pages, 256);
        assert_eq!(limits.max_fuel, 1_000_000_000);
        assert_eq!(limits.epoch_deadline, 1);
        assert!(!limits.allow_network);
        assert!(!limits.allow_file_read);
        assert!(limits.file_read_whitelist.is_empty());
    }

    #[test]
    fn test_resource_limits_from_capabilities_basic() {
        let caps = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::ModifyImei,
        ]);
        let limits = ResourceLimits::from_capabilities(&caps);

        assert!(!limits.allow_network);
        assert!(!limits.allow_file_read);
        assert!(limits.file_read_whitelist.is_empty());
    }

    #[test]
    fn test_resource_limits_with_network_access() {
        let caps = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::NetworkAccess,
        ]);
        let limits = ResourceLimits::from_capabilities(&caps);

        assert!(limits.allow_network);
        assert!(!limits.allow_file_read);
    }

    #[test]
    fn test_resource_limits_with_file_read() {
        let caps = HashSet::from([
            SandboxCapability::ReadProfile,
            SandboxCapability::FileRead,
        ]);
        let limits = ResourceLimits::from_capabilities(&caps);

        assert!(!limits.allow_network);
        assert!(limits.allow_file_read);
        assert!(!limits.file_read_whitelist.is_empty());
        // Default whitelist should contain Tiger's data paths
        assert!(limits.file_read_whitelist.iter().any(|p| p.contains("com.tiger.mask")));
    }

    #[test]
    fn test_resource_limits_with_all_restricted() {
        let caps = HashSet::from([
            SandboxCapability::NetworkAccess,
            SandboxCapability::FileRead,
        ]);
        let limits = ResourceLimits::from_capabilities(&caps);

        assert!(limits.allow_network);
        assert!(limits.allow_file_read);
    }

    #[test]
    fn test_resource_limit_constants() {
        // Verify constants match spec requirements
        assert_eq!(MAX_MEMORY_BYTES, 16 * 1024 * 1024); // 16 MB
        assert_eq!(MAX_MEMORY_PAGES, 256); // 256 * 64 KiB = 16 MB
        assert_eq!(MAX_FUEL, 1_000_000_000); // 10^9
    }

    // ========================================================================
    // SandboxConfig Tests
    // ========================================================================

    #[test]
    fn test_default_sandbox_config() {
        let config = default_sandbox_config();
        assert_eq!(config.max_memory_bytes, 16 * 1024 * 1024);
        assert_eq!(config.max_fuel, 1_000_000_000);
        assert!(config.allowed_capabilities.is_empty());
    }

    #[test]
    fn test_default_sandbox_config_no_filesystem_no_network() {
        let config = default_sandbox_config();
        // Default config should not grant filesystem or network capabilities
        assert!(!config.allowed_capabilities.contains(&Capability::ModifyImei));
        assert!(!config.allowed_capabilities.contains(&Capability::ModifyMac));
        assert!(!config.allowed_capabilities.contains(&Capability::RegisterHook));
    }

    // ========================================================================
    // check_capability Tests
    // ========================================================================

    #[test]
    fn test_check_capability_present() {
        let caps = vec![Capability::ModifyImei, Capability::ModifyMac, Capability::RegisterHook];
        let result = check_capability(&caps, Capability::ModifyImei);
        assert!(result.is_ok());
    }

    #[test]
    fn test_check_capability_missing() {
        let caps = vec![Capability::ModifyImei, Capability::ModifyMac];
        let result = check_capability(&caps, Capability::RegisterHook);
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(err_msg.contains("RegisterHook"));
    }

    #[test]
    fn test_check_capability_empty_caps() {
        let caps: Vec<Capability> = vec![];
        let result = check_capability(&caps, Capability::ModifyImei);
        assert!(result.is_err());
    }

    #[test]
    fn test_check_capability_all_variants() {
        let all_caps = vec![
            Capability::ModifyImei,
            Capability::ModifyMac,
            Capability::ModifyBuild,
            Capability::ModifyLocation,
            Capability::ModifySim,
            Capability::RegisterHook,
            Capability::ReadDeviceDb,
            Capability::UseFingerprint,
            Capability::SendMessage,
            Capability::ReceiveMessage,
        ];
        for cap in &all_caps {
            let result = check_capability(&all_caps, cap.clone());
            assert!(result.is_ok(), "check_capability should pass for {:?}", cap);
        }
    }

    // ========================================================================
    // validate_manifest_capabilities Tests
    // ========================================================================

    #[test]
    fn test_validate_manifest_capabilities_all_permitted() {
        let manifest = PluginManifest {
            id: "test".to_string(),
            name: "Test Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities: vec![Capability::ModifyImei, Capability::ReadDeviceDb],
            signature: "00".repeat(64),
        };
        let user_perms = HashSet::from([
            Capability::ModifyImei,
            Capability::ReadDeviceDb,
            Capability::RegisterHook,
        ]);

        let result = validate_manifest_capabilities(&manifest, &user_perms);
        assert!(result.is_ok());
    }

    #[test]
    fn test_validate_manifest_capabilities_one_denied() {
        let manifest = PluginManifest {
            id: "test".to_string(),
            name: "Sneaky Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities: vec![Capability::ModifyImei, Capability::ModifyLocation],
            signature: "00".repeat(64),
        };
        let user_perms = HashSet::from([Capability::ModifyImei]);

        let result = validate_manifest_capabilities(&manifest, &user_perms);
        assert!(result.is_err());
        let err_msg = result.unwrap_err().to_string();
        assert!(err_msg.contains("Sneaky Plugin"));
        assert!(err_msg.contains("ModifyLocation"));
    }

    #[test]
    fn test_validate_manifest_capabilities_empty_manifest() {
        let manifest = PluginManifest {
            id: "test".to_string(),
            name: "No Caps Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities: vec![],
            signature: "00".repeat(64),
        };
        let user_perms = HashSet::from([Capability::ModifyImei]);

        // Empty manifest capabilities should always pass
        let result = validate_manifest_capabilities(&manifest, &user_perms);
        assert!(result.is_ok());
    }

    #[test]
    fn test_validate_manifest_capabilities_empty_user_perms() {
        let manifest = PluginManifest {
            id: "test".to_string(),
            name: "Needs Caps Plugin".to_string(),
            version: "1.0.0".to_string(),
            author: "test@example.com".to_string(),
            capabilities: vec![Capability::RegisterHook],
            signature: "00".repeat(64),
        };
        let user_perms: HashSet<Capability> = HashSet::new();

        let result = validate_manifest_capabilities(&manifest, &user_perms);
        assert!(result.is_err());
    }
}
