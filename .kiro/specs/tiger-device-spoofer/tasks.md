# Implementation Plan: Tiger Device Spoofer

## Overview

This implementation plan breaks down the Tiger Device Spoofer into incremental coding tasks across all layers: Rust Core (libtiger_core.so), Kotlin Platform Layer, Xposed Module, Root Daemon (tigerd), Flutter UI, and tigerdk SDK. Each task builds on previous steps, with property-based tests validating correctness properties from the design document.

**Languages:** Rust (native core + tigerdk), Kotlin (Android platform + Xposed + tigerd), Dart/Flutter (UI), C (eBPF programs), JavaScript (WebView injection scripts)

## Tasks

- [x] 1. Project scaffolding and core interfaces
  - [x] 1.1 Initialize Rust workspace and libtiger_core crate structure
    - Create `native/libtiger_core/Cargo.toml` with dependencies: `jni`, `aes-gcm`, `sm-crypto`, `argon2`, `ring`, `wasmtime`, `ort` (ONNX), `rusqlite`, `proptest`, `chacha20`, `rand`, `chrono`, `serde`, `serde_json`, `ed25519-dalek`, `hkdf`, `hmac`, `sha2`
    - Create module structure: `src/lib.rs`, `src/jni_bridge.rs`, `src/fingerprint/mod.rs`, `src/crypto/mod.rs`, `src/plugin/mod.rs`, `src/ai/mod.rs`, `src/device_db/mod.rs`, `src/nmea/mod.rs`, `src/cloud/mod.rs`
    - Define core trait interfaces: `FingerprintGenerator`, `CryptoEngine`, `PluginEngine`, `AiValidator`, `DeviceDatabase`, `NmeaGenerator`
    - Configure cross-compilation target `aarch64-linux-android` in `.cargo/config.toml`
    - _Requirements: 2.10, 9.1, 8.1, 10.1_

  - [x] 1.2 Initialize Kotlin Android project structure with Gradle modules
    - Create Gradle multi-module project: `:app` (Flutter host), `:xposed` (Xposed module), `:tigerd` (root daemon)
    - Configure `build.gradle.kts` for each module with Kotlin 2.0+, minSdk=29, targetSdk=35
    - Add dependencies: LSPosed API, Room, Protobuf, Kotlin Coroutines, Kotlin Serialization
    - Create package structure: `com.tiger.mask.*` (app), `com.tiger.xposed.*` (xposed), `com.tiger.tigerd.*` (daemon)
    - Define shared data models: `TigerProfile`, `DeviceConfig`, `SimConfig`, `LocationConfig`, `PerAppRule` as Kotlin data classes with `@Serializable`
    - _Requirements: 1.1, 12.1_

  - [x] 1.3 Initialize Flutter project structure with feature-based architecture
    - Create Flutter project with `lib/` structure: `core/`, `features/`, `shared/`
    - Set up Riverpod for state management, GoRouter for navigation, Freezed for immutable models
    - Create `core/platform/method_channel.dart` with `TigerPlatformBridge` class defining all method signatures
    - Create `core/platform/native_bridge.dart` for FFI to libtiger_core
    - Set up l10n with zh_CN, zh_TW, en, ja, ko locales
    - Configure Material 3 theme in `core/theme/`
    - _Requirements: 34.1, 34.2_

  - [x] 1.4 Define Protobuf schema for tigerd IPC protocol
    - Create `android/tigerd/src/main/proto/tigerd.proto` with message definitions for all command types: `TigerdCommand`, `TigerdResponse`, `CmdType` enum
    - Define messages: `IptablesAddRequest`, `IptablesDelRequest`, `EbpfLoadRequest`, `FsCopyRequest`, `WmSizeRequest`, `VpnStartRequest`, `MockCleanRequest`
    - Generate Kotlin Protobuf classes via Gradle plugin
    - _Requirements: 7.1, 7.7_

  - [x] 1.5 Create Room database schema and migrations
    - Create `ProfileDatabase` with tables: `profiles`, `schedule_rules`, `plugins`, `hook_traces_export`, `replay_templates`, `boot_events`, `onekey_calls`
    - Define DAOs: `ProfileDao`, `ScheduleDao`, `PluginDao`, `TraceDao`, `ReplayDao`
    - Create DeviceDB SQLite schema with `device_fingerprints` table and FTS5 index
    - _Requirements: 1.1, 1.6, 28.1, 28.4_

- [x] 2. Checkpoint - Ensure project compiles and all modules link correctly
  - Ensure all tests pass, ask the user if questions arise.

- [x] 3. Rust Core - Cryptography module
  - [x] 3.1 Implement AES-256-GCM encryption/decryption
    - Create `src/crypto/aes_gcm.rs` with `encrypt(key, plaintext) -> (ciphertext, nonce)` and `decrypt(key, ciphertext, nonce) -> plaintext`
    - Use `aes-gcm` crate with 12-byte nonce, 16-byte auth tag
    - Implement HKDF-SHA256 key derivation for sub-keys: `profile_enc`, `profile_mac`, `export_enc`, `config_ipc`
    - _Requirements: 9.1_

  - [x] 3.2 Implement SM4-GCM (国密) encryption/decryption
    - Create `src/crypto/sm4_gcm.rs` with same interface as AES module
    - Implement SM4-GCM using `smcrypto` crate
    - Implement KDF-SM3 for key derivation in Chinese crypto mode
    - _Requirements: 9.5_

  - [x] 3.3 Implement SM2 signature and SM3 hash
    - Create `src/crypto/sm2.rs` for SM2 sign/verify
    - Create `src/crypto/sm3.rs` for SM3 hash
    - _Requirements: 9.5_

  - [x] 3.4 Implement HMAC-SHA256 and HMAC-SM3
    - Create `src/crypto/hmac.rs` with dual-mode HMAC (SHA256 for international, SM3 for Chinese mode)
    - Implement `hmac(key, data) -> tag` and `hmac_verify(key, data, tag) -> bool`
    - _Requirements: 9.3_

  - [x] 3.5 Implement Argon2id KDF and key hierarchy
    - Create `src/crypto/argon2.rs` with `derive_key(password, salt, config) -> [u8; 32]`
    - Implement hardware-bound root key derivation from device serial + Keystore callback
    - Implement cloud sync key derivation: `Argon2id(passphrase, salt, t=3, m=64MB, p=4)`
    - _Requirements: 9.4, 25.1_

  - [x] 3.6 Implement CryptoEngine facade with mode switching
    - Create `src/crypto/mod.rs` with `CryptoEngine` struct supporting `CryptoMode::International` and `CryptoMode::Chinese`
    - Implement unified `encrypt`, `decrypt`, `hmac`, `sign`, `verify` methods that dispatch to correct algorithm
    - Implement `.tiger` file format: Magic("TIGR") + Version + Flags + Salt + Nonce + Ciphertext + Tag + HMAC
    - _Requirements: 9.1, 9.5, 1.8_

  - [x]* 3.7 Write property test for encryption round-trip (P3)
    - **Property 3: Encryption Round-Trip** — For any plaintext P, `decrypt(encrypt(P, key), key) == P`
    - Test both AES-256-GCM and SM4-GCM modes with random plaintexts (0..10000 bytes)
    - **Validates: Requirements 9.1, 9.5**

  - [x]* 3.8 Write property test for HMAC tamper detection (P4)
    - **Property 4: HMAC Tamper Detection** — Modifying any byte of encrypted data must cause HMAC verification to fail
    - Generate random data, compute HMAC, flip random bits, verify HMAC rejects
    - **Validates: Requirements 9.3**


