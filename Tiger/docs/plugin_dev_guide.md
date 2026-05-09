# Tiger Plugin Developer Guide

## Overview

Tiger Device Spoofer supports a WASM-based plugin system that allows third-party developers to extend its functionality. Plugins run inside a sandboxed Wasmtime runtime with strict resource limits and capability-based access control.

This guide covers everything you need to write, build, sign, and publish Tiger plugins using the `tigerdk` SDK.

---

## Prerequisites

- **Rust toolchain** (stable, 1.75+)
- **wasm32-unknown-unknown target**: `rustup target add wasm32-unknown-unknown`
- **tiger-sign** tool (for signing plugins before distribution)

---

## Quick Start

### 1. Create a new plugin project

```bash
cargo new --lib my-tiger-plugin
cd my-tiger-plugin
```

### 2. Configure Cargo.toml

```toml
[package]
name = "my-tiger-plugin"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
tigerdk = { path = "path/to/tigerdk" }
# Or from registry once published:
# tigerdk = "0.1"

[profile.release]
opt-level = "z"
lto = true
codegen-units = 1
strip = true
panic = "abort"
```

### 3. Write your plugin

```rust
#![no_std]
use tigerdk::prelude::*;

tiger_plugin! {
    name: "my-plugin",
    version: "0.1.0",
    init: init,
}

fn init() -> i32 {
    tiger_log!(Info, "My plugin loaded!");

    // Register a hook on Build.MODEL field reads
    let _ = tiger_field_hook! {
        class = "android.os.Build",
        field = "MODEL",
        handler = model_hook,
    };

    0
}

#[no_mangle]
pub extern "C" fn model_hook(
    _method_name_ptr: *const u8,
    _method_name_len: u32,
    _args_ptr: *const u8,
    _args_len: u32,
    out_ptr: *mut u8,
    out_len: *mut u32,
) -> i32 {
    let custom_model = b"Pixel 9 Pro";
    unsafe {
        let out = core::slice::from_raw_parts_mut(out_ptr, custom_model.len());
        out.copy_from_slice(custom_model);
        *out_len = custom_model.len() as u32;
    }
    1 // Replace
}
```

### 4. Build

```bash
cargo build --target wasm32-unknown-unknown --release
```

Output: `target/wasm32-unknown-unknown/release/my_tiger_plugin.wasm`

### 5. Create plugin manifest

Create `my_tiger_plugin.json`:

```json
{
    "id": "com.yourname.my-tiger-plugin",
    "name": "My Tiger Plugin",
    "version": "0.1.0",
    "author": "Your Name",
    "capabilities": ["ModifyBuild", "RegisterHook"],
    "signature": ""
}
```

### 6. Sign the plugin

```bash
tiger-sign --key your-private-key.pem --wasm my_tiger_plugin.wasm --manifest my_tiger_plugin.json
```

This fills in the `signature` field with an Ed25519 signature of the WASM binary.

### 7. Install

Copy both `.wasm` and `.json` files to the Tiger plugin directory on device:
```
/data/data/com.tiger.mask/files/plugins/
```

Or use the Tiger app UI: Settings → Plugins → Install from file.

---

## API Reference

### Macros

#### `tiger_plugin!`

Declares plugin metadata and lifecycle functions.

```rust
tiger_plugin! {
    name: "plugin-id",        // Unique plugin identifier
    version: "1.0.0",         // Semantic version
    init: init_function,      // Called on load, returns i32 (0 = success)
    destroy: cleanup_fn,      // Optional: called on unload
}
```

#### `tiger_hook!`

Registers a hook on a Java method.

```rust
tiger_hook! {
    class = "android.telephony.TelephonyManager",
    method = "getImei",
    params = ["int"],           // Java parameter types
    handler = my_handler_fn,    // Handler function name
};
```

#### `tiger_field_hook!`

Registers a hook on a Java static field read.

```rust
tiger_field_hook! {
    class = "android.os.Build",
    field = "MODEL",
    handler = my_field_handler,
};
```

#### `tiger_log!`

Logs a message to the Tiger log system.

