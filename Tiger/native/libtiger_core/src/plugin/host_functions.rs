//! Host functions exposed to WASM plugins (tigerdk ABI).
//!
//! These functions are registered with the Wasmtime linker and callable
//! from within WASM plugin code. They form the "tigerdk" ABI that plugins
//! use to interact with the Tiger runtime.
//!
//! Host functions:
//! - `tiger_get_profile()` → i32: Returns pointer to profile JSON in WASM memory
//! - `tiger_register_hook(class_ptr, method_ptr, handler_fn)` → i32: Register a hook
//! - `tiger_log(level, msg_ptr, msg_len)`: Write to Tiger log system
//! - `tiger_send_message(target_ptr, data_ptr, data_len)` → i32: Send inter-plugin message
//! - `tiger_get_field(field_ptr, field_len)` → i32: Get a specific profile field value
//! - `tiger_set_result(value_ptr, value_len)` → i32: Set hook return value
//! - `tiger_gen_imei(tac_ptr, tac_len)` → i32: Generate a valid IMEI
//! - `tiger_gen_mac(oui_ptr, oui_len)` → i32: Generate a valid MAC address
//!
//! Current implementation: stubs that log the call and return 0.
//! Full implementation requires JNI bridge integration (task 8.1+).

use anyhow::{Context, Result};
use wasmtime::{Caller, Linker};

/// State held per-plugin in the Wasmtime Store.
///
/// This is passed to host functions via `Caller<PluginState>` so they can
/// access plugin-specific context (ID, profile data, message bus handle, etc.).
#[derive(Debug, Clone, Default)]
pub struct PluginState {
    /// Plugin identifier for logging and message routing.
    pub plugin_id: String,
    /// Last result set by `tiger_set_result` (buffer for hook return values).
    pub last_result: Option<Vec<u8>>,
    /// Log entries captured during plugin execution (for testing/debugging).
    pub log_entries: Vec<LogEntry>,
}

/// A log entry captured from a plugin's `tiger_log` call.
#[derive(Debug, Clone)]
pub struct LogEntry {
    /// Log level: 0=TRACE, 1=DEBUG, 2=INFO, 3=WARN, 4=ERROR
    pub level: i32,
    /// Log message content.
    pub message: String,
}

