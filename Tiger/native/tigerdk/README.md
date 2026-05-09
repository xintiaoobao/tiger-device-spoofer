# tigerdk — Tiger Device Spoofer Plugin SDK

`tigerdk` is the official Rust SDK for writing WASM plugins for Tiger Device Spoofer.

## Features

- `#![no_std]` — Zero dependencies, minimal binary size
- Declarative macros for hook registration (`tiger_hook!`, `tiger_field_hook!`)
- Safe wrappers around host function imports
- Profile field access (read current spoofing configuration)
- Fingerprint generation tools (IMEI, MAC address)
- Inter-plugin messaging
- Structured logging

## Usage

Add to your `Cargo.toml`:

```toml
[dependencies]
tigerdk = { path = "path/to/tigerdk" }
```

Write your plugin:

```rust
#![no_std]
use tigerdk::prelude::*;

tiger_plugin! {
    name: "my-plugin",
    version: "1.0.0",
    init: init,
}

fn init() -> i32 {
    tiger_log!(Info, "Plugin loaded!");
    0
}
```

Build for WASM:

```bash
cargo build --target wasm32-unknown-unknown --release
```

## Documentation

See the full [Plugin Developer Guide](../../docs/plugin_dev_guide.md) for:
- Complete API reference
- Hook handler ABI specification
- Sandbox restrictions
- Signing and publishing workflow
- Examples and common pitfalls

## Examples

- [`hello_hook`](examples/hello_hook/) — Custom IMEI hook demonstration

## License

MIT