- [x] 4. Rust Core - Fingerprint generation and DeviceDB
  - [x] 4.1 Implement DeviceDB SQLite wrapper with FTS5 search
    - Create `src/device_db/sqlite.rs` with `DeviceDatabase` struct wrapping `rusqlite`
    - Implement `query_matching(constraints)`, `find_by_model(query)`, `random_device()`, `model_exists(brand, model)`
    - Implement FTS5 full-text search by brand/model/year/screen size
    - Bundle `device_db.sqlite` (10K+ entries) as embedded asset
    - _Requirements: 28.1, 28.4, 10.3_

  - [x] 4.2 Implement DeviceDB differential update with Ed25519 verification
    - Create `src/device_db/sync.rs` with `check_update()`, `apply_delta(delta_bytes, signature)`
    - Implement Ed25519 signature verification using `ed25519-dalek` crate
    - Parse differential update format: added/modified/deleted entries
    - _Requirements: 28.2, 28.6_

  - [x] 4.3 Implement IMEI generator with Luhn checksum and TAC matching
    - Create `src/fingerprint/imei.rs` with `generate_imei(tac: &str) -> String`
    - TAC (8 digits) from DeviceDB real device, SNR (6 digits) random, check digit via Luhn
    - Implement `luhn_verify(imei: &str) -> bool` and `luhn_checksum(partial: &str) -> u8`
    - _Requirements: 2.4, 10.2_

  - [x] 4.4 Implement MAC address generator with real OUI prefixes
    - Create `src/fingerprint/mac.rs` with `generate_mac(oui: &str) -> String`
    - OUI (3 bytes) from DeviceDB, NIC (3 bytes) random, locally-administered bit = 0
    - Validate OUI format: `XX:XX:XX`
    - _Requirements: 2.5, 10.4_

  - [x] 4.5 Implement Build.FINGERPRINT formatter and serial generator
    - Create `src/fingerprint/build_fp.rs` with `format_fingerprint(device_entry) -> String`
    - Format: `{brand}/{product}/{device}:{version}/{id}/{incremental}:{type}/{tags}`
    - Create `src/fingerprint/serial.rs` with pattern-based serial generation
    - _Requirements: 10.1_

  - [x] 4.6 Implement correlated fingerprint generator (FingerprintGenerator)
    - Create `src/fingerprint/generator.rs` with `FingerprintGenerator::generate(constraints) -> CorrelatedFingerprint`
    - Query DeviceDB for matching device → generate all correlated fields (IMEI, MAC, serial, android_id, gsf_id, drm_id)
    - Implement `validate_consistency(fp)` to verify cross-field coherence
    - Generate sensor profile, display params, camera specs from DeviceDB entry
    - _Requirements: 2.10, 10.1, 10.3, 10.5_

  - [x]* 4.7 Write property test for IMEI Luhn validity (P2)
    - **Property 2: IMEI Luhn Validity** — Every generated IMEI must pass Luhn checksum validation and be exactly 15 digits
    - Use proptest with random 8-digit TAC strings
    - **Validates: Requirements 10.2**

  - [x]* 4.8 Write property test for fingerprint consistency (P1)
    - **Property 1: Fingerprint Consistency** — For any generated Profile, Build.FINGERPRINT prefix matches brand, IMEI TAC matches model, MAC OUI is valid for brand
    - Generate 1000 random profiles, verify cross-field consistency via DeviceDB lookup
    - **Validates: Requirements 2.10, 10.1, 10.5**

- [x] 5. Rust Core - AI Validator and NMEA generator
  - [x] 5.1 Implement AI Validator with ONNX Runtime
    - Create `src/ai/validator.rs` with `AiValidator::validate(fp) -> ValidationResult { score: u8, suspicious_fields: Vec<String> }`
    - Load embedded `model.onnx` via `ort` crate
    - Implement feature extraction: brand_id, model_year, sdk_version, screen resolution, density, cpu_cores, ram, consistency flags
    - Implement rule-based checks: SDK vs device year, resolution vs model, sensor count vs model
    - _Requirements: 10.6, 10.7_

  - [x] 5.2 Implement NMEA sentence generator (GPGGA, GPRMC, GPGSV, GPGSA)
    - Create `src/nmea/generator.rs` with functions: `generate_gpgga`, `generate_gprmc`, `generate_gpgsv`, `generate_gpgsa`, `generate_glgsv`, `generate_gngga`
    - Implement `decimal_to_dm(degrees) -> String` for lat/lng conversion
    - Implement `nmea_checksum(body) -> u8` (XOR of all bytes between $ and *)
    - Generate satellite constellation data consistent with geographic position
    - _Requirements: 6.3_

  - [x] 5.3 Implement cell tower data generator correlated to lat/lng
    - Create `src/nmea/cell_gen.rs` with `generate_cell_info(lat, lng, operator) -> Vec<CellInfo>`
    - Generate CellIdentity (MCC/MNC/LAC/CID) and CellSignalStrength consistent with location
    - Support LTE, NR (5G), GSM cell types
    - _Requirements: 6.4_

  - [x] 5.4 Implement WiFi scan result generator correlated to lat/lng
    - Create `src/nmea/wifi_gen.rs` with `generate_wifi_scan(lat, lng) -> Vec<WifiAp>`
    - Generate BSSID with valid OUI, reasonable RSSI (-30 to -90 dBm), diverse SSIDs
    - Ensure WiFi APs are geographically plausible for the spoofed location
    - _Requirements: 6.5_

  - [x]* 5.5 Write property test for NMEA checksum validity (P10)
    - **Property 10: NMEA Checksum Validity** — Every generated NMEA sentence must have a valid XOR checksum
    - Generate 10000 NMEA sentences of all types, verify checksum for each
    - **Validates: Requirements 6.3**

- [x] 6. Rust Core - WASM Plugin Engine
  - [x] 6.1 Implement Wasmtime runtime initialization and plugin loading
    - Create `src/plugin/runtime.rs` with `PluginEngine::new()` configuring Wasmtime: no threads, SIMD enabled, fuel consumption, epoch interruption
    - Implement `load_plugin(wasm_bytes, manifest) -> Result<()>`: signature verification, capability check, module compilation, store creation with fuel limit
    - Implement `unload_plugin(plugin_id)`: terminate instance, release resources, unregister hooks
    - _Requirements: 8.1, 8.2_

  - [x] 6.2 Implement plugin sandbox and capability enforcement
    - Create `src/plugin/sandbox.rs` with `Capability` enum and enforcement logic
    - Implement resource limits: memory (16MB per plugin), fuel (10^9 instructions), no filesystem, no network
    - Reject plugin load if declared capabilities don't match user permissions
    - _Requirements: 8.4, 8.7_

  - [x] 6.3 Implement host functions (tigerdk ABI) exposed to WASM plugins
    - Create `src/plugin/host_functions.rs` with Wasmtime linker registrations
    - Implement: `tiger_get_profile()`, `tiger_register_hook()`, `tiger_log()`, `tiger_send_message()`, `tiger_get_field()`, `tiger_set_result()`, `tiger_gen_imei()`, `tiger_gen_mac()`
    - _Requirements: 8.3_

  - [x] 6.4 Implement plugin message bus for inter-plugin communication
    - Create `src/plugin/message_bus.rs` with `MessageBus` struct
    - Implement async serialized message passing between plugins (no direct memory access)
    - _Requirements: 8.6_

  - [x] 6.5 Implement hot-swap atomic plugin replacement
    - Create `src/plugin/hot_swap.rs` with `HookSlot` struct using `AtomicPtr<dyn HookHandler>`
    - Implement CAS-based handler swap with in-flight call tracking (`AtomicU64` reference count)
    - Implement bounded spin wait with rollback on timeout (10ms deadline)
    - _Requirements: 8.5, 30.1, 30.2_

  - [x]* 6.6 Write property test for hot-reload atomicity (P7)
    - **Property 7: Hot-Reload Atomicity** — During hot-reload, every hook invocation executes either entirely old or entirely new logic
    - Concurrent stress test: 100 threads calling hook while hot-reload executes, verify no mixed state
    - **Validates: Requirements 30.2**

  - [x]* 6.7 Write property test for plugin sandbox isolation (P8)
    - **Property 8: Plugin Sandbox Isolation** — A WASM plugin cannot access memory outside sandbox, filesystem, or network
    - Load malicious test plugin attempting escape (OOB memory, file open, socket connect), verify all denied
    - **Validates: Requirements 8.4**

- [x] 7. Checkpoint - Ensure all Rust core tests pass
  - Ensure all tests pass, ask the user if questions arise.


