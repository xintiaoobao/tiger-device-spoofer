# Tiger Device Spoofer

Advanced Android device identity management toolkit with a four-layer hybrid architecture.

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│  Flutter UI (Material 3 + Riverpod + GoRouter)              │
├─────────────────────────────────────────────────────────────┤
│  Kotlin Platform Layer (MethodChannel + Xposed Module)      │
├─────────────────────────────────────────────────────────────┤
│  Rust Native Core (libtiger_core.so via JNI)                │
├─────────────────────────────────────────────────────────────┤
│  tigerd Root Daemon (app_process + Unix domain socket)      │
└─────────────────────────────────────────────────────────────┘
```

## Components

- **Flutter UI** — Device Mask, SIM Mask, App Hide, Location Mask, Network Proxy, Plugin Engine, Diagnostics, Settings
- **Kotlin / Xposed Module** — Hook engine with LSPosed integration, ConfigProvider, OAID service (multi-manufacturer)
- **Rust Native Core** — Fingerprint generation (10K+ device DB), WASM plugin engine (Wasmtime), risk scoring, crypto, anti-debug
- **tigerd** — Root daemon handling iptables/eBPF/filesystem/certificate operations via Protobuf socket protocol

## Features

- **OAID Spoofing** — Huawei / OPPO / Vivo / Samsung / MSA / Honor AIDL service impersonation
- **One-Key Device Identity** — Single-tap correlated fingerprint generation (< 500ms)
- **Multi Root Framework** — Magisk / KernelSU / KernelPatch / APatch unified abstraction
- **System CA Installer** — Android 7-15+ with APEX support
- **Boot Persistence** — Foreground service with watchdog + exponential backoff
- **MMKV Storage** — Cross-process multi-process mode (replaces SharedPreferences)
- **Native Security** — Compile-time string encryption, anti-debug (ptrace/tracer-pid/Frida), CRC32 integrity
- **Risk Scoring** — WASM-based engine with eBPF endpoint detection bonus
- **SOCKS5/HTTP Proxy** — ipt2socks integration with per-app routing and health monitoring
- **Android 15 Ready** — SDK 36 compatibility, 16KB page alignment, Privacy Sandbox hooks
- **MIUI / HyperOS** — Conditional hooks for `com.miui.securitycenter`, `com.miui.core`, `com.xiaomi.xmsf`
- **Crash Reporting** — Bugly SDK with PII sanitization and batch upload

## Tech Stack

| Layer | Technologies |
|-------|--------------|
| UI | Flutter 3.22+, Dart 3.4+, Riverpod 2.5, GoRouter 14, Freezed |
| Android | Kotlin 2.0, LSPosed API, Room, Protobuf Lite, MMKV, OkHttp |
| Native | Rust, Wasmtime, JNI, tokio, ring, ed25519-dalek |
| Daemon | Kotlin (app_process), Unix domain socket, Protobuf |
| Build | Gradle 8.5+, Cargo, Android NDK |

## Project Structure

```
Tiger/
├── android/              # Android modules
│   ├── app/              # Main Flutter host app + platform bridge
│   ├── xposed/           # Xposed/LSPosed hook module
│   └── tigerd/           # Root daemon module
├── lib/                  # Flutter / Dart sources
├── native/libtiger_core/ # Rust native core
└── assets/               # Bundled binaries (ipt2socks, etc.)
```

## Requirements

- Android 10+ (API 29+)
- Rooted device with Magisk / KernelSU / KernelPatch / APatch
- LSPosed or compatible Xposed framework
- Flutter SDK 3.22+
- Rust 1.75+ with `aarch64-linux-android` target
- Android NDK r26+

## Status

Tiger 2.0 implementation complete across all four layers with 50+ major feature components. See `.kiro/specs/tiger-2-upgrade/` for detailed requirements, design, and task tracking.

## Disclaimer

This project is published for educational and security research purposes. Use responsibly and in compliance with all applicable laws and platform terms of service.

## License

TBD