/// Register all tigerdk host functions with the given Wasmtime linker.
///
/// After calling this, any WASM module instantiated through this linker
/// can import and call these functions from the `"tiger"` namespace.
///
/// # Arguments
/// * `linker` - The Wasmtime linker to register host functions with
///
/// # Returns
/// * `Ok(())` on success
/// * `Err(...)` if registration fails
pub fn register_host_functions(linker: &mut Linker<PluginState>) -> Result<()> {
    // tiger_get_profile() -> i32
    // Returns a pointer to the current profile JSON in WASM linear memory.
    // Stub: logs the call and returns 0 (null pointer).
    linker
        .func_wrap("tiger", "tiger_get_profile", |mut caller: Caller<'_, PluginState>| -> i32 {
            let state = caller.data_mut();
            state.log_entries.push(LogEntry {
                level: 1, // DEBUG
                message: format!("[{}] tiger_get_profile() called (stub)", state.plugin_id),
            });
            0 // Return null pointer (stub)
        })
        .context("Failed to register tiger_get_profile")?;

    // tiger_register_hook(class_ptr: i32, method_ptr: i32, handler_fn: i32) -> i32
    // Registers a hook handler for a Java class/method pair.
    // Stub: logs the call and returns 0 (success).
    linker
        .func_wrap(
            "tiger",
            "tiger_register_hook",
            |mut caller: Caller<'_, PluginState>, class_ptr: i32, method_ptr: i32, handler_fn: i32| -> i32 {
                let state = caller.data_mut();
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_register_hook(class_ptr={}, method_ptr={}, handler_fn={}) called (stub)",
                        state.plugin_id, class_ptr, method_ptr, handler_fn
                    ),
                });
                0 // Success (stub)
            },
        )
        .context("Failed to register tiger_register_hook")?;

    // tiger_log(level: i32, msg_ptr: i32, msg_len: i32)
    // Writes a log message from the plugin to the Tiger log system.
    // Stub: captures the log entry (reads message from WASM memory if possible).
    linker
        .func_wrap(
            "tiger",
            "tiger_log",
            |mut caller: Caller<'_, PluginState>, level: i32, msg_ptr: i32, msg_len: i32| {
                // Attempt to read the message from WASM linear memory
                let message = if let Some(memory) = caller.get_export("memory") {
                    if let Some(mem) = memory.into_memory() {
                        let data = mem.data(&caller);
                        let start = msg_ptr as usize;
                        let end = start + msg_len as usize;
                        if end <= data.len() {
                            String::from_utf8_lossy(&data[start..end]).to_string()
                        } else {
                            format!("<invalid memory range: {}..{}>", start, end)
                        }
                    } else {
                        "<memory export is not a memory>".to_string()
                    }
                } else {
                    format!("<no memory export, msg_ptr={}, msg_len={}>", msg_ptr, msg_len)
                };

                let state = caller.data_mut();
                state.log_entries.push(LogEntry { level, message });
            },
        )
        .context("Failed to register tiger_log")?;

    // tiger_send_message(target_plugin_ptr: i32, data_ptr: i32, data_len: i32) -> i32
    // Sends a message to another plugin via the message bus.
    // Stub: logs the call and returns 0 (success).
    linker
        .func_wrap(
            "tiger",
            "tiger_send_message",
            |mut caller: Caller<'_, PluginState>, target_plugin_ptr: i32, data_ptr: i32, data_len: i32| -> i32 {
                let state = caller.data_mut();
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_send_message(target_ptr={}, data_ptr={}, data_len={}) called (stub)",
                        state.plugin_id, target_plugin_ptr, data_ptr, data_len
                    ),
                });
                0 // Success (stub)
            },
        )
        .context("Failed to register tiger_send_message")?;

    // tiger_get_field(field_ptr: i32, field_len: i32) -> i32
    // Gets a specific profile field value by name.
    // Stub: logs the call and returns 0 (null/not found).
    linker
        .func_wrap(
            "tiger",
            "tiger_get_field",
            |mut caller: Caller<'_, PluginState>, field_ptr: i32, field_len: i32| -> i32 {
                let state = caller.data_mut();
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_get_field(field_ptr={}, field_len={}) called (stub)",
                        state.plugin_id, field_ptr, field_len
                    ),
                });
                0 // Not found / null (stub)
            },
        )
        .context("Failed to register tiger_get_field")?;

    // tiger_set_result(value_ptr: i32, value_len: i32) -> i32
    // Sets the hook return value (plugin writes modified value here).
    // Stub: reads the value from WASM memory and stores it in PluginState.
    linker
        .func_wrap(
            "tiger",
            "tiger_set_result",
            |mut caller: Caller<'_, PluginState>, value_ptr: i32, value_len: i32| -> i32 {
                // Attempt to read the result value from WASM memory
                let value = if let Some(memory) = caller.get_export("memory") {
                    if let Some(mem) = memory.into_memory() {
                        let data = mem.data(&caller);
                        let start = value_ptr as usize;
                        let end = start + value_len as usize;
                        if end <= data.len() {
                            Some(data[start..end].to_vec())
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                } else {
                    None
                };

                let state = caller.data_mut();
                state.last_result = value;
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_set_result(value_ptr={}, value_len={}) called (stub)",
                        state.plugin_id, value_ptr, value_len
                    ),
                });
                0 // Success (stub)
            },
        )
        .context("Failed to register tiger_set_result")?;

    // tiger_gen_imei(tac_ptr: i32, tac_len: i32) -> i32
    // Generates a valid IMEI using the given TAC (Type Allocation Code).
    // Stub: logs the call and returns 0 (pointer to generated IMEI in memory).
    linker
        .func_wrap(
            "tiger",
            "tiger_gen_imei",
            |mut caller: Caller<'_, PluginState>, tac_ptr: i32, tac_len: i32| -> i32 {
                let state = caller.data_mut();
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_gen_imei(tac_ptr={}, tac_len={}) called (stub)",
                        state.plugin_id, tac_ptr, tac_len
                    ),
                });
                0 // Null pointer (stub — full impl will write IMEI to WASM memory)
            },
        )
        .context("Failed to register tiger_gen_imei")?;

    // tiger_gen_mac(oui_ptr: i32, oui_len: i32) -> i32
    // Generates a valid MAC address using the given OUI prefix.
    // Stub: logs the call and returns 0 (pointer to generated MAC in memory).
    linker
        .func_wrap(
            "tiger",
            "tiger_gen_mac",
            |mut caller: Caller<'_, PluginState>, oui_ptr: i32, oui_len: i32| -> i32 {
                let state = caller.data_mut();
                state.log_entries.push(LogEntry {
                    level: 1,
                    message: format!(
                        "[{}] tiger_gen_mac(oui_ptr={}, oui_len={}) called (stub)",
                        state.plugin_id, oui_ptr, oui_len
                    ),
                });
                0 // Null pointer (stub — full impl will write MAC to WASM memory)
            },
        )
        .context("Failed to register tiger_gen_mac")?;

    Ok(())
}