- [x] 8. Rust Core - JNI bridge and cloud sync
  - [x] 8.1 Implement JNI bridge for Kotlin ↔ Rust FFI
    - Create `src/jni_bridge.rs` with `#[no_mangle] extern "system"` functions for all Kotlin-callable APIs
    - Implement JNI type conversions: `jstring` ↔ `&str`, `jbyteArray` ↔ `&[u8]`, `jobject` ↔ struct
    - Register native methods: `generateFingerprint`, `validateFingerprint`, `encrypt`, `decrypt`, `hmac`, `loadPlugin`, `unloadPlugin`, `hotSwapPlugin`, `generateNmea`, `searchDeviceDb`, `updateDeviceDb`
    - _Requirements: 2.10, 9.1, 8.1_

  - [x] 8.2 Implement E2E cloud sync protocol in Rust
    - Create `src/cloud/e2e_sync.rs` with `CloudSyncEngine` struct
    - Implement: `derive_master_key(passphrase, salt)`, `derive_data_key(master_key, profile_id)`, `encrypt_for_upload(profile_json)`, `decrypt_from_download(blob)`
    - Implement auth: `HMAC(auth_key, timestamp)` for server authentication
    - _Requirements: 25.1, 25.2, 25.3_

  - [x] 8.3 Implement vector clock for conflict detection
    - Create `src/cloud/vector_clock.rs` with `VectorClock` struct: `Map<DeviceId, u64>`
    - Implement `increment(device_id)`, `merge(other)`, `dominates(other) -> bool`, `conflicts_with(other) -> bool`
    - _Requirements: 25.5_

  - [x] 8.4 Implement random data generator templates (contacts, SMS, call log)
    - Create `src/random_data/mod.rs` with template engine for generating fake user data
    - Implement name templates (家人/同事/客户/快递员 categories), phone number generation (130-189 segments)
    - Implement SMS templates (验证码/快递通知/账单/营销/订单), call log generation with correlated phone numbers
    - _Requirements: 16.1, 16.2, 16.3, 16.6_

- [x] 9. Kotlin Platform Layer - Core services
  - [x] 9.1 Implement RustBridge JNI wrapper
    - Create `com.tiger.mask.native.RustBridge` class with `System.loadLibrary("tiger_core")`
    - Define `external fun` declarations matching all JNI exports from libtiger_core
    - Implement error handling: JNI exceptions → Kotlin Result types
    - _Requirements: 2.10, 9.1_

  - [x] 9.2 Implement RootFrameworkDetector
    - Create `com.tiger.mask.root.RootFrameworkDetector` with `detect() -> RootInfo`
    - Detect Magisk (check `/data/adb/magisk`, `magisk --version`), KernelSU (`/data/adb/ksud`, `ksud --version`), APatch (`/data/adb/apd`)
    - Detect Zygisk availability, Shamiko presence, LSPosed installation and version
    - Find `su` binary path for each framework
    - _Requirements: 12.1, 12.2_

  - [x] 9.3 Implement TigerdClient (Unix domain socket client)
    - Create `com.tiger.mask.root.TigerdClient` with `LocalSocket` connection to `tigerd`
    - Implement `send(command: TigerdCommand) -> TigerdResponse` with Protobuf serialization
    - Implement connection pooling, retry logic, and timeout handling
    - _Requirements: 7.1, 3.4_

  - [x] 9.4 Implement ProfileRepository with encrypted storage
    - Create `com.tiger.mask.data.ProfileRepository` with CRUD operations
    - Implement: `create`, `load`, `update`, `delete`, `duplicate`, `activate`, `getActive`, `listAll`
    - All profile data encrypted via RustBridge crypto before Room persistence
    - Implement `.tiger` file export/import with HMAC verification
    - _Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9_

  - [x] 9.5 Implement ModuleConfigProvider (ContentProvider for Xposed IPC)
    - Create `com.tiger.mask.config.ModuleConfigProvider` in `:boot` process
    - Implement `call()` method with caller signature verification (SHA-256 cert hash check)
    - Implement methods: `getConfig(targetPkg)`, `invalidateCache`, `getHookTracerState`
    - Encrypt config payload before returning, include nonce + HMAC
    - Notify ContentObserver on profile change for Xposed module cache invalidation
    - _Requirements: 1.2, 9.2_

  - [x] 9.6 Implement TigerMethodChannel (Flutter ↔ Kotlin bridge)
    - Create `com.tiger.mask.bridge.TigerMethodChannel` implementing `MethodChannel.MethodCallHandler`
    - Route all Flutter platform calls to appropriate services: ProfileRepository, RustBridge, TigerdClient, ScheduleExecutor, CloudSyncManager
    - Handle async operations with coroutines, return results via `MethodChannel.Result`
    - _Requirements: 1.1, 2.10, 7.1_

- [x] 10. Kotlin Platform Layer - Boot and automation services
  - [x] 10.1 Implement BootGuard (BootReceiver + foreground service)
    - Create `com.tiger.mask.boot.BootReceiver` handling: `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `USER_PRESENT`, `CONNECTIVITY_CHANGE`, `MY_PACKAGE_REPLACED`, `POWER_CONNECTED`, `POWER_DISCONNECTED`
    - Create `com.tiger.mask.boot.BootNotifyService` as foreground service (dataSync type) in `:boot` process
    - Implement tigerd health check every 30 seconds, auto-restart on crash
    - Display notification with active Profile name + status
    - Implement event ring buffer (max 1000 entries) for boot event logging
    - _Requirements: 22.1, 22.2, 22.3, 22.4, 22.5, 22.6_

  - [x] 10.2 Implement ScheduleExecutor (cron + event triggers)
    - Create `com.tiger.mask.schedule.ScheduleExecutor` with `ScheduleRule`, `Trigger`, `Action` sealed classes
    - Implement cron parser for `分 时 日 月 周` syntax with second precision
    - Implement event triggers: WiFi SSID connect (NetworkCallback), location geofence, battery level, charging state
    - Use `AlarmManager.setExactAndAllowWhileIdle` for Doze-safe scheduling
    - Record trigger results (success/failure/reason) to Room database
    - _Requirements: 26.1, 26.2, 26.3, 26.4, 26.5_

  - [x] 10.3 Implement CloudSyncManager
    - Create `com.tiger.mask.cloud.CloudSyncManager` wrapping Rust E2E sync engine
    - Implement: `setupSync(passphrase)`, `uploadProfile(id)`, `downloadProfile(id)`, `checkConflicts()`, `resolveConflict()`
    - Implement selective sync (per-profile granularity) and "local-first" mode
    - Use OkHttp for REST API calls with HMAC auth headers
    - _Requirements: 25.1, 25.2, 25.3, 25.4, 25.5, 25.6, 25.7_

  - [x] 10.4 Implement OneKeyProvider (external ContentProvider API)
    - Create `com.tiger.mask.onekey.OneKeyProvider` with authority `content://com.tiger.mask.onekey`
    - Implement methods: `execute`, `backup`, `restore`, `s5_start`, `s5_stop`, `switch_profile`, `randomize_location`, `clean_mock`, `generate_mock`, `get_status`
    - Implement caller UID whitelist (Tasker, Automate, shell UID 2000)
    - Execute in independent FlutterEngine with 10-minute timeout
    - Show progress notification during execution
    - _Requirements: 24.1, 24.2, 24.3, 24.4, 24.5_

  - [x] 10.5 Implement CertInstaller with Root framework module generation
    - Create `com.tiger.mask.cert.CertInstaller` with `installToSystem(certBytes)`, `removeCert(hash)`, `listInstalled()`
    - Calculate subject hash for `[hash].0` naming
    - Route through tigerd for root file operations
    - Generate Magisk/KSU/APatch module for persistence (module.prop + system overlay + post-fs-data.sh for Android 14+ APEX bind mount)
    - _Requirements: 23.1, 23.2, 23.3, 23.4, 23.5_

- [x] 11. Checkpoint - Ensure Kotlin platform layer compiles and unit tests pass
  - Ensure all tests pass, ask the user if questions arise.


