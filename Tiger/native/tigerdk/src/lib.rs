//! # tigerdk — Tiger Device Spoofer Plugin Developer SDK
//!
//! This crate provides the public API for writing WASM plugins that run inside
//! the Tiger Device Spoofer's sandboxed plugin engine.
//!
//! ## Overview
//!
//! Tiger plugins are compiled to `wasm32-unknown-unknown` and loaded by the
//! Tiger runtime (Wasmtime). Plugins can:
//!
//! - Register hooks on Java methods/fields to intercept and modify values
//! - Access the current device Profile (read-only)
//! - Use Tiger's fingerprint generation tools (IMEI, MAC, etc.)
//! - Log messages to the Tiger log system
//! - Communicate with other plugins via the message bus
//!
//! ## Quick Start
//!
//! ```rust,ignore
//! #![no_std]
//! use tigerdk::prelude::*;
//!
//! // Plugin entry point
//! tiger_plugin! {
//!     name: "my-plugin",
//!     version: "1.0.0",
//!     init: plugin_init,
//! }
//!
//! fn plugin_init() -> i32 {
//!     tiger_log!(Info, "My plugin loaded!");
//!
//!     // Register a hook on Build.MODEL
//!     tiger_hook! {
//!         class = "android.os.Build",
//!         field = "MODEL",
//!         handler = my_model_hook,
//!     };
//!
//!     0 // success
//! }
//!
//! fn my_model_hook(ctx: &HookContext) -> HookResult {
//!     HookResult::Replace(b"Custom Model")
//! }
//! ```
//!
//! ## Sandbox Restrictions
//!
//! Plugins run in a strict sandbox:
//! - No filesystem access
//! - No network access
//! - No direct memory access outside the WASM linear memory
//! - CPU fuel is limited (bounded execution time)
//! - Memory is capped at 16MB per plugin
//!
//! ## Compilation
//!
//! ```bash
//! cargo build --target wasm32-unknown-unknown --release
//! ```

#![no_std]
#![deny(unsafe_op_in_unsafe_fn)]

pub mod hook;
pub mod macros;
pub mod profile;

/// Prelude module — import everything you need with `use tigerdk::prelude::*`
pub mod prelude {
    pub use crate::hook::{HookContext, HookResult, HookType};
    pub use crate::profile::{DeviceProfile, FieldValue};
    pub use crate::{
        tiger_get_profile, tiger_hook_register, tiger_log_msg, tiger_send_msg,
    };
    pub use crate::{tiger_hook, tiger_field_hook, tiger_log, tiger_plugin};
}

// =============================================================================
// Host Function Declarations (imported from Tiger runtime)
// =============================================================================
//
// These are the raw FFI declarations for functions provided by the Tiger host.
// Plugin authors should prefer the safe wrappers and macros instead.
//
// In WASM, these become imports from the "tiger" module:
//   (import "tiger" "tiger_get_profile" (func ...))

