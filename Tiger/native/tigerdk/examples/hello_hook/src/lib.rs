//! # Hello Hook — Example Tiger WASM Plugin
//!
//! This example demonstrates how to write a Tiger plugin that:
//! 1. Registers a hook on `TelephonyManager.getImei()`
//! 2. Generates a custom IMEI using Tiger's fingerprint tools
//! 3. Returns the generated IMEI instead of the real one
//!
//! ## Building
//!
//! ```bash
//! cargo build --target wasm32-unknown-unknown --release
//! ```
//!
//! ## Plugin Manifest (hello_hook.json)
//!
//! ```json
//! {
//!     "id": "com.example.hello-hook",
//!     "name": "Hello Hook",
//!     "version": "0.1.0",
//!     "author": "Tiger Team",
//!     "capabilities": ["ModifyImei", "RegisterHook", "UseFingerprint"],
//!     "signature": "<ed25519-signature-hex>"
//! }
//! ```

#![no_std]

use tigerdk::prelude::*;

// Declare plugin metadata and entry point
tiger_plugin! {
    name: "hello-hook",
    version: "0.1.0",
    init: plugin_init,
    destroy: plugin_destroy,
}

/// Plugin initialization — called when Tiger loads this plugin.
///
/// Here we register our IMEI hook and log a startup message.
fn plugin_init() -> i32 {
    // Log that we're starting up
    tiger_log!(Info, "Hello Hook plugin initializing...");

    // Register a hook on TelephonyManager.getImei(int)
    // When any app calls getImei(), our handler will be invoked.
    let result = tiger_hook! {
        class = "android.telephony.TelephonyManager",
        method = "getImei",
        params = ["int"],
        handler = imei_hook_handler,
    };

    match result {
        Ok(()) => {
            tiger_log!(Info, "IMEI hook registered successfully");
            0 // Success
        }
        Err(code) => {
            tiger_log!(Error, "Failed to register IMEI hook");
            code // Return error code
        }
    }
}

/// Plugin cleanup — called when Tiger unloads this plugin.
fn plugin_destroy() {
    tiger_log!(Info, "Hello Hook plugin unloading, goodbye!");
}

/// IMEI hook handler — intercepts TelephonyManager.getImei() calls.
///
/// This handler:
/// 1. Reads the current profile's IMEI value
/// 2. If available, returns the profile IMEI
/// 3. Otherwise, generates a new IMEI using a Samsung TAC
///
/// # ABI
/// This function is exported in the WASM function table and called by
/// the Tiger runtime when the hooked method is invoked.
#[no_mangle]
pub extern "C" fn imei_hook_handler(
    _method_name_ptr: *const u8,
    _method_name_len: u32,
    _args_ptr: *const u8,
    _args_len: u32,
    out_ptr: *mut u8,
    out_len: *mut u32,
) -> i32 {
    // First, try to get the IMEI from the current profile
    if let Some(profile_imei) = tiger_get_profile(b"device.imei") {
        // Find the actual length (look for null terminator or use full buffer)
        let mut len = 0u32;
        while (len as usize) < profile_imei.len() && profile_imei[len as usize] != 0 {
            len += 1;
        }

        if len > 0 {
            // Write the profile IMEI to the output buffer
            unsafe {
                let out_slice = core::slice::from_raw_parts_mut(out_ptr, len as usize);
                out_slice.copy_from_slice(&profile_imei[..len as usize]);
                *out_len = len;
            }
            tiger_log!(Debug, "Returning profile IMEI");
            return 1; // 1 = Replace
        }
    }

    // Fallback: generate a new IMEI using Samsung Galaxy S24 Ultra TAC
    let samsung_tac = b"35847631"; // Samsung TAC prefix
    if let Some(generated_imei) = tiger_gen_imei(samsung_tac) {
        unsafe {
            let out_slice = core::slice::from_raw_parts_mut(out_ptr, 15);
            out_slice.copy_from_slice(&generated_imei);
            *out_len = 15;
        }
        tiger_log!(Debug, "Returning generated IMEI");
        return 1; // 1 = Replace
    }

    // If all else fails, pass through (return original value)
    tiger_log!(Warn, "Could not generate IMEI, passing through");
    0 // 0 = Passthrough
}