- [x] 12. Root Daemon (tigerd) - Core implementation
  - [x] 12.1 Implement tigerd main entry and Unix socket server
    - Create `com.tiger.tigerd.Main` with `@JvmStatic fun main()` entry point
    - Create `LocalServerSocket("tigerd")` with permission 0660
    - Implement client connection handling: verify peer UID matches Tiger_App, parse Protobuf command, dispatch to handler, return response
    - Implement multi-threaded request handling with thread pool
    - _Requirements: 7.1, 12.2_

  - [x] 12.2 Implement IptablesHandler (per-UID proxy rules)
    - Create `com.tiger.tigerd.handlers.IptablesHandler` with `add()` and `delete()` methods
    - Implement SOCKS5 proxy: start `ipt2socks` process, iptables OUTPUT + owner UID match + REDIRECT
    - Implement HTTP/HTTPS proxy: iptables REDIRECT for ports 80/443
    - Implement DNS redirect: UDP/53 DNAT to custom DNS server
    - Implement fail-closed: REJECT rule for direct connections when proxy is down
    - Implement proxy chain: sequential proxy setup
    - Implement bypass list: skip proxy for specified CIDR ranges
    - Create TIGER_PROXY chain for clean rule management
    - _Requirements: 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.9_

  - [x] 12.3 Implement EbpfHandler (traffic monitoring)
    - Create `com.tiger.tigerd.handlers.EbpfHandler` with `load()`, `unload()`, `getStats()`
    - Load eBPF program via `bpftool prog load` to `/sys/fs/bpf/tiger_traffic_{uid}`
    - Attach to cgroup: `bpftool cgroup attach` for egress/ingress
    - Read traffic stats from BPF maps: bytes/packets/connections/destination distribution
    - _Requirements: 7.7_

  - [x] 12.4 Implement FsHandler (file system operations)
    - Create `com.tiger.tigerd.handlers.FsHandler` with `copy()`, `delete()`, `bindMount()`
    - Implement cert installation: copy to `/system/etc/security/cacerts/` or APEX path
    - Implement bind mount for Android 14+ APEX cacerts
    - Set proper permissions (644, root:root) on installed files
    - _Requirements: 23.2, 23.5_

  - [x] 12.5 Implement WmHandler (display resolution control)
    - Create `com.tiger.tigerd.handlers.WmHandler` with `setSize()`, `setDensity()`, `reset()`
    - Execute `wm size {W}x{H}`, `wm density {DPI}`, `wm size reset`, `wm density reset`
    - _Requirements: 3.4, 3.5_

  - [x] 12.6 Implement VpnHandler and MockCleanerHandler
    - Create `com.tiger.tigerd.handlers.VpnHandler` with `start()`, `stop()` using `IConnectivityManager.startLegacyVpn` reflection
    - Create `com.tiger.tigerd.handlers.MockCleanerHandler` with `cleanContacts()`, `cleanSms()`, `cleanCallLog()`, `backupDatabase()`
    - Implement dual-path cleaning: ContentResolver delete + sqlite3 direct
    - Implement backup to `/sdcard/Tiger/backups/[timestamp]/` before destructive ops
    - Handle PRAGMA constraint failures with `ignore_check_constraints=1` fallback
    - _Requirements: 7.8, 15.1, 15.2, 15.3, 15.4, 15.5, 15.6_

  - [x] 12.7 Create eBPF traffic monitor program (C)
    - Create `native/ebpf/traffic_monitor.c` with BPF program for per-UID traffic stats
    - Track: bytes sent/received, packet count, connection count, destination IP distribution
    - Compile with `clang -target bpf -O2` for arm64
    - _Requirements: 7.7_

- [x] 13. Xposed Module - Entry point and configuration
  - [x] 13.1 Implement Xposed Main entry (IXposedHookLoadPackage + IXposedHookZygoteInit)
    - Create `com.tiger.xposed.Main` implementing both interfaces
    - In `initZygote`: call `NativeHookBridge.initMapsFilter()` for earliest /proc/self/maps filtering
    - In `handleLoadPackage`: fetch config from ConfigProvider, check whitelist, register hooks per per-app rules
    - Implement conditional hook registration based on `PerAppRule` category toggles
    - Always install: DetectionEvasionHook, IntegrityBypassHook, HoneyPotHook
    - Optional: BiometricBypassHook (only if per-app enabled), HookTracerBridge (if tracer enabled)
    - Register WASM plugin hooks via PluginHookBridge
    - _Requirements: 11.1, 11.2, 11.3, 14.1_

  - [x] 13.2 Implement ConfigBridge (config reader from ContentProvider)
    - Create `com.tiger.xposed.bridge.ConfigBridge` with `fetchConfig(pkg) -> ConfigPayload?`
    - Query `content://com.tiger.mask.config` via ContentResolver
    - Decrypt received payload using shared transport key
    - Verify HMAC integrity
    - Cache config in-memory `ConcurrentHashMap`, refresh on ContentObserver notification
    - _Requirements: 1.2, 9.2_

  - [x] 13.3 Implement HotSwappableHook base class
    - Create `com.tiger.xposed.util.HotSwappableHook` extending `XC_MethodHook`
    - Use `AtomicReference<HookHandler>` for CAS-based handler replacement
    - Integrate HookTracer: if enabled, write trace entry on before/after
    - _Requirements: 30.1, 30.2_

- [x] 14. Xposed Module - Device and display hooks
  - [x] 14.1 Implement DeviceMaskHook (Build.*, SystemProperties, identifiers)
    - Create `com.tiger.xposed.hooks.DeviceMaskHook` with `install(lpparam, config)`
    - Set all Build.* static fields (30+ fields): BRAND, MODEL, MANUFACTURER, PRODUCT, DEVICE, HARDWARE, BOARD, DISPLAY, FINGERPRINT, SERIAL, HOST, ID, TAGS, TYPE, TIME, BOOTLOADER, RADIO, USER, CPU_ABI, SUPPORTED_ABIS, VERSION.SDK_INT, VERSION.RELEASE, VERSION.SECURITY_PATCH, VERSION.INCREMENTAL, VERSION.CODENAME, VERSION.BASE_OS
    - Hook `SystemProperties.get()` for `ro.build.*`, `ro.product.*`, `ro.hardware.*`, `ro.bootloader.*`, `ro.boot.*`, `persist.sys.*`, `gsm.*`, `ril.*`, `net.*`, `ro.serialno`
    - Hook `Settings.Secure.getString()` for ANDROID_ID
    - Hook `TelephonyManager.getImei()`, `getDeviceId()`, `getMeid()` for all slots
    - Hook `NetworkInterface.getHardwareAddress()`, `WifiInfo.getMacAddress()`, `BluetoothAdapter.getAddress()`
    - Hook `MediaDrm.getPropertyByteArray("deviceUniqueId")` for Widevine DRM ID
    - Hook GSF content provider query for GSF ID
    - Hook `Build.getSerial()`
    - _Requirements: 2.1, 2.2, 2.3, 2.4, 2.5, 2.6, 2.7, 2.9_

  - [x] 14.2 Implement FileReadInterceptor (proc/sys file spoofing)
    - Create `com.tiger.xposed.util.FileReadInterceptor` with path-based interception
    - Hook `FileInputStream` constructor to intercept reads to: `/proc/self/maps`, `/proc/self/smaps`, `/sys/class/net/wlan0/address`, `/sys/class/net/eth0/address`, `/proc/meminfo`, `/proc/cpuinfo`
    - For `/proc/self/maps`: read real content, filter xposed/magisk/tiger lines, write to temp pipe, redirect read
    - For `/sys/class/net/*/address`: return spoofed MAC
    - For `/proc/meminfo` and `/proc/cpuinfo`: return spoofed hardware info
    - _Requirements: 2.8, 14.3, 18.2, 18.3_

  - [x] 14.3 Implement DisplayHooks (resolution, density, refresh rate)
    - Create `com.tiger.xposed.hooks.DisplayHooks` with hooks for:
    - `DisplayMetrics`: widthPixels, heightPixels, density, densityDpi, scaledDensity, xdpi, ydpi
    - `Display`: getSize(), getRealSize(), getMetrics(), getRealMetrics(), getCurrentWindowMetrics(), getRotation()
    - `Display`: getRefreshRate(), getSupportedRefreshRates(), getMode()
    - `DisplayManagerService.getLogicalDensityDpi()` via reflection
    - _Requirements: 3.1, 3.2, 3.3, 3.6, 3.7_