#[link(wasm_import_module = "tiger")]
extern "C" {
    /// Get a profile field value by name.
    ///
    /// # Parameters
    /// - `field_name_ptr`: Pointer to UTF-8 field name in WASM memory
    /// - `field_name_len`: Length of the field name
    /// - `out_ptr`: Pointer to output buffer in WASM memory
    /// - `out_len`: Pointer to u32 that receives the actual output length
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 if field not found
    /// - -2 if output buffer too small (out_len set to required size)
    #[link_name = "tiger_get_profile"]
    fn __tiger_get_profile_field(
        field_name_ptr: *const u8,
        field_name_len: u32,
        out_ptr: *mut u8,
        out_len: *mut u32,
    ) -> i32;

    /// Register a hook handler for a Java class/method or field.
    ///
    /// # Parameters
    /// - `hook_def_ptr`: Pointer to serialized HookDefinition (JSON bytes)
    /// - `hook_def_len`: Length of the hook definition
    /// - `handler_fn_idx`: WASM function table index of the handler function
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 on invalid hook definition
    /// - -2 on capability denied
    #[link_name = "tiger_register_hook"]
    fn __tiger_register_hook(
        hook_def_ptr: *const u8,
        hook_def_len: u32,
        handler_fn_idx: u32,
    ) -> i32;

    /// Write a log message to the Tiger log system.
    ///
    /// # Parameters
    /// - `level`: Log level (0=TRACE, 1=DEBUG, 2=INFO, 3=WARN, 4=ERROR)
    /// - `msg_ptr`: Pointer to UTF-8 message in WASM memory
    /// - `msg_len`: Length of the message
    #[link_name = "tiger_log"]
    fn __tiger_log(level: u32, msg_ptr: *const u8, msg_len: u32);

    /// Send a message to another plugin via the message bus.
    ///
    /// # Parameters
    /// - `target_plugin_ptr`: Pointer to target plugin ID (UTF-8)
    /// - `target_len`: Length of target plugin ID
    /// - `msg_ptr`: Pointer to message payload
    /// - `msg_len`: Length of message payload
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 if target plugin not found
    /// - -2 if message bus full
    #[link_name = "tiger_send_message"]
    fn __tiger_send_message(
        target_plugin_ptr: *const u8,
        target_len: u32,
        msg_ptr: *const u8,
        msg_len: u32,
    ) -> i32;

    /// Generate a valid IMEI with the given TAC prefix.
    ///
    /// # Parameters
    /// - `tac_ptr`: Pointer to 8-digit TAC string
    /// - `tac_len`: Length of TAC (should be 8)
    /// - `out_ptr`: Pointer to output buffer (at least 15 bytes)
    /// - `out_len`: Pointer to u32 that receives actual length
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 on invalid TAC
    #[link_name = "tiger_gen_imei"]
    fn __tiger_gen_imei(
        tac_ptr: *const u8,
        tac_len: u32,
        out_ptr: *mut u8,
        out_len: *mut u32,
    ) -> i32;

    /// Generate a valid MAC address with the given OUI prefix.
    ///
    /// # Parameters
    /// - `oui_ptr`: Pointer to OUI string (e.g., "AA:BB:CC")
    /// - `oui_len`: Length of OUI string
    /// - `out_ptr`: Pointer to output buffer (at least 17 bytes)
    /// - `out_len`: Pointer to u32 that receives actual length
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 on invalid OUI
    #[link_name = "tiger_gen_mac"]
    fn __tiger_gen_mac(
        oui_ptr: *const u8,
        oui_len: u32,
        out_ptr: *mut u8,
        out_len: *mut u32,
    ) -> i32;

    /// Set the hook result value (the modified return value for the hooked method).
    ///
    /// # Parameters
    /// - `value_ptr`: Pointer to the result value bytes
    /// - `value_len`: Length of the result value
    ///
    /// # Returns
    /// - 0 on success
    #[link_name = "tiger_set_result"]
    fn __tiger_set_result(value_ptr: *const u8, value_len: u32) -> i32;

    /// Get a specific field from the hook context (method arguments, etc.).
    ///
    /// # Parameters
    /// - `field_ptr`: Pointer to field name
    /// - `field_len`: Length of field name
    /// - `out_ptr`: Pointer to output buffer
    /// - `out_len`: Pointer to u32 that receives actual length
    ///
    /// # Returns
    /// - 0 on success
    /// - -1 if field not found
    #[link_name = "tiger_get_field"]
    fn __tiger_get_field(
        field_ptr: *const u8,
        field_len: u32,
        out_ptr: *mut u8,
        out_len: *mut u32,
    ) -> i32;
}

// =============================================================================
// Safe Wrappers
// =============================================================================

/// Buffer size for profile field reads and other host function outputs.
const DEFAULT_BUF_SIZE: usize = 1024;

/// Get a profile field value by name.
///
/// Returns the field value as a byte slice, or `None` if not found.
///
/// # Example
/// ```rust,ignore
/// if let Some(model) = tiger_get_profile(b"build.model") {
///     // model is &[u8] containing the current Build.MODEL value
/// }
/// ```
pub fn tiger_get_profile(field_name: &[u8]) -> Option<[u8; DEFAULT_BUF_SIZE]> {
    let mut buf = [0u8; DEFAULT_BUF_SIZE];
    let mut out_len: u32 = DEFAULT_BUF_SIZE as u32;

    let result = unsafe {
        __tiger_get_profile_field(
            field_name.as_ptr(),
            field_name.len() as u32,
            buf.as_mut_ptr(),
            &mut out_len,
        )
    };

    if result == 0 {
        Some(buf)
    } else {
        None
    }
}