```rust
tiger_log!(Info, "Something happened");
tiger_log!(Error, "Something went wrong");
tiger_log!(Debug, "Debug details here");
```

Log levels: `Trace`, `Debug`, `Info`, `Warn`, `Error`

### Functions

#### `tiger_get_profile(field_name: &[u8]) -> Option<[u8; 1024]>`

Read a profile field value. Returns the raw bytes of the field value.

```rust
if let Some(buf) = tiger_get_profile(b"build.model") {
    // buf contains the model name (null-padded)
}
```

See `tigerdk::profile::fields` for all available field names.

#### `tiger_hook_register(hook_def_json: &[u8], handler_fn_idx: u32) -> Result<(), i32>`

Low-level hook registration. Prefer the `tiger_hook!` / `tiger_field_hook!` macros.

#### `tiger_log_msg(level: u32, msg: &[u8])`

Low-level log function. Prefer the `tiger_log!` macro.

#### `tiger_send_msg(target_plugin_id: &[u8], message: &[u8]) -> Result<(), i32>`

Send a message to another plugin via the message bus.

```rust
tiger_send_msg(b"com.other.plugin", b"hello from my plugin")?;
```

#### `tiger_gen_imei(tac: &[u8]) -> Option<[u8; 15]>`

Generate a valid IMEI with the given 8-digit TAC (Type Allocation Code).

```rust
let imei = tiger_gen_imei(b"35699311").unwrap();
// imei is 15 ASCII digits with valid Luhn checksum
```

#### `tiger_gen_mac(oui: &[u8]) -> Option<[u8; 17]>`

Generate a valid MAC address with the given OUI prefix.

```rust
let mac = tiger_gen_mac(b"AA:BB:CC").unwrap();
// mac is "AA:BB:CC:XX:YY:ZZ" format
```

#### `tiger_set_result(value: &[u8]) -> Result<(), i32>`

Set the hook return value. Alternative to writing directly to `out_ptr` in the handler.

#### `tiger_get_field(field_name: &[u8]) -> Option<[u8; 1024]>`

Get a field from the current hook context (e.g., method arguments).

### Types

#### `HookContext`

Provides structured access to hook invocation context:

```rust
pub struct HookContext {
    pub hook_type: HookType,       // MethodBefore, MethodAfter, FieldRead, FieldWrite
    pub class_name: [u8; 256],     // Target class
    pub member_name: [u8; 128],    // Method or field name
    pub args: [u8; 4096],          // Serialized arguments
    pub original_result: [u8; 4096], // Original return value (MethodAfter only)
    pub caller_package: [u8; 256], // Calling app package
}
```

#### `HookResult`

Return type for high-level hook handlers:

```rust
pub enum HookResult {
    Passthrough,                    // Don't modify
    Replace { data_ptr, data_len }, // Replace return value
    Skip,                           // Skip this hook invocation
    ThrowException { msg_ptr, msg_len }, // Throw exception
}
```

#### `HookType`

```rust
pub enum HookType {
    MethodBefore,  // Before method execution
    MethodAfter,   // After method execution
    FieldRead,     // Static field read
    FieldWrite,    // Static field write
}
```

#### `FieldValue`

Wrapper for profile field values with helper methods:

```rust
let field = FieldValue::empty();
field.as_str()   // -> Option<&str>
field.as_u32()   // -> Option<u32>
field.as_bool()  // -> Option<bool>
field.as_bytes() // -> &[u8]
```

---

## Profile Field Names

Use these constants from `tigerdk::profile::fields`:

| Constant | Field | Example Value |
|----------|-------|---------------|
| `BUILD_BRAND` | `build.brand` | "samsung" |
| `BUILD_MODEL` | `build.model` | "SM-G998B" |
| `BUILD_FINGERPRINT` | `build.fingerprint` | "samsung/..." |
| `BUILD_SERIAL` | `build.serial` | "R5CR30XXXXX" |
| `VERSION_SDK_INT` | `version.sdk_int` | "34" |
| `VERSION_RELEASE` | `version.release` | "14" |
| `IMEI` | `device.imei` | "356993100000015" |
| `MAC_WIFI` | `device.mac_wifi` | "AA:BB:CC:DD:EE:FF" |
| `ANDROID_ID` | `device.android_id` | "a1b2c3d4e5f6g7h8" |
| `SIM_OPERATOR` | `sim.operator` | "46000" |
| `DISPLAY_WIDTH` | `display.width` | "1440" |
| `DISPLAY_HEIGHT` | `display.height` | "3200" |
| `LOCATION_LAT` | `location.latitude` | "39.9042" |
| `LOCATION_LNG` | `location.longitude` | "116.4074" |
| `CPU_MODEL` | `hardware.cpu_model` | "Snapdragon 8 Gen 3" |
| `GPU_RENDERER` | `hardware.gpu_renderer` | "Adreno (TM) 750" |

---

## Hook Handler ABI

Hook handlers use the following C ABI signature:

```rust
#[no_mangle]
pub extern "C" fn my_handler(
    method_name_ptr: *const u8,  // UTF-8 method/field name
    method_name_len: u32,        // Length of name
    args_ptr: *const u8,         // JSON-serialized arguments
    args_len: u32,               // Length of arguments
    out_ptr: *mut u8,            // Output buffer for replacement value
    out_len: *mut u32,           // Output: actual length written
) -> i32;                        // 0=Passthrough, 1=Replace, 2=ThrowException
```

**Return codes:**
- `0` — Passthrough: don't modify the original behavior
- `1` — Replace: use the value written to `out_ptr`/`out_len`
- `2` — Throw: throw an exception with message at `out_ptr`/`out_len`

---

## Sandbox Restrictions

Plugins run in a strict Wasmtime sandbox:

| Resource | Limit |
|----------|-------|
| Memory | 16 MB per plugin |
| CPU | 10^9 fuel units per invocation |
| Filesystem | ❌ No access |
| Network | ❌ No access |
| Other plugins' memory | ❌ No direct access |
| Host JNI (non-whitelist) | ❌ Blocked |

**What plugins CAN do:**
- Read the current device Profile (read-only)
- Register hook handlers on Java methods/fields
- Use Tiger's IMEI/MAC generation tools
- Log messages
- Send/receive messages to other plugins via the message bus
- Access the DeviceDB (read-only, if capability granted)

**What plugins CANNOT do:**
- Access the filesystem
- Make network requests
- Read/write other plugins' memory
- Call arbitrary JNI functions
- Exceed memory or CPU limits

---

## Capabilities

Plugins must declare required capabilities in their manifest. The Tiger runtime enforces these at load time.

| Capability | Description |
|-----------|-------------|
| `ModifyImei` | Can modify IMEI values |
| `ModifyMac` | Can modify MAC addresses |
| `ModifyBuild` | Can modify Build.* fields |
| `ModifyLocation` | Can modify location data |
| `ModifySim` | Can modify SIM/carrier info |
| `RegisterHook` | Can register custom hook handlers |
| `ReadDeviceDb` | Can query the device database |
| `UseFingerprint` | Can use fingerprint generation tools |
| `SendMessage` | Can send inter-plugin messages |
| `ReceiveMessage` | Can receive inter-plugin messages |

If a plugin declares a capability that the user hasn't granted, the plugin will be rejected at load time.

---

## Signing & Publishing

All plugins must be signed with Ed25519 before they can be loaded by Tiger.

### Generate a signing key

```bash
tiger-sign keygen --output my-key.pem
```

### Sign a plugin

```bash
tiger-sign sign --key my-key.pem --wasm plugin.wasm --manifest plugin.json
```

### Verify a signature

```bash
tiger-sign verify --pubkey my-key.pub --wasm plugin.wasm --manifest plugin.json
```

### Publishing to Tiger Plugin Market

1. Sign your plugin with your developer key
2. Submit via the Tiger Plugin Market web portal
3. Tiger team reviews for security and compliance
4. Once approved, plugin appears in the in-app market

---

## Common Pitfalls

### 1. Forgetting `#![no_std]`

Plugins MUST be `#![no_std]`. The standard library is not available in the WASM sandbox. If you need allocations, use a no_std allocator like `wee_alloc` or `dlmalloc`.

### 2. Buffer overflow in hook handlers