- [x] 15. Xposed Module - SIM, location, and app hiding hooks
  - [x] 15.1 Implement SimMaskHook (TelephonyManager, SubscriptionManager, 5G NR)
    - Create `com.tiger.xposed.hooks.SimMaskHook` hooking all TelephonyManager methods: getSimOperator, getSimOperatorName, getSimCountryIso, getSimSerialNumber, getSubscriberId, getLine1Number, getNetworkOperator, getNetworkOperatorName, getNetworkCountryIso, getNetworkType, getDataNetworkType, getVoiceNetworkType, getPhoneType, getSimState, getGroupIdLevel1
    - Hook `SubscriptionManager.getActiveSubscriptionInfoList()` to return spoofed SubscriptionInfo objects
    - Support dual-SIM: independent values per slot
    - Hook `TelephonyManager.getSignalStrength()`, `getAllCellInfo()` for 5G NR / LTE / GSM data
    - Hook `EuiccManager.getEid()` for eSIM spoofing
    - Hook 5G NR specific: NR Band, SSB Index, gNB ID, RSRP-SS, RSRQ-SS, SINR-SS
    - Hook `TelephonyRegistry.notifySignalStrengthForPhoneId` / `notifyServiceStateForPhoneId`
    - _Requirements: 4.1, 4.2, 4.3, 4.4, 4.5, 4.6, 4.7, 4.8_

  - [x] 15.2 Implement LocationMaskHook (GPS + GNSS + NMEA + Cell + WiFi)
    - Create `com.tiger.xposed.hooks.LocationMaskHook` with four-source consistent spoofing
    - Hook `LocationManager`: getLastKnownLocation, requestLocationUpdates, requestSingleUpdate → return spoofed Location with lat/lng/alt/speed/bearing/accuracy/elapsedRealtimeNanos
    - Hook `GnssStatus.Callback`: push 8+ simulated satellites with azimuth/elevation/cn0/svid/constellation
    - Hook `OnNmeaMessageListener`: inject NMEA sentences from Rust nmea_gen (GPGGA/GPRMC/GPGSV/GPGSA/GLGSV/GNGGA with valid checksums)
    - Hook `TelephonyManager.getAllCellInfo()` / `getCellLocation()`: return cell towers correlated to spoofed lat/lng
    - Hook `WifiManager.getScanResults()`: return WiFi APs correlated to spoofed location
    - Ensure all 4 sources within 50m consistency
    - _Requirements: 6.1, 6.2, 6.3, 6.4, 6.5, 6.8_

  - [x] 15.3 Implement AppHideHook (multi-layer package hiding)
    - Create `com.tiger.xposed.hooks.AppHideHook` with 5 hiding layers
    - Layer 1 (PackageManager): Hook getInstalledPackages, getInstalledApplications, getPackageInfo, getApplicationInfo, resolveActivity, resolveService, queryIntentActivities, queryIntentServices, queryIntentReceivers, queryContentProviders, getPackageUid, checkPermission → filter hidden packages from results
    - Layer 2 (File System): Hook `File.exists()`, `File.canRead()`, `FileInputStream` for paths matching `/data/app/[hidden]*`, `/data/data/[hidden]`, `/data/user/0/[hidden]`, `/data/user_de/0/[hidden]` → return false/ENOENT
    - Layer 3 (Process): Hook `/proc/` directory listing to filter PIDs of hidden packages
    - Layer 4 (ActivityManager): Hook `getRunningAppProcesses()`, `getRunningServices()` → filter hidden
    - Layer 5 (ServiceManager): Hook `listServices()` → filter hidden app services
    - Default hidden: com.tiger.mask, LSPosed Manager, Magisk Manager, KernelSU Manager, APatch Manager
    - _Requirements: 5.1, 5.2, 5.3, 5.4, 5.5, 5.6, 5.7_

  - [x]* 15.4 Write property test for AppHide completeness (P5)
    - **Property 5: Hook Completeness (AppHide)** — If package X is in hidden_apps, then for all PM query methods, X must not appear in results
    - Instrument all PackageManager methods, query with hidden package, assert absence in every result
    - **Validates: Requirements 5.1**

  - [x]* 15.5 Write property test for location consistency (P6)
    - **Property 6: Location Consistency** — GPS/Cell/WiFi/NMEA sources must report positions within 50m of each other
    - Activate location spoof with random coordinates, query all 4 sources, compute pairwise haversine distances, assert < 50m
    - **Validates: Requirements 6.8**


- [x] 16. Xposed Module - Sensor, WebView, and resource hooks
  - [x] 16.1 Implement SensorHook (accelerometer, gyroscope, magnetometer, etc.)
    - Create `com.tiger.xposed.hooks.SensorHook` hooking `SensorEventListener.onSensorChanged()`
    - Modify sensor data for: accelerometer, gyroscope, magnetometer, barometer, ambient light, proximity
    - Match baseline values and noise patterns to spoofed device model from DeviceDB
    - Hook `SensorManager.getSensorList()` to return sensor list matching spoofed model (vendor/name/resolution/max range)
    - Inject natural random perturbation (simulate real hand-holding) to avoid detection of static data
    - _Requirements: 13.1, 13.2, 13.3, 13.4_

  - [x] 16.2 Implement WebViewShieldHook (JS injection for fingerprint defense)
    - Create `com.tiger.xposed.hooks.WebViewShieldHook` hooking WebView.loadUrl, loadData, loadDataWithBaseURL
    - Hook `WebViewClient.onPageStarted` for SPA navigation coverage
    - Build and inject defense JavaScript before page scripts execute:
      - Screen spoofing: screen.width/height/availWidth/availHeight/colorDepth/pixelDepth, window.innerWidth/outerWidth/innerHeight/outerHeight, devicePixelRatio
      - Canvas noise: Override `toDataURL()` and `getImageData()` with per-Profile deterministic noise (seeded xorshift128 PRNG)
      - WebGL spoofing: Override `getParameter()` for UNMASKED_VENDOR_WEBGL, UNMASKED_RENDERER_WEBGL, VERSION, SHADING_LANGUAGE_VERSION, getExtension, getSupportedExtensions
      - AudioContext noise: Override `getChannelData()` with imperceptible per-Profile perturbation
      - Font enumeration defense: Report spoofed font list
      - Navigator spoofing: hardwareConcurrency, deviceMemory, platform, userAgentData, plugins, mimeTypes, languages
      - Battery API: Override `navigator.getBattery()` with spoofed values
    - Hook `WebSettings.getUserAgentString()` to return spoofed UA
    - Modify request headers: User-Agent, Sec-CH-UA, Sec-CH-UA-Platform, Sec-CH-UA-Mobile
    - _Requirements: 17.1, 17.2, 17.3, 17.4, 17.5, 17.6, 17.7, 17.8, 17.9_

  - [x] 16.3 Implement ResourceMaskHook (battery, CPU, memory, storage, thermal)
    - Create `com.tiger.xposed.hooks.ResourceMaskHook` with sub-installers:
    - Battery: Hook BatteryManager properties (CAPACITY, STATUS, CHARGE_COUNTER, CURRENT_NOW, CURRENT_AVERAGE, ENERGY_COUNTER, getIntProperty) + ACTION_BATTERY_CHANGED Intent receiver
    - Memory: Hook `/proc/meminfo` file read + `ActivityManager.MemoryInfo`
    - CPU: Hook `/proc/cpuinfo` file read + `Runtime.availableProcessors()` + `/sys/devices/system/cpu/cpu*/*`
    - Storage: Hook `StatFs`, `File.getTotalSpace()`, `getFreeSpace()`, `getUsableSpace()`
    - Thermal: Hook `/sys/class/thermal/thermal_zone*/temp` with realistic fluctuation (25-45°C)
    - _Requirements: 18.1, 18.2, 18.3, 18.4, 18.5_

  - [x] 16.4 Implement HardwareMaskHook (camera, bluetooth, NFC, audio)
    - Create `com.tiger.xposed.hooks.HardwareMaskHook` with sub-installers:
    - Camera: Hook `CameraManager.getCameraIdList()`, `getCameraCharacteristics()` → return spoofed camera specs (sensor size, focal length, aperture, max resolution)
    - Bluetooth: Hook `BluetoothAdapter.getBondedDevices()`, `startLeScan()`, `startScan()`, `getName()`, `getAddress()`, `getState()`, `isEnabled()` → return spoofed BT devices and adapter info
    - NFC: Hook `NfcAdapter.isEnabled()`, `isSecureNfcEnabled()`, `getDefaultAdapter()`
    - Audio: Hook `AudioManager.getProperty(PROPERTY_OUTPUT_SAMPLE_RATE)` and other audio hardware properties
    - _Requirements: 19.1, 19.2, 19.3, 19.4, 19.5_