/// Register a hook handler with the Tiger runtime.
///
/// # Parameters
/// - `hook_def_json`: JSON-serialized hook definition
/// - `handler_fn_idx`: Function table index of the handler
///
/// # Returns
/// - `Ok(())` on success
/// - `Err(code)` on failure
pub fn tiger_hook_register(hook_def_json: &[u8], handler_fn_idx: u32) -> Result<(), i32> {
    let result = unsafe {
        __tiger_register_hook(
            hook_def_json.as_ptr(),
            hook_def_json.len() as u32,
            handler_fn_idx,
        )
    };

    if result == 0 {
        Ok(())
    } else {
        Err(result)
    }
}

/// Log a message to the Tiger log system.
///
/// # Parameters
/// - `level`: Log level (0=TRACE, 1=DEBUG, 2=INFO, 3=WARN, 4=ERROR)
/// - `msg`: Message bytes (UTF-8)
pub fn tiger_log_msg(level: u32, msg: &[u8]) {
    unsafe {
        __tiger_log(level, msg.as_ptr(), msg.len() as u32);
    }
}

/// Send a message to another plugin.
///
/// # Parameters
/// - `target_plugin_id`: Target plugin identifier
/// - `message`: Message payload bytes
///
/// # Returns
/// - `Ok(())` on success
/// - `Err(code)` on failure
pub fn tiger_send_msg(target_plugin_id: &[u8], message: &[u8]) -> Result<(), i32> {
    let result = unsafe {
        __tiger_send_message(
            target_plugin_id.as_ptr(),
            target_plugin_id.len() as u32,
            message.as_ptr(),
            message.len() as u32,
        )
    };

    if result == 0 {
        Ok(())
    } else {
        Err(result)
    }
}

/// Generate a valid IMEI with the given TAC (Type Allocation Code).
///
/// # Parameters
/// - `tac`: 8-digit TAC string (e.g., "35699311")
///
/// # Returns
/// - `Some(imei_bytes)` on success (15 ASCII digits)
/// - `None` on failure
pub fn tiger_gen_imei(tac: &[u8]) -> Option<[u8; 15]> {
    let mut buf = [0u8; 15];
    let mut out_len: u32 = 15;

    let result = unsafe {
        __tiger_gen_imei(tac.as_ptr(), tac.len() as u32, buf.as_mut_ptr(), &mut out_len)
    };

    if result == 0 {
        Some(buf)
    } else {
        None
    }
}

/// Generate a valid MAC address with the given OUI prefix.
///
/// # Parameters
/// - `oui`: OUI string (e.g., "AA:BB:CC")
///
/// # Returns
/// - `Some(mac_bytes)` on success (17 ASCII chars like "AA:BB:CC:DD:EE:FF")
/// - `None` on failure
pub fn tiger_gen_mac(oui: &[u8]) -> Option<[u8; 17]> {
    let mut buf = [0u8; 17];
    let mut out_len: u32 = 17;

    let result = unsafe {
        __tiger_gen_mac(oui.as_ptr(), oui.len() as u32, buf.as_mut_ptr(), &mut out_len)
    };

    if result == 0 {
        Some(buf)
    } else {
        None
    }
}

/// Set the hook result (modified return value).
///
/// Call this from within a hook handler to replace the original method's return value.
///
/// # Parameters
/// - `value`: The replacement value as bytes
///
/// # Returns
/// - `Ok(())` on success
/// - `Err(code)` on failure
pub fn tiger_set_result(value: &[u8]) -> Result<(), i32> {
    let result = unsafe {
        __tiger_set_result(value.as_ptr(), value.len() as u32)
    };

    if result == 0 {
        Ok(())
    } else {
        Err(result)
    }
}

/// Get a field from the current hook context.
///
/// # Parameters
/// - `field_name`: Name of the field to retrieve
///
/// # Returns
/// - `Some(buf)` containing the field value on success
/// - `None` if field not found
pub fn tiger_get_field(field_name: &[u8]) -> Option<[u8; DEFAULT_BUF_SIZE]> {
    let mut buf = [0u8; DEFAULT_BUF_SIZE];
    let mut out_len: u32 = DEFAULT_BUF_SIZE as u32;

    let result = unsafe {
        __tiger_get_field(
            field_name.as_ptr(),
            field_name.len() as u32,
            buf.as_mut_ptr(),
            &mut out_len,
        )
    };

    if result == 0 {
        Some(buf)
    } else {
        None
    }
}