Always check buffer sizes before writing to `out_ptr`. The output buffer has a fixed size provided by the runtime.

### 3. Infinite loops

The runtime enforces fuel limits. If your plugin runs out of fuel, it will be terminated. Avoid unbounded loops.

### 4. Missing capabilities

If your plugin tries to call a host function it doesn't have capability for, the call will fail with error code -2. Declare all needed capabilities in your manifest.

### 5. Large WASM binaries

Keep your plugin small. Use `opt-level = "z"`, enable LTO, and strip symbols. Plugins over 1MB may be rejected by the market.

### 6. Panics in `#![no_std]`

Without std, panics will abort the WASM instance. Use `Result` types and handle errors gracefully.

---

## Examples

### Replace Build.MODEL

```rust
#![no_std]
use tigerdk::prelude::*;

tiger_plugin! {
    name: "custom-model",
    version: "1.0.0",
    init: init,
}

fn init() -> i32 {
    let _ = tiger_field_hook! {
        class = "android.os.Build",
        field = "MODEL",
        handler = model_handler,
    };
    0
}

#[no_mangle]
pub extern "C" fn model_handler(
    _: *const u8, _: u32, _: *const u8, _: u32,
    out_ptr: *mut u8, out_len: *mut u32,
) -> i32 {
    let model = b"Pixel 9 Pro XL";
    unsafe {
        core::ptr::copy_nonoverlapping(model.as_ptr(), out_ptr, model.len());
        *out_len = model.len() as u32;
    }
    1
}
```

### Custom IMEI with TAC from profile

```rust
#![no_std]
use tigerdk::prelude::*;

tiger_plugin! {
    name: "smart-imei",
    version: "1.0.0",
    init: init,
}

fn init() -> i32 {
    let _ = tiger_hook! {
        class = "android.telephony.TelephonyManager",
        method = "getImei",
        params = ["int"],
        handler = imei_handler,
    };
    0
}

#[no_mangle]
pub extern "C" fn imei_handler(
    _: *const u8, _: u32, _: *const u8, _: u32,
    out_ptr: *mut u8, out_len: *mut u32,
) -> i32 {
    // Generate IMEI with Xiaomi TAC
    if let Some(imei) = tiger_gen_imei(b"86388003") {
        unsafe {
            core::ptr::copy_nonoverlapping(imei.as_ptr(), out_ptr, 15);
            *out_len = 15;
        }
        return 1;
    }
    0 // Passthrough on failure
}
```

### Inter-plugin communication

```rust
#![no_std]
use tigerdk::prelude::*;

tiger_plugin! {
    name: "message-sender",
    version: "1.0.0",
    init: init,
}

fn init() -> i32 {
    // Send a greeting to another plugin
    let _ = tiger_send_msg(
        b"com.example.receiver-plugin",
        b"{\"action\":\"sync\",\"data\":\"hello\"}",
    );
    0
}
```

---

## Debugging

### Viewing plugin logs

In Tiger app: Settings → Developer → Plugin Logs

Or via ADB:
```bash
adb logcat -s TigerPlugin
```

### Testing locally

You can test your plugin logic with standard Rust tests before compiling to WASM:

```rust
#[cfg(test)]
mod tests {
    #[test]
    fn test_my_hook_logic() {
        // Test your hook logic with mock data
        let input = b"original_value";
        let mut output = [0u8; 256];
        let mut out_len = 0u32;

        let result = super::my_handler(
            b"getImei".as_ptr(), 7,
            input.as_ptr(), input.len() as u32,
            output.as_mut_ptr(), &mut out_len,
        );

        assert_eq!(result, 1); // Should replace
        assert!(out_len > 0);
    }
}
```

### Using HookTracer

Enable HookTracer in Tiger app to see real-time hook invocations, including your plugin's hooks. This helps verify your hooks are being triggered correctly.

---

## Version Compatibility

| tigerdk version | Tiger app version | Notes |
|----------------|-------------------|-------|
| 0.1.x | 1.0.0+ | Initial release |

The tigerdk ABI is versioned. Tiger will reject plugins compiled against incompatible ABI versions.