- [x] 17. Xposed Module - Detection evasion and integrity bypass
  - [x] 17.1 Implement DetectionEvasionHook (root, Xposed, Frida, emulator, debug)
    - Create `com.tiger.xposed.hooks.DetectionEvasionHook` with multi-layer evasion:
    - Root detection: Hook `Runtime.exec()` to intercept "su"/"magisk"/"busybox" commands → return empty process; Hook `File.exists()` for root paths (/system/bin/su, /system/xbin/su, /sbin/su, Superuser.apk)
    - Xposed detection: Hook class loading for `de.robv.android.xposed.*`; Hook `Throwable.getStackTrace()` to filter Xposed/Tiger frames
    - /proc/self/maps: Already handled by FileReadInterceptor (filter xposed/magisk/lsposed/kernelsu/apatch/tiger/frida/substrate)
    - Frida detection: Hook `dlopen()`/`dlsym()` to hide frida-agent.so/frida-gadget.so; Block connections to port 27042
    - Debug detection: Hook `Debug.isDebuggerConnected()` → false; Hook `ApplicationInfo.FLAG_DEBUGGABLE` → 0
    - LSPosed service: Hook `ServiceManager.getService("lspd")` → null
    - Emulator detection: Ensure Build fields, sensors, battery, bluetooth, GPS all report real-device values
    - Stack trace sanitization: Remove all Tiger/Xposed class names from stack traces
    - _Requirements: 14.1, 14.2, 14.3, 14.4, 14.5, 14.6, 14.7, 14.8_

  - [x] 17.2 Implement IntegrityBypassHook (Play Integrity, Widevine, VerifiedBoot)
    - Create `com.tiger.xposed.hooks.IntegrityBypassHook`
    - Integrate with PIF (Play Integrity Fix): write `pif.json` to Magisk module path, trigger reload
    - Hook Play Integrity API responses to pass MEETS_DEVICE_INTEGRITY / MEETS_STRONG_INTEGRITY
    - Hook `MediaDrm` to report configured Widevine level (L1/L2/L3)
    - Hook system properties: `ro.boot.verifiedbootstate` → "green", `ro.boot.veritymode` → "enforcing", `ro.boot.flash.locked` → "1", `avb_version`
    - Implement PIF config auto-update mechanism
    - _Requirements: 21.1, 21.2, 21.3, 21.4, 21.5_

  - [x] 17.3 Implement BiometricBypassHook
    - Create `com.tiger.xposed.hooks.BiometricBypassHook`
    - Hook `BiometricPrompt.authenticate()` and `FingerprintManager.authenticate()`
    - AUTO_PASS mode: directly trigger `onAuthenticationSucceeded` callback
    - ALWAYS_FAIL mode: trigger `onAuthenticationFailed` / `onAuthenticationError`
    - Only activate when per-app rule explicitly enables biometric bypass (default off)
    - Hook `BiometricManager.canAuthenticate()` and `FingerprintManager.hasEnrolledFingerprints()` per Profile
    - Record audit log for all biometric bypass events
    - _Requirements: 20.1, 20.2, 20.3, 20.4_

  - [x] 17.4 Implement HoneyPotHook (AAID, OAID, install referrer)
    - Create `com.tiger.xposed.hooks.HoneyPotHook`
    - Hook Advertising ID (AAID) via Google Play Services
    - Hook OAID (Open Anonymous Device Identifier) for Chinese devices
    - Hook install referrer API to return spoofed referrer data
    - All honey-pot values from Profile configuration
    - _Requirements: 31.1_

  - [x] 17.5 Implement HookTracerBridge (ring buffer writer)
    - Create `com.tiger.xposed.bridge.HookTracerBridge`
    - Memory-map `/data/data/com.tiger.mask/tracer.mm` (4MB ring buffer)
    - Write trace entries atomically: `fetch_add` on write_pos, write 400-byte entry at `(pos % 10000) * 400`
    - Entry format: timestamp, target_pkg, target_class, target_method, caller_class, params_hash, return_hash, params_preview, return_preview, flags
    - Zero overhead when disabled (check `AtomicU32` enabled flag)
    - _Requirements: 27.1, 27.3, 27.6_

  - [x] 17.6 Implement PluginHookBridge (WASM plugin dispatch in Xposed)
    - Create `com.tiger.xposed.bridge.PluginHookBridge`
    - Route hook calls to WASM plugin handlers via JNI → Rust PluginEngine
    - Support dynamic hook registration from plugins at runtime
    - Integrate with HotSwappableHook for atomic plugin replacement
    - _Requirements: 8.3, 30.1_

  - [x]* 17.7 Write property test for detection evasion completeness (P11)
    - **Property 11: Detection Evasion Completeness** — After hooks active, /proc/self/maps must not contain tiger|xposed|magisk|lsposed|kernelsu|apatch
    - Activate hooks, read maps file, grep for forbidden strings, assert empty result set
    - **Validates: Requirements 14.3**

- [x] 18. Checkpoint - Ensure Xposed module compiles and all hook registrations work
  - Ensure all tests pass, ask the user if questions arise.


- [x] 19. Xposed Module - Per-app rules and locale override
  - [x] 19.1 Implement per-app rule resolution and field-level overrides
    - Extend all hook classes to check `PerAppRule` before applying global Profile values
    - If target app has per-app rule with field override → use override value
    - If target app has per-app rule without override → use Profile global
    - If target app is whitelisted → skip all hooks entirely
    - Support independent category toggles per app: device/sim/location/app_hide/webview/battery/cpu/memory/storage/camera/bluetooth
    - _Requirements: 11.1, 11.2, 11.3, 11.4_

  - [x] 19.2 Implement locale and timezone override hooks
    - Hook `TimeZone.getDefault()` and `Calendar.getInstance()` → return per-app timezone
    - Hook `Locale.getDefault()`, `Resources.getConfiguration().locale`, `Resources.getConfiguration().getLocales()` → return per-app Locale
    - Hook `Settings.System.TIME_12_24` and date format queries → return Locale-consistent format
    - _Requirements: 11.5, 11.6, 11.7_

- [x] 20. Flutter UI - Profile management and core pages
  - [x] 20.1 Implement ProfileManagerPage (CRUD, import/export, activation)
    - Create `lib/features/profile/presentation/profile_manager_page.dart`
    - Implement profile list with search, sort, active indicator
    - Implement create/edit dialog with all config sections (device/sim/location/hidden_apps/per_app_rules/webview/battery/cpu/memory/storage/camera/bluetooth/locale/refresh_rate)
    - Implement profile activation with loading state and 2-second timeout indicator
    - Implement duplicate, delete with confirmation, import (.tiger file picker), export (share sheet)
    - Display AI naturalness score badge on each profile
    - Support 200+ profiles with virtualized list
    - _Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9, 10.6_

  - [x] 20.2 Implement DeviceMaskPage (hardware ID editing with validation)
    - Create `lib/features/device_mask/presentation/device_mask_page.dart`
    - Form fields for all Build.* properties with real-time validation (IMEI Luhn, MAC OUI format, MCC/MNC legality)
    - "Generate from DeviceDB" button → model search → one-click fill all fields
    - "Randomize" button → generate new correlated fingerprint via Rust
    - "Validate" button → run AI validator, show score + suspicious fields
    - Display field consistency warnings (e.g., Samsung model with Xiaomi fingerprint)
    - _Requirements: 2.1, 2.10, 10.6, 10.7_

  - [x] 20.3 Implement SimMaskPage (SIM/eSIM/5G configuration)
    - Create `lib/features/sim_mask/presentation/sim_mask_page.dart`
    - Dual-SIM slot configuration with independent fields per slot
    - Fields: operator (MCC+MNC), operator name, country ISO, ICCID, IMSI, phone number, network type, signal strength
    - 5G NR section: NR Band, SSB Index, gNB ID, RSRP-SS, RSRQ-SS, SINR-SS
    - eSIM section: EID, eSIM profile list
    - Operator presets (中国移动/联通/电信, US carriers, etc.)
    - _Requirements: 4.1, 4.3, 4.6, 4.7_

  - [x] 20.4 Implement LocationMaskPage (map picker, GPX import, joystick)
    - Create `lib/features/location/presentation/location_mask_page.dart`
    - Map widget with tap-to-set-location (use flutter_map or similar)
    - Coordinate input fields: lat, lng, altitude, speed, bearing, accuracy
    - GPX file import with path preview on map and speed configuration
    - Joystick widget: 8-direction + continuous variable speed control
    - Floating window toggle for real-time coordinate display
    - Show consistency indicator (GPS/Cell/WiFi/NMEA all within 50m)
    - _Requirements: 6.1, 6.6, 6.7, 6.9_

  - [x] 20.5 Implement AppHidePage (package list with toggles)
    - Create `lib/features/app_hide/presentation/app_hide_page.dart`
    - List all installed packages with app icon, name, package name
    - Toggle switch per package to add/remove from hidden list
    - Default hidden packages pre-checked (Tiger, LSPosed, Magisk, KSU, APatch managers)
    - Search/filter functionality
    - _Requirements: 5.1, 5.5_

