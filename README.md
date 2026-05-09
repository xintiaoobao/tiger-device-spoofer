<div align="center">

# 🐅 Tiger

**Advanced Android Device Identity Management Toolkit**

*A four-layer hybrid architecture combining Flutter, Kotlin, Rust, and a root daemon — engineered for uncompromising privacy and precision.*

[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://www.android.com)
[![Flutter](https://img.shields.io/badge/Flutter-3.22%2B-02569B?style=flat-square&logo=flutter&logoColor=white)](https://flutter.dev)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Rust](https://img.shields.io/badge/Rust-1.75%2B-000000?style=flat-square&logo=rust&logoColor=white)](https://www.rust-lang.org)
[![SDK 36](https://img.shields.io/badge/SDK-36-FF6B35?style=flat-square)](https://developer.android.com)
[![LOC](https://img.shields.io/badge/LOC-100K%2B-blueviolet?style=flat-square)]()

</div>

---

## ✨ Overview

Tiger is a next-generation device identity management toolkit for rooted Android devices. Built on a meticulously engineered four-layer hybrid architecture, it delivers comprehensive fingerprint spoofing, network privacy, and anti-detection capabilities across **Android 10 through 15+**.

```
╔═══════════════════════════════════════════════════════════════╗
║   Flutter UI         Material 3 · Riverpod · GoRouter         ║
╠═══════════════════════════════════════════════════════════════╣
║   Kotlin Platform    MethodChannel · Xposed · LSPosed         ║
╠═══════════════════════════════════════════════════════════════╣
║   Rust Native Core   JNI · Wasmtime · ring · ed25519-dalek    ║
╠═══════════════════════════════════════════════════════════════╣
║   tigerd Daemon      app_process · Unix Socket · Protobuf     ║
╚═══════════════════════════════════════════════════════════════╝
```

---

## 🚀 Key Features

<table>
<tr>
<td width="50%" valign="top">

### 🎭 Identity Spoofing
- **One-Key New Device** — Complete correlated fingerprint in < 500ms
- **10K+ Device Database** — Real device correlations for authentic fingerprints
- **OAID Multi-Manufacturer** — Huawei · OPPO · Vivo · Samsung · MSA · Honor
- **SIM & eSIM Mask** — MCC/MNC, phone, ICCID/IMSI, 5G NR bands
- **Build Fingerprint** — Luhn-valid IMEI, TAC-matched MAC OUI

</td>
<td width="50%" valign="top">

### 🛡️ Defense & Anti-Detection
- **MIUI / HyperOS Hooks** — SecurityCenter, MIUI Core, XMSF
- **App Hiding** — PackageManager / filesystem / process tiers
- **Anti-Debug** — ptrace / TracerPid / Frida / timing detection
- **Binary Integrity** — CRC32 .text verification with baseline
- **String Encryption** — Compile-time XOR via Rust procmacro
- **Privacy Sandbox** — Android 15 AttributionSource sanitization

</td>
</tr>
<tr>
<td width="50%" valign="top">

### 🌐 Network Privacy
- **Transparent Proxy** — ipt2socks + iptables REDIRECT
- **Per-App Routing** — Independent proxy per UID
- **Health Monitoring** — Detect failure < 10s, fail-closed DROP
- **SOCKS5 + HTTP** — RFC 1929 auth, Basic/Digest support
- **eBPF Monitor** — Kernel-level traffic fingerprinting
- **Network Replay** — HTTPS MITM with traffic templates

</td>
<td width="50%" valign="top">

### ⚙️ Core Infrastructure
- **Universal Root** — Magisk · KernelSU · KernelPatch · APatch
- **CA Cert Installer** — Android 7–15+ APEX bind-mount
- **Boot Persistence** — Foreground service + exponential backoff watchdog
- **MMKV Storage** — Multi-process mode, < 1ms cross-process reads
- **WASM Plugin Engine** — Wasmtime sandbox with Ed25519 verification
- **Risk Scoring** — WASM-based with eBPF runtime bonus

</td>
</tr>
</table>

---

## 🏗️ Architecture

Tiger runs simultaneously across **four coordinated processes**, each optimized for its layer's responsibilities:

```mermaid
graph TB
    subgraph "Tiger App Process"
        UI[Flutter UI]
        KP[Kotlin Platform]
        MMKV1[MMKV Multi-Process]
    end

    subgraph "Boot Process :boot"
        BG[BootGuard + Watchdog]
        CP[ConfigProvider]
        OAID[OAID Service]
        MMKV2[MMKV Shared]
    end

    subgraph "Root Daemon tigerd"
        TD[app_process + root]
        IPT[iptables Controller]
        EBPF[eBPF Loader]
        CERT[Cert Installer]
    end

    subgraph "Target App Process"
        XM[Xposed Hook Engine]
        RC[libtiger_core.so]
    end

    UI --> KP --> MMKV1
    KP -.->|MethodChannel| BG
    BG --> TD & OAID
    CP --> MMKV2
    CP -.->|ContentProvider| XM
    XM --> RC
    TD -.->|Unix Socket + Protobuf| KP
```

### Process Communication Matrix

| From → To | Mechanism | Purpose |
|-----------|-----------|---------|
| Flutter → Kotlin | MethodChannel (Pigeon) | UI ↔ Platform bridge |
| Kotlin → Rust | JNI | Fingerprint gen, crypto, scoring |
| Kotlin → tigerd | Unix socket + Protobuf | Root privileged ops |
| Xposed → ConfigProvider | ContentResolver | Hot-reload config |
| Target App → OAID Service | Binder (AIDL) | OAID interception |
| All processes → MMKV | mmap shared file | Config sharing |

---

## 🎯 Platform Compatibility

| Component | Support |
|-----------|---------|
| **Android Versions** | 10 (API 29) · 11 · 12 · 13 · 14 · 15+ (SDK 36) |
| **Root Frameworks** | Magisk · KernelSU · KernelPatch · APatch |
| **Hook Frameworks** | LSPosed · LSPosed_mod |
| **Architectures** | arm64-v8a (primary) · armv7 · x86_64 |
| **ROMs** | AOSP · MIUI · HyperOS · ColorOS · OneUI · HarmonyOS |

### Android 15 Ready
- ✅ `targetSdk 36` compliance
- ✅ 16KB page size alignment for native libraries
- ✅ `FOREGROUND_SERVICE_DATA_SYNC` permission
- ✅ APEX cert management (`/apex/com.android.conscrypt/cacerts/`)
- ✅ Privacy Sandbox hooks (`AttributionSource`, Topics API)
- ✅ `MATCH_ARCHIVED_PACKAGES` flag handling

---

## 🔬 Technology Stack

<div align="center">

| Layer | Stack |
|:-----:|:-----|
| **UI** | Flutter 3.22 · Dart 3.4 · Riverpod · GoRouter · Freezed · Material 3 |
| **Android** | Kotlin 2.0 · LSPosed API · Room · Protobuf Lite · MMKV · OkHttp |
| **Native** | Rust · Wasmtime · tokio · ring · ed25519-dalek · serde |
| **Daemon** | Kotlin (app_process) · Unix Domain Socket · Protobuf |
| **Build** | Gradle 8.5 · Cargo · Android NDK r26 · protoc |

</div>

---

## 📦 Project Structure

```
Tiger/
├── 📱 android/
│   ├── app/              # Flutter host + platform bridge + CrashReporter
│   ├── xposed/           # Xposed hook engine + all feature hooks
│   └── tigerd/           # Root daemon + Protobuf protocol handlers
│
├── 🎨 lib/               # Flutter UI (Dart)
│   └── features/         # Device Mask · SIM Mask · App Hide · Location ·
│                         # Network Proxy · Plugins · Diagnostics · Settings
│
├── 🦀 native/
│   ├── libtiger_core/    # Main Rust FFI library
│   ├── tiger_obfstr/     # Compile-time string encryption procmacro
│   ├── tigerdk/          # Plugin SDK for third-party WASM modules
│   └── tiger_secure_string/  # Zero-on-drop secure string wrapper
│
└── 📦 assets/            # Bundled ipt2socks binary, device DB, etc.
```

---

## ✅ Feature Matrix

<details>
<summary><b>Click to expand the full feature matrix</b></summary>

### Device & SIM
- [x] Brand, model, manufacturer, device, product fingerprint
- [x] IMEI with Luhn checksum + matching TAC
- [x] Android ID, serial number, Google Advertising ID
- [x] WiFi MAC with manufacturer-correlated OUI
- [x] Bluetooth MAC address
- [x] Build.FINGERPRINT canonical format
- [x] Dual-SIM with independent per-slot configuration
- [x] 5G NR band selection (n1–n261 including mmWave)
- [x] eSIM profile management with EID
- [x] Operator presets (35+ carriers across 9 regions)

### OAID Service
- [x] Huawei HMS OAID (`com.uodis.opendevice.OPENIDS_SERVICE`)
- [x] OPPO / OnePlus / Realme (`com.heytap.openid.OPEN_ID_SERVICE`)
- [x] Oplus StdID (`action.com.oplus.stdid.ID_SERVICE`)
- [x] MSA Mobile Security Alliance (`com.bun.msa.*`)
- [x] Samsung Device ID Service
- [x] Honor ID Service (`com.hihonor.id`)
- [x] Vivo ContentProvider intercept

### Location
- [x] Map-based coordinate picker
- [x] NMEA 0183 sentence simulation (GGA/RMC/GSV/GSA/VTG/GLL)
- [x] GPX route import with adjustable speed (0.1×–10×)
- [x] 8-direction joystick with variable speed
- [x] Movement path recording & playback
- [x] Geofence configuration with randomization
- [x] Floating window overlay

### Security Hardening
- [x] Anti-debug: ptrace self-test · `/proc/self/status` TracerPid · `/proc/self/wchan`
- [x] Anti-Frida: `/proc/self/maps` scan · port 27042 · inline hook detection
- [x] Binary integrity: CRC32 on `.text` section with periodic re-verification
- [x] Timing anomaly detection (10× calibrated baseline)
- [x] Compile-time string obfuscation with per-string XOR keys
- [x] `SecureString` with zero-on-drop semantics

### Storage & State
- [x] MMKV multi-process mode (replaces SharedPreferences)
- [x] Automatic SP → MMKV migration with verification
- [x] 7-day TTL risk score cache with version-code invalidation
- [x] CRC32 corruption detection and recovery

### Observability
- [x] Bugly SDK integration (Flutter + native + Xposed)
- [x] PII sanitization (UUID, IMEI, MAC, package names)
- [x] Batch upload ≤ 1MB per batch, 7-day / 10MB retention
- [x] HookTracer for real-time hook call inspection

</details>

---

## 🎨 Design Philosophy

> **Defense in depth.** No single layer should be the weakest link. Every identifier is derived deterministically from a cryptographic seed, every string is encrypted at compile time, every hook has a variant for each SDK level.

> **Performance is non-negotiable.** MMKV reads < 1ms. One-key device generation < 500ms. Watchdog health check every 5s. Config propagation to all hooks < 2s.

> **Root-framework agnostic.** Whether you run Magisk, KernelSU, KernelPatch, or APatch, Tiger detects and adapts. No manual framework selection required.

> **Forward compatible.** Built for Android 15 (SDK 36) from day one. 16KB page alignment. Privacy Sandbox hooks. APEX-aware certificate management.

---

## ⚠️ Responsible Use

Tiger is published for **educational purposes** and **security research**. It enables legitimate use cases including:

- Privacy research and anti-tracking studies
- Penetration testing with authorized scope
- Development & QA testing across heterogeneous device profiles
- Academic study of mobile fingerprinting techniques

Users are fully responsible for compliance with applicable laws, platform terms of service, and ethical guidelines. The authors assume no liability for misuse.

---

## 📄 License

License terms will be announced. Until then, all rights reserved.

---

<div align="center">

**Built with rigor. Engineered for precision.**

</div>