// ============================================================================
// Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use wasmtime::{Engine, Module, Store};

    /// Create a Wasmtime engine with fuel consumption enabled.
    fn test_engine() -> Engine {
        let mut config = wasmtime::Config::new();
        config.wasm_threads(false);
        config.wasm_simd(true);
        config.consume_fuel(true);
        Engine::new(&config).expect("Failed to create test engine")
    }

    /// Minimal WASM module that imports all tiger host functions.
    fn wasm_importing_all_tiger_functions() -> Vec<u8> {
        wat::parse_str(
            r#"
            (module
                (import "tiger" "tiger_get_profile" (func $get_profile (result i32)))
                (import "tiger" "tiger_register_hook" (func $register_hook (param i32 i32 i32) (result i32)))
                (import "tiger" "tiger_log" (func $log (param i32 i32 i32)))
                (import "tiger" "tiger_send_message" (func $send_msg (param i32 i32 i32) (result i32)))
                (import "tiger" "tiger_get_field" (func $get_field (param i32 i32) (result i32)))
                (import "tiger" "tiger_set_result" (func $set_result (param i32 i32) (result i32)))
                (import "tiger" "tiger_gen_imei" (func $gen_imei (param i32 i32) (result i32)))
                (import "tiger" "tiger_gen_mac" (func $gen_mac (param i32 i32) (result i32)))
                (memory (export "memory") 1)
                (func (export "call_get_profile") (result i32)
                    call $get_profile
                )
                (func (export "call_register_hook") (result i32)
                    i32.const 100
                    i32.const 200
                    i32.const 1
                    call $register_hook
                )
                (func (export "call_log")
                    i32.const 2
                    i32.const 0
                    i32.const 5
                    call $log
                )
                (func (export "call_send_message") (result i32)
                    i32.const 0
                    i32.const 10
                    i32.const 20
                    call $send_msg
                )
                (func (export "call_get_field") (result i32)
                    i32.const 0
                    i32.const 5
                    call $get_field
                )
                (func (export "call_set_result") (result i32)
                    i32.const 0
                    i32.const 10
                    call $set_result
                )
                (func (export "call_gen_imei") (result i32)
                    i32.const 0
                    i32.const 8
                    call $gen_imei
                )
                (func (export "call_gen_mac") (result i32)
                    i32.const 0
                    i32.const 8
                    call $gen_mac
                )
            )
            "#,
        )
        .expect("Failed to compile WAT")
    }

    #[test]
    fn test_register_host_functions_succeeds() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        let result = register_host_functions(&mut linker);
        assert!(result.is_ok(), "register_host_functions should succeed: {:?}", result.err());
    }

    #[test]
    fn test_instantiate_module_with_host_functions() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "test-plugin".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module);
        assert!(instance.is_ok(), "Module instantiation should succeed: {:?}", instance.err());
    }

    #[test]
    fn test_tiger_get_profile_returns_zero() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "profile-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), i32>(&mut store, "call_get_profile")
            .unwrap();

        let result = func.call(&mut store, ()).unwrap();
        assert_eq!(result, 0, "Stub should return 0");

        // Verify log entry was created
        assert!(!store.data().log_entries.is_empty());
        assert!(store.data().log_entries[0].message.contains("tiger_get_profile"));
    }

    #[test]
    fn test_tiger_register_hook_returns_zero() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "hook-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), i32>(&mut store, "call_register_hook")
            .unwrap();

        let result = func.call(&mut store, ()).unwrap();
        assert_eq!(result, 0);
        assert!(store.data().log_entries.last().unwrap().message.contains("tiger_register_hook"));
    }

    #[test]
    fn test_tiger_log_captures_entry() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "log-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), ()>(&mut store, "call_log")
            .unwrap();

        func.call(&mut store, ()).unwrap();

        // Should have captured a log entry with level 2 (INFO)
        let entries = &store.data().log_entries;
        assert!(!entries.is_empty());
        assert_eq!(entries.last().unwrap().level, 2);
    }

    #[test]
    fn test_tiger_send_message_returns_zero() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "msg-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), i32>(&mut store, "call_send_message")
            .unwrap();

        let result = func.call(&mut store, ()).unwrap();
        assert_eq!(result, 0);
    }

    #[test]
    fn test_tiger_gen_imei_returns_zero() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "imei-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), i32>(&mut store, "call_gen_imei")
            .unwrap();

        let result = func.call(&mut store, ()).unwrap();
        assert_eq!(result, 0);
        assert!(store.data().log_entries.last().unwrap().message.contains("tiger_gen_imei"));
    }

    #[test]
    fn test_tiger_gen_mac_returns_zero() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "mac-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(1_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();
        let func = instance
            .get_typed_func::<(), i32>(&mut store, "call_gen_mac")
            .unwrap();

        let result = func.call(&mut store, ()).unwrap();
        assert_eq!(result, 0);
        assert!(store.data().log_entries.last().unwrap().message.contains("tiger_gen_mac"));
    }

    #[test]
    fn test_all_host_functions_callable_in_sequence() {
        let engine = test_engine();
        let mut linker: Linker<PluginState> = Linker::new(&engine);
        register_host_functions(&mut linker).unwrap();

        let wasm = wasm_importing_all_tiger_functions();
        let module = Module::new(&engine, &wasm).unwrap();

        let mut store = Store::new(
            &engine,
            PluginState {
                plugin_id: "sequence-test".to_string(),
                last_result: None,
                log_entries: Vec::new(),
            },
        );
        store.set_fuel(10_000_000).unwrap();

        let instance = linker.instantiate(&mut store, &module).unwrap();

        // Call all functions in sequence
        let funcs: Vec<&str> = vec![
            "call_get_profile",
            "call_register_hook",
            "call_send_message",
            "call_get_field",
            "call_set_result",
            "call_gen_imei",
            "call_gen_mac",
        ];

        for func_name in &funcs {
            let func = instance
                .get_typed_func::<(), i32>(&mut store, func_name)
                .unwrap();
            let result = func.call(&mut store, ()).unwrap();
            assert_eq!(result, 0, "{} should return 0", func_name);
        }

        // Also call tiger_log (void return)
        let log_func = instance
            .get_typed_func::<(), ()>(&mut store, "call_log")
            .unwrap();
        log_func.call(&mut store, ()).unwrap();

        // Verify all calls were logged
        assert_eq!(store.data().log_entries.len(), 8); // 7 i32-returning + 1 void
    }
}