- [x] 21. Flutter UI - Network, WebView, plugins, and mock data
  - [x] 21.1 Implement NetProxyPage (proxy config + eBPF stats dashboard)
    - Create `lib/features/network_proxy/presentation/net_proxy_page.dart`
    - Per-app proxy configuration: select target app, choose proxy type (SOCKS5/HTTP/HTTPS), enter host:port
    - Proxy chain builder: ordered list of proxies
    - Custom DNS server configuration
    - Fail-closed toggle
    - Bypass list editor (CIDR ranges, domains)
    - eBPF traffic stats dashboard: real-time bytes/packets/connections chart
    - Legacy VPN configuration (PPTP/L2TP/L2TP-IPSec-PSK)
    - _Requirements: 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.7, 7.8, 7.9_

  - [x] 21.2 Implement PluginPage (marketplace, install/uninstall, hot-reload)
    - Create `lib/features/plugin_market/presentation/plugin_page.dart`
    - Installed plugins list with enable/disable toggle, version, author
    - Plugin details: capabilities, permissions, size
    - Install from file (.tiger-plugin), uninstall with confirmation
    - Hot-reload button for development
    - Plugin marketplace browser (future: remote catalog)
    - _Requirements: 8.1, 8.2, 8.5, 8.7_

  - [x] 21.3 Implement MockDataPage (cleaner + generator)
    - Create `lib/features/mock_data/presentation/mock_data_page.dart`
    - Clean section: checkboxes for contacts/SMS/call log, "Clean Selected" button with backup confirmation
    - Generate section: configure count ranges (contacts 50-200, SMS 100-500, calls 30-100), category selection
    - Image generation: download from preset library or API to DCIM/Pictures/Screenshots
    - "One-Key Sync" mode: parallel generation of all types with progress bar
    - Results display: success/failure per type with record counts
    - _Requirements: 15.1, 15.5, 15.6, 16.1, 16.2, 16.3, 16.4, 16.5_

  - [x] 21.4 Implement WebViewShieldPage (fingerprint defense config)
    - Create `lib/features/webview_shield/presentation/webview_shield_page.dart`
    - Toggle switches for each defense category: Screen, Canvas, WebGL, Audio, Font, Navigator, Battery
    - Per-Profile noise seed configuration (canvas seed, audio seed)
    - GPU info fields: vendor, renderer (auto-filled from DeviceDB)
    - Font list editor
    - User-Agent template editor with preview
    - _Requirements: 17.1, 17.2, 17.3, 17.4, 17.5, 17.6, 17.7_

  - [x] 21.5 Implement CertInstallerPage
    - Create `lib/features/cert_installer/presentation/cert_installer_page.dart`
    - Import certificate file picker (.crt/.cer/.pem)
    - Display certificate details (subject, issuer, validity, hash)
    - "Install to System" button with root framework detection display
    - List of installed Tiger certificates with uninstall option
    - Android version indicator (14+ APEX mode vs legacy)
    - _Requirements: 23.1, 23.2, 23.3, 23.4_

- [x] 22. Flutter UI - Automation, tracing, cloud sync, and diagnostics
  - [x] 22.1 Implement SchedulePage (cron rule editor + event triggers)
    - Create `lib/features/scheduler/presentation/schedule_page.dart`
    - Rule list with enable/disable toggle, last fired time, result status
    - Create rule dialog: trigger type selector (Cron/WiFi/Location/Battery/Charging) + action selector (SwitchProfile/RandomizeLocation/StartProxy/StopProxy/CleanData/GenerateData/RunPlugin)
    - Cron expression builder with visual helper (分/时/日/月/周)
    - "Test Rule" button for dry-run verification
    - Execution history log viewer
    - _Requirements: 26.1, 26.2, 26.3, 26.5, 26.6_

  - [x] 22.2 Implement HookTracerPage (real-time trace stream viewer)
    - Create `lib/features/hook_tracer/presentation/hook_tracer_page.dart`
    - Real-time trace entry list via EventChannel stream
    - Filter controls: by target app, hook point, caller class
    - Trace entry detail view: full stack trace + params JSON + return value
    - Enable/disable toggle
    - Export button (JSON or pretty-printed text)
    - Conditional breakpoint manager: add/remove breakpoints with condition expressions
    - Breakpoint hit dialog: Continue / Modify Return / Throw Exception actions
    - _Requirements: 27.1, 27.2, 27.3, 27.4, 27.5, 27.6, 27.7_

  - [x] 22.3 Implement CloudSyncPage (E2E encrypted sync management)
    - Create `lib/features/cloud_sync/presentation/cloud_sync_page.dart`
    - Setup wizard: passphrase input (>= 12 chars) with strength indicator
    - Sync status per profile: synced/pending/conflict
    - Manual sync trigger per profile
    - Conflict resolution UI: side-by-side comparison, choose local/remote/merge
    - Selective sync toggles per profile
    - "Local-first" mode toggle
    - _Requirements: 25.1, 25.4, 25.5, 25.6, 25.7_

  - [x] 22.4 Implement DiagnosticsPage (Play Integrity check, root status)
    - Create `lib/features/integrity/presentation/diagnostics_page.dart`
    - Root framework info display: detected framework, version, Zygisk, Shamiko, LSPosed
    - Play Integrity check button: run check, display DEVICE/STRONG/BASIC results
    - SafetyNet compatibility indicator
    - PIF configuration status and auto-update toggle
    - Widevine level display
    - One-click diagnostics: run all checks and display summary
    - _Requirements: 21.6, 12.1_

  - [x] 22.5 Implement SettingsPage (theme, language, crypto mode, general config)
    - Create `lib/features/settings/presentation/settings_page.dart`
    - Theme: Material 3 light/dark/system
    - Language selector: zh_CN, zh_TW, en, ja, ko
    - Crypto mode toggle: International (AES) / 国密 (SM4)
    - Cloud sync settings shortcut
    - About section: version, build info, open source licenses
    - Developer options: HookTracer, verbose logging
    - _Requirements: 9.5, 34.1, 34.2_

  - [x] 22.6 Implement OnboardingPage (first-run setup wizard)
    - Create `lib/features/onboarding/presentation/onboarding_page.dart`
    - Step 1: Root framework detection and status
    - Step 2: LSPosed/Xposed module activation check
    - Step 3: Grant necessary permissions
    - Step 4: Create first profile (quick generate from DeviceDB)
    - Step 5: Activate profile and verify
    - _Requirements: 12.1, 34.1_

- [x] 23. Checkpoint - Ensure Flutter UI builds and navigates correctly
  - Ensure all tests pass, ask the user if questions arise.


- [x] 24. tigerdk SDK and Network Record/Replay
  - [x] 24.1 Implement tigerdk Rust crate (WASM plugin developer SDK)
    - Create `tigerdk/Cargo.toml` with `crate-type = ["cdylib"]` for WASM target
    - Create `tigerdk/src/lib.rs` with public API: `tiger_init`, `tiger_hook`, `tiger_get_profile`, `tiger_log`, `tiger_send_message`
    - Create `tigerdk/src/macros.rs` with `#[tiger_hook]` proc macro for declarative hook registration
    - Create `tigerdk/src/profile.rs` with Profile data structures accessible from plugins
    - Create `tigerdk/src/hook.rs` with `HookContext`, `HookResult` types
    - Create example plugin: `tigerdk/examples/hello_hook/` demonstrating custom IMEI hook
    - Write developer documentation in `docs/plugin_dev_guide.md`
    - _Requirements: 8.8, 33.1_

  - [x] 24.2 Implement Network Traffic Record & Replay system
    - Create recording infrastructure in tigerd: MITM transparent proxy mode via iptables redirect
    - Implement template extractor: capture URL, method, headers, body structure, timing
    - Implement sanitizer: auto-detect and replace sensitive fields (passwords, OTPs, tokens) with `{{placeholder}}`
    - Create `replay_templates` Room table for storing recorded templates
    - Implement replay mode: Hook OkHttp/HttpURLConnection interceptors in Xposed, match URL against replay DB, return template response with placeholder substitution
    - Flutter UI: browse recorded entries, edit templates, enable/disable per-URL replay
    - _Requirements: 29.1, 29.2, 29.3, 29.4, 29.5_

- [x] 25. Integration wiring - Connect all layers end-to-end
  - [x] 25.1 Wire Flutter UI → MethodChannel → Kotlin services → Rust core
    - Implement all MethodChannel handlers in `TigerMethodChannel` routing to:
      - Profile operations → ProfileRepository → RustBridge (crypto)
      - Fingerprint generation → RustBridge → libtiger_core FingerprintGenerator
      - AI validation → RustBridge → libtiger_core AiValidator
      - DeviceDB search → RustBridge → libtiger_core DeviceDatabase
      - Plugin management → RustBridge → libtiger_core PluginEngine
    - Implement EventChannel for HookTracer real-time stream (read ring buffer, push to Flutter)
    - _Requirements: 1.1, 2.10, 10.6, 8.1_

  - [x] 25.2 Wire Kotlin services → tigerd (Unix socket IPC)
    - Connect TigerdClient to all tigerd handlers:
      - NetProxy UI → TigerdClient → IptablesHandler
      - eBPF stats → TigerdClient → EbpfHandler
      - CertInstaller → TigerdClient → FsHandler
      - Display physical change → TigerdClient → WmHandler
      - VPN → TigerdClient → VpnHandler
      - MockCleaner → TigerdClient → MockCleanerHandler
    - Implement connection lifecycle: BootGuard starts tigerd, TigerdClient connects on demand
    - _Requirements: 7.1, 23.2, 3.4, 15.1_

  - [x] 25.3 Wire ConfigProvider → Xposed Module (cross-process config delivery)
    - Implement full config delivery flow: Profile activation → ConfigProvider update → ContentObserver notify → Xposed modules refresh cache
    - Verify < 2 second end-to-end latency from activation to all hooks updated
    - Implement config versioning: Xposed module checks version before re-decrypting
    - _Requirements: 1.2, 9.2_

  - [x] 25.4 Wire BootGuard → tigerd lifecycle management
    - BootReceiver starts BootNotifyService → launches tigerd via `su -c app_process`
    - Health check loop: ping tigerd socket every 30s, restart if dead
    - Handle system events: reconnect on CONNECTIVITY_CHANGE, restart on MY_PACKAGE_REPLACED
    - Notification updates: show active profile name, tigerd status
    - _Requirements: 22.1, 22.2, 22.3, 22.4, 22.5_

  - [x] 25.5 Wire OneKeyProvider → Flutter execution engine
    - OneKeyProvider receives external call → spawns independent FlutterEngine → executes Dart entrypoint → routes to appropriate service → returns result Bundle
    - Implement 10-minute timeout with graceful cancellation
    - Show notification progress during execution
    - _Requirements: 24.1, 24.2, 24.3, 24.4_

  - [x]* 25.6 Write integration test for ConfigProvider access control (P9)
    - **Property 9: ConfigProvider Access Control** — Only processes signed with Tiger APK certificate can read configuration
    - Attempt query from unsigned test APK, verify rejection with error Bundle
    - Attempt query from correctly signed Tiger process, verify success
    - **Validates: Requirements 9.2**

  - [x]* 25.7 Write integration test for cloud sync E2E encryption (P12)
    - **Property 12: Cloud Sync E2E** — Server-stored blob must be indistinguishable from random without passphrase
    - Encrypt profile with random passphrase, verify ciphertext passes basic randomness checks (chi-squared, runs test)
    - Verify decryption with wrong passphrase fails
    - Verify decryption with correct passphrase succeeds and matches original
    - **Validates: Requirements 25.3**

- [x] 26. Checkpoint - Full integration test pass
  - Ensure all tests pass, ask the user if questions arise.

- [x] 27. Multi-user support and dynamic hook generation
  - [x] 27.1 Implement multi-user/work profile support
    - Extend AppHideHook to handle `/data/user/{userId}/[hidden_package]` paths for all user IDs
    - Extend ConfigProvider to serve per-user configurations
    - Handle `UserManager.getUsers()` and user-specific content URIs
    - _Requirements: 32.1_

  - [x] 27.2 Implement dynamic hook generation from WASM plugins
    - Extend PluginHookBridge to support runtime hook registration: plugin declares target class + method → Xposed hooks it dynamically
    - Implement hook lifecycle: register on plugin load, unregister on plugin unload
    - Support method signature matching for overloaded methods
    - _Requirements: 33.1, 30.1_

- [x] 28. Final polish and remaining features
  - [x] 28.1 Implement Shamiko denylist synchronization
    - When Shamiko detected, auto-sync Tiger hidden_apps list to Shamiko denylist
    - Monitor for changes and keep in sync
    - _Requirements: 12.5_

  - [x] 28.2 Implement KernelPatch (KPM) coordination
    - When KernelPatch detected, interface with `kpm_man` for kernel module coordination
    - _Requirements: 12.6_

  - [x] 28.3 Implement Tasker plugin export (.prj.xml)
    - Generate Tasker project XML with all OneKey operations pre-configured
    - Include: switch_profile, execute, s5_start, s5_stop, randomize_location, clean_mock, generate_mock
    - _Requirements: 24.6_

  - [x] 28.4 Implement GPX path replay with configurable speed
    - Parse GPX XML format (waypoints, tracks, routes)
    - Implement path interpolation with configurable speed (walking/driving/custom m/s)
    - Update location continuously along path with realistic timing
    - _Requirements: 6.6_

  - [x] 28.5 Implement floating window for real-time spoofed location display
    - Create overlay service with draggable floating widget showing current lat/lng
    - Update in real-time during joystick/GPX replay mode
    - _Requirements: 6.9_

  - [x] 28.6 Implement HookTracer conditional breakpoints
    - Extend HookTracerBridge with breakpoint condition evaluation (SpEL-like expressions)
    - When condition met: freeze target thread, notify UI via ContentProvider, wait for user action (Continue/Modify/Throw)
    - Implement 60-second timeout with auto-continue
    - _Requirements: 27.7_

  - [x] 28.7 Implement PIF auto-update mechanism
    - Periodic check for updated `pif.json` from community sources
    - Download, verify, write to Magisk module path
    - Notify user of update availability
    - _Requirements: 21.1, 21.2_

- [x] 29. Final checkpoint - Full build, all tests pass, all features integrated
  - Ensure all tests pass, ask the user if questions arise.

## Notes

- Tasks marked with `*` are optional and can be skipped for faster MVP
- Each task references specific requirements for traceability
- Checkpoints ensure incremental validation
- Property tests validate universal correctness properties (P1-P12) from the design document
- Unit tests validate specific examples and edge cases
- The implementation order prioritizes: core infrastructure → Rust engine → Kotlin platform → Xposed hooks → Flutter UI → integration → polish
- All Rust code targets `aarch64-linux-android` via Android NDK cross-compilation
- All Kotlin code uses Kotlin 2.0+ with coroutines for async operations
- Flutter uses Riverpod + Freezed + GoRouter + Material 3

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1.1", "1.2", "1.3", "1.4", "1.5"] },
    { "id": 1, "tasks": ["3.1", "3.2", "3.3", "3.4", "3.5"] },
    { "id": 2, "tasks": ["3.6", "4.1"] },
    { "id": 3, "tasks": ["3.7", "3.8", "4.2", "4.3", "4.4", "4.5"] },
    { "id": 4, "tasks": ["4.6", "5.1", "5.2", "5.3", "5.4"] },
    { "id": 5, "tasks": ["4.7", "4.8", "5.5", "6.1", "6.2"] },
    { "id": 6, "tasks": ["6.3", "6.4", "6.5", "8.1"] },
    { "id": 7, "tasks": ["6.6", "6.7", "8.2", "8.3", "8.4"] },
    { "id": 8, "tasks": ["9.1", "9.2", "9.3", "12.1"] },
    { "id": 9, "tasks": ["9.4", "9.5", "9.6", "12.2", "12.3", "12.4", "12.5", "12.6", "12.7"] },
    { "id": 10, "tasks": ["10.1", "10.2", "10.3", "10.4", "10.5"] },
    { "id": 11, "tasks": ["13.1", "13.2", "13.3"] },
    { "id": 12, "tasks": ["14.1", "14.2", "14.3"] },
    { "id": 13, "tasks": ["15.1", "15.2", "15.3"] },
    { "id": 14, "tasks": ["15.4", "15.5", "16.1", "16.2", "16.3", "16.4"] },
    { "id": 15, "tasks": ["17.1", "17.2", "17.3", "17.4", "17.5", "17.6"] },
    { "id": 16, "tasks": ["17.7", "19.1", "19.2"] },
    { "id": 17, "tasks": ["20.1", "20.2", "20.3", "20.4", "20.5"] },
    { "id": 18, "tasks": ["21.1", "21.2", "21.3", "21.4", "21.5"] },
    { "id": 19, "tasks": ["22.1", "22.2", "22.3", "22.4", "22.5", "22.6"] },
    { "id": 20, "tasks": ["24.1", "24.2"] },
    { "id": 21, "tasks": ["25.1", "25.2", "25.3", "25.4", "25.5"] },
    { "id": 22, "tasks": ["25.6", "25.7", "27.1", "27.2"] },
    { "id": 23, "tasks": ["28.1", "28.2", "28.3", "28.4", "28.5", "28.6", "28.7"] }
  ]
}
```
