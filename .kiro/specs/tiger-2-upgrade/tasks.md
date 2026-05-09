# Implementation Plan: Tiger 2.0 Upgrade

## Overview

This implementation plan breaks down the Tiger 2.0 Upgrade into incremental coding tasks across the four-layer architecture (Flutter UI / Kotlin Xposed / Rust Native / Root Daemon). Tasks are ordered to build foundational infrastructure first, then layer features on top, ensuring no orphaned code. Each task references specific requirements and design properties for traceability.

**Languages**: Kotlin (Android/Xposed), Rust (Native core), Dart (Flutter UI), Protobuf (tigerd protocol)

## Tasks

- [x] 1. Foundation: MMKV Storage Layer and Migration
  - [x] 1.1 Implement MmkvConfigStore singleton with multi-process initialization
    - Create `MmkvConfigStore.kt` with `mainStore`, `profileStore`, `cacheStore` MMKV instances
    - Initialize all stores in `MULTI_PROCESS_MODE`
    - Implement profile operations: `getActiveProfileSeed()`, `getActiveProfileJson()`, `setActiveProfile()`, `incrementProfileVersion()`, `getProfileVersion()`
    - Implement risk score cache operations: `cacheRiskScore()`, `getCachedRiskScore()` with 7-day TTL and version-code invalidation
    - _Requirements: 6.1, 6.4, 6.5, 6.7_

  - [x] 1.2 Implement SharedPreferences to MMKV migration logic
    - Implement `migrateFromSharedPreferences()` covering String, Int, Long, Float, Boolean, StringSet types
    - Implement migration completeness verification (entry count comparison)
    - Mark migration complete only after successful verification
    - Handle partial migration gracefully (retry on next launch)
    - Implement fallback to SharedPreferences if MMKV initialization fails
    - _Requirements: 6.2, 6.3, 6.6_

  - [ ]* 1.3 Write property test for MMKV migration round-trip (Property 7)
    - **Property 7: SharedPreferences to MMKV Migration Round-Trip**
    - Use jqwik to generate arbitrary SP entries (String, Int, Long, Float, Boolean)
    - Verify all entries preserved after migration with identical values and count
    - **Validates: Requirements 6.2, 6.3**

  - [ ]* 1.4 Write property test for risk score cache validity (Property 13)
    - **Property 13: Risk Score Cache Validity**
    - Generate arbitrary (package_name, version_code, timestamp) tuples
    - Verify cache hit iff version matches AND timestamp within 7-day TTL
    - **Validates: Requirements 9.6**

- [x] 2. Foundation: Root Framework Abstraction Layer
  - [x] 2.1 Implement RootFrameworkManager with detection priority chain
    - Create `RootFrameworkAdapter` interface with `frameworkType`, `version`, `capabilities`, `installModule()`, `uninstallModule()`, `listModules()`, `executeCommand()`, `getSuBinaryPath()`
    - Define `FrameworkType` enum (MAGISK, KERNELSU, KERNELPATCH, APATCH, NONE)
    - Define `Capability` enum (MODULE_INSTALL, MODULE_UNINSTALL, ZYGISK, SHAMIKO, DENYLIST, SU_GRANT, OVERLAY_FS, KERNEL_MODULE)
    - Implement `detect()` with priority: Magisk → KernelSU → KernelPatch → APatch → NoRootException
    - _Requirements: 3.1, 3.4, 3.5, 3.6_

  - [x] 2.2 Implement KernelPatchAdapter and APatchAdapter
    - Create `KernelPatchAdapter` implementing `RootFrameworkAdapter` with KPM module format support
    - Create `APatchAdapter` implementing `RootFrameworkAdapter` with APatch module API
    - Implement SHA-256 hash verification before module loading for both adapters
    - Implement `MagiskAdapter` and `KernelSUAdapter` stubs (existing framework, extend for unified API)
    - _Requirements: 3.2, 3.3, 3.7_

  - [ ]* 2.3 Write property test for module integrity verification (Property 4)
    - **Property 4: Module Integrity Verification (SHA-256)**
    - Generate arbitrary byte sequences and compute SHA-256
    - Verify: correct hash passes, any single-byte modification fails
    - **Validates: Requirements 3.7**

- [x] 3. Checkpoint - Foundation verification
  - Ensure all tests pass, ask the user if questions arise.


- [x] 4. Rust Native Security Module: String Encryption
  - [x] 4.1 Implement `obfstr!()` procedural macro for compile-time XOR encryption
    - Create Rust proc_macro crate `tiger_obfstr` with `obfstr!()` macro
    - Generate per-string random XOR key at compile time
    - Emit encrypted bytes + key as static arrays with runtime decryption code
    - Implement `SecureString` wrapper that zeros memory on drop
    - Ensure no plaintext strings remain in compiled binary for macro-wrapped literals
    - _Requirements: 7.1, 7.2, 7.3, 7.5_

  - [x] 4.2 Apply string encryption to all sensitive strings in libtiger_core.so
    - Wrap all JNI method signatures with `obfstr!()`
    - Wrap all HTTP endpoint URLs with `obfstr!()`
    - Wrap all database schema strings with `obfstr!()`
    - Wrap all cryptographic constants and error/log message templates
    - Verify with `strings` command that no sensitive plaintext is recoverable
    - _Requirements: 7.4, 7.6_

  - [ ]* 4.3 Write property test for string encryption round-trip (Property 8)
    - **Property 8: String Encryption Round-Trip**
    - Use proptest to generate arbitrary printable ASCII strings (1-256 chars)
    - Verify: encrypt then decrypt produces original; encrypted differs from plaintext
    - **Validates: Requirements 7.1, 7.2, 7.3**

- [x] 5. Rust Native Security Module: Anti-Debug and Anti-Tamper
  - [x] 5.1 Implement AntiDebugGuard with initialization checks
    - Implement `check_ptrace()` — self-ptrace test for debugger detection
    - Implement `check_tracer_pid()` — parse `/proc/self/status` for non-zero TracerPid
    - Implement `check_frida()` — scan `/proc/self/maps` for Frida artifacts + port 27042 check
    - Implement `compute_text_section_crc()` — CRC32 of .text section at load time
    - Implement `on_security_violation()` — log, zero memory, terminate
    - _Requirements: 8.1, 8.2, 8.5_

  - [x] 5.2 Implement periodic anti-debug checks and timing anomaly detection
    - Start background thread with 30-second check interval
    - Implement `check_text_integrity()` — compare current CRC32 against stored baseline
    - Implement `check_timing_anomaly()` — measure calibrated operation, flag if > 10x baseline
    - Implement encrypted diagnostic logging for security violations via tigerd
    - _Requirements: 8.3, 8.4, 8.6, 8.7, 8.8_

  - [ ]* 5.3 Write property test for CRC32 tamper detection (Property 9)
    - **Property 9: Binary Integrity CRC32 Tamper Detection**
    - Use proptest to generate arbitrary byte sequences (64-4096 bytes)
    - Verify: same bytes → same CRC32; flip any single bit → different CRC32
    - **Validates: Requirements 8.3**

  - [ ]* 5.4 Write property test for timing anomaly threshold (Property 10)
    - **Property 10: Timing Anomaly Detection Threshold**
    - Generate arbitrary (measured, baseline) duration pairs
    - Verify: flagged iff measured > 10 * baseline
    - **Validates: Requirements 8.7**

- [x] 6. Rust Native: Risk Scoring Engine
  - [x] 6.1 Implement BuiltinHeuristicScorer with bounded output
    - Create `ApkAnalysis` struct with all scoring input fields
    - Implement heuristic scoring: API score (max 40), SDK score (max 30), permission score (max 15), native score (max 15)
    - Implement `SpoofingLevel::from_score()` mapping (0-25 Minimal, 26-50 Moderate, 51-75 Aggressive, 76-100 Maximum)
    - Ensure total score clamped to [0, 100]
    - _Requirements: 9.1, 9.2, 9.3, 9.5_

  - [x] 6.2 Implement WASM-based RiskScoringEngine with Wasmtime
    - Create `RiskScoringEngine` struct with Wasmtime engine and optional scoring module
    - Implement `execute_wasm_scorer()` — serialize ApkAnalysis to WASM memory, call `score_app`, parse result
    - Implement fallback to `BuiltinHeuristicScorer` on WASM failure
    - Implement runtime bonus calculation: `min(endpoint_count * 10, 30)`, total capped at 100
    - _Requirements: 9.4, 9.7, 9.8_

  - [ ]* 6.3 Write property test for risk score bounded output (Property 11)
    - **Property 11: Risk Score Bounded Output**
    - Generate arbitrary ApkAnalysis inputs with extreme values
    - Verify: total score always in [0, 100]
    - **Validates: Requirements 9.1, 9.2, 9.3**

  - [ ]* 6.4 Write property test for score-to-level mapping (Property 12)
    - **Property 12: Risk Score to Spoofing Level Mapping**
    - Generate all scores 0-100
    - Verify: correct level for each range, total function
    - **Validates: Requirements 9.5**

  - [ ]* 6.5 Write property test for runtime bonus capping (Property 14)
    - **Property 14: Runtime Risk Score Bonus Capping**
    - Generate arbitrary endpoint counts and base scores
    - Verify: bonus = min(N*10, 30), total ≤ 100
    - **Validates: Requirements 9.8**

- [x] 7. Checkpoint - Rust native core verification
  - Ensure all tests pass, ask the user if questions arise.


- [x] 8. OAID Spoofing Service
  - [x] 8.1 Implement OAID derivation function (Rust FFI + Kotlin)
    - Implement `derive_oaid(seed, manufacturer)` in Rust: HMAC-SHA256(seed, "oaid:" + manufacturer) → first 16 bytes → UUID format
    - Expose via JNI as `TigerCore.hmacSha256()` and `ByteArray.toUuidFormat()` extension
    - Support all manufacturer strings: huawei, oppo, oplus, vivo, samsung, msa, honor
    - _Requirements: 1.10_

  - [ ]* 8.2 Write property test for OAID derivation (Property 1)
    - **Property 1: OAID Derivation Determinism and Format Validity**
    - Use proptest: generate random 32-byte seeds and manufacturer strings
    - Verify: deterministic, valid UUID format, unique across seeds, unique across manufacturers
    - **Validates: Requirements 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.10**

  - [x] 8.3 Implement OAIDService with multi-manufacturer AIDL binders
    - Create `OAIDService.kt` running in `:boot` process
    - Implement `IOpenDeviceIdentifierService.Stub` (Huawei) — `getOaid()`, `isOaidTrackLimited()`
    - Implement `IOpenID.Stub` (OPPO/OnePlus) — `getSerID()`
    - Implement `IDeviceIdService.Stub` (Samsung) — `getOAID()`, `getTIFA()`
    - Implement `IMsaService.Stub` (MSA) — `getOAID()`
    - Implement `IHonorIdService.Stub` (Honor) — `getOAID()`
    - Implement Vivo ContentProvider query intercept
    - Route `onBind()` by intent action to correct binder implementation
    - _Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9_

  - [x] 8.4 Implement OAID hook intercept in Xposed module for target apps
    - Create `OaidHookModule.kt` to intercept OAID SDK calls within target app processes
    - Hook `bindService()` calls matching OAID intent actions to redirect to Tiger's OAIDService
    - Handle unknown manufacturer SDK versions: return random valid UUID, log warning
    - _Requirements: 1.11_

- [x] 9. OneKey New Device Identity Engine
  - [x] 9.1 Implement OneKey fingerprint generation in Rust core
    - Implement `generate_fingerprint()` in Rust with optional model constraints
    - Select base device from DeviceDB (10K+ entries) for internal consistency
    - Generate correlated identifiers: IMEI (Luhn-valid, matching TAC), Build fingerprint, MAC (valid OUI), serial, Android ID, GAID
    - Implement SIM operator data generation (MCC/MNC, phone number format)
    - Implement display metrics and hardware characteristics from base device
    - Ensure generation completes within 500ms performance budget
    - _Requirements: 2.1, 2.2, 2.3, 2.4, 2.5, 2.6_

  - [ ]* 9.2 Write property test for fingerprint completeness (Property 2)
    - **Property 2: OneKey Fingerprint Generation Completeness**
    - Generate fingerprints with and without model constraints
    - Verify: all required fields non-null and non-empty (brand, model, IMEI, MAC, etc.)
    - **Validates: Requirements 2.1, 2.2**

  - [ ]* 9.3 Write property test for fingerprint internal consistency (Property 3)
    - **Property 3: OneKey Fingerprint Internal Consistency**
    - Verify: IMEI passes Luhn, TAC exists in DB, Build.FINGERPRINT format correct, MAC OUI valid, (brand,model,device,product) exists in DeviceDB
    - **Validates: Requirements 2.3, 2.4, 2.5**

  - [x] 9.4 Implement OneKeyProviderImpl ContentProvider
    - Create `OneKeyProviderImpl.kt` with authority `com.tiger.mask.onekey`
    - Implement `call("generate", ...)` — invoke Rust core, return fingerprint bytes
    - Implement `call("apply", ...)` — apply profile, notify all hook instances via MMKV flag + ContentProvider notification
    - Implement caller signature verification for security
    - _Requirements: 2.7, 2.8, 2.9_

- [x] 10. Certificate Installer
  - [x] 10.1 Implement CertInstallerImpl with cross-version support
    - Create `CertInstallerImpl.kt` with root framework integration
    - Implement certificate parsing (PEM and DER format support)
    - Implement OpenSSL subject hash computation (`X509_NAME_hash`) for filename generation
    - Implement installation strategy selection: Android 7-13 (`/system/etc/security/cacerts/`) vs Android 14+ (APEX path)
    - Implement root method selection: Magisk module overlay, KSU module overlay, KernelPatch direct mount, APatch module overlay
    - Execute installation via tigerd socket command
    - _Requirements: 4.1, 4.2, 4.3, 4.4_

  - [x] 10.2 Implement certificate verification and removal
    - Implement `verifyCertInstalled()` — check `KeyStore.getInstance("AndroidCAStore")` for installed cert
    - Implement certificate removal and system trust store restoration
    - Return descriptive errors for malformed certificates with expected format hints
    - _Requirements: 4.5, 4.6, 4.7_

  - [ ]* 10.3 Write property test for X.509 subject hash determinism (Property 5)
    - **Property 5: X.509 Subject Hash Determinism**
    - Generate valid X.509 certificates with varying subjects
    - Verify: same cert → same hash, output matches `{8_hex_chars}.0` format
    - **Validates: Requirements 4.4**

- [x] 11. Checkpoint - Core services verification
  - Ensure all tests pass, ask the user if questions arise.


- [x] 12. Boot Persistence and Watchdog Service
  - [x] 12.1 Implement BootGuardService with foreground notification and watchdog
    - Create/enhance `BootGuardService.kt` with foreground service and notification channel
    - Register for boot broadcasts: ACTION_BOOT_COMPLETED, ACTION_LOCKED_BOOT_COMPLETED
    - Register for additional triggers: CONNECTIVITY_CHANGE, POWER_CONNECTED, POWER_DISCONNECTED, MY_PACKAGE_REPLACED
    - Implement `launchTigerd()` — start tigerd via app_process with root
    - Implement `startOaidService()` — bind and start OAID service
    - Implement watchdog thread with 5-second health check interval
    - Implement persistent notification showing daemon status and active Profile name
    - _Requirements: 5.1, 5.2, 5.3, 5.4, 5.5, 5.6, 5.7_

  - [x] 12.2 Implement exponential backoff for repeated kills
    - Track kill count within 60-second sliding window
    - When kill count > 3 in 60s: apply exponential backoff (10s initial, 2x growth, 300s max)
    - Reset kill count and backoff on successful health check after backoff period
    - Declare foreground service type `dataSync` with `FOREGROUND_SERVICE_DATA_SYNC` permission for Android 15
    - _Requirements: 5.8, 10.5_

  - [ ]* 12.3 Write property test for watchdog backoff computation (Property 6)
    - **Property 6: Boot Watchdog Backoff Computation**
    - Generate arbitrary kill timestamp sequences
    - Verify: backoff activates after 3 kills in 60s, delay = initial * 2^(excess-1) capped at 300s, resets on success
    - **Validates: Requirements 5.8**

- [x] 13. SOCKS5/HTTP Proxy Integration
  - [x] 13.1 Implement ProxyEngine with ipt2socks lifecycle management
    - Create `ProxyEngine.kt` with tigerd client integration
    - Implement `deployIpt2socksBinary()` — extract arm64 binary from assets, set executable
    - Implement `startProxy()` — launch ipt2socks via tigerd, add iptables REDIRECT rules per target UID
    - Implement `stopProxy()` — remove iptables rules, kill ipt2socks process within 3 seconds
    - Implement `buildIpt2socksCommand()` — construct args for SOCKS5 (with auth) and HTTP modes
    - _Requirements: 13.1, 13.2, 13.3, 13.4, 13.5_

  - [x] 13.2 Implement per-app proxy routing and health monitoring
    - Implement per-app proxy configuration (different proxies per target app)
    - Implement proxy health check — detect unreachable proxy within 10 seconds
    - Implement fail-closed mode: iptables DROP when proxy unreachable, notify user
    - Implement proxy authentication: SOCKS5 RFC 1929 username/password, HTTP Basic/Digest
    - _Requirements: 13.6, 13.7, 13.8_

  - [ ]* 13.3 Write property test for per-app proxy routing correctness (Property 19)
    - **Property 19: Per-App Proxy Routing Correctness**
    - Generate arbitrary UID-to-proxy-config mappings
    - Verify: exactly one REDIRECT rule per target UID, correct port, no rules for non-target UIDs
    - **Validates: Requirements 13.6**

- [x] 14. MIUI/HyperOS Specific Hooks
  - [x] 14.1 Implement MiuiHookModule with conditional activation
    - Create `MiuiHookModule.kt` extending `BaseHookModule`
    - Implement `isMiuiDevice()` detection via system properties (`ro.miui.ui.version.name`, `ro.mi.os.version.name`)
    - Hook `com.miui.securitycenter` — intercept DeviceIdManager.getDeviceId()
    - Hook `com.miui.core` — intercept SystemProperties.get() for MIUI-specific props
    - Hook `com.xiaomi.xmsf` — intercept XMPushService.getRegId()
    - _Requirements: 11.1, 11.2, 11.3, 11.6_

  - [x] 14.2 Implement MIUI identifier derivation and suppression logic
    - When profile brand is Xiaomi/Redmi/POCO: derive MIUI device ID, MIUI version, HyperOS version, XMSF reg ID from profile seed
    - When profile brand is non-Xiaomi: suppress all MIUI identifiers (return empty string/null)
    - Skip all MIUI hooks without errors on non-MIUI ROMs
    - _Requirements: 11.4, 11.5, 11.7_

  - [ ]* 14.3 Write property test for MIUI identifier conditional derivation (Property 15)
    - **Property 15: MIUI Identifier Conditional Derivation**
    - Generate profiles with various brand values
    - Verify: non-empty derived IDs for Xiaomi/Redmi/POCO brands; empty/null for all others
    - **Validates: Requirements 11.4, 11.5**

- [x] 15. Checkpoint - Services and hooks verification
  - Ensure all tests pass, ask the user if questions arise.


- [x] 16. Crash Reporting System (Bugly Integration)
  - [x] 16.1 Implement CrashReporter with Bugly SDK initialization
    - Create `CrashReporter.kt` singleton with Bugly SDK initialization
    - Configure `UserStrategy` with app channel, version, native crash monitoring
    - Implement `TigerCrashCallback` — add device context (tiger_version, daemon_status, mmkv_status) without PII
    - Set custom `UncaughtExceptionHandler` for Xposed hook exceptions
    - Implement `reportHookException()` — capture hook class, target method, target package hash
    - _Requirements: 12.1, 12.2, 12.3, 12.7_

  - [x] 16.2 Implement PII sanitization and batch upload logic
    - Implement `sanitizeMessage()` — replace UUIDs, IMEIs (15 digits), MACs, package names with placeholders
    - Implement crash report batching: partition into batches ≤ 1MB each
    - Implement local storage with 7-day retention and 10MB cap (discard oldest when exceeded)
    - Upload batches when network available, queue when offline
    - _Requirements: 12.4, 12.5, 12.6_

  - [ ]* 16.3 Write property test for PII sanitization (Property 16)
    - **Property 16: Crash Report PII Sanitization**
    - Generate messages containing UUIDs, IMEIs, MACs, package names
    - Verify: all PII patterns replaced with placeholders, zero original patterns remain
    - **Validates: Requirements 12.5**

  - [ ]* 16.4 Write property test for batch size constraint (Property 17)
    - **Property 17: Crash Report Batch Size Constraint**
    - Generate lists of crash reports with varying sizes
    - Verify: each batch ≤ 1MB, all reports appear in exactly one batch
    - **Validates: Requirements 12.4**

  - [ ]* 16.5 Write property test for retention policy (Property 18)
    - **Property 18: Crash Report Retention Policy**
    - Generate sets of reports with timestamps and sizes
    - Verify: reports > 7 days discarded, total ≤ 10MB after pruning, valid reports never discarded
    - **Validates: Requirements 12.6**

- [x] 17. Android 15 (SDK 36) Platform Compatibility
  - [x] 17.1 Update build configuration and manifest for SDK 36
    - Set `targetSdkVersion 36` in build.gradle
    - Declare foreground service type `dataSync` in AndroidManifest.xml
    - Add `FOREGROUND_SERVICE_DATA_SYNC` permission
    - Handle photo/video permission granularity changes
    - Verify 16KB page size alignment for native libraries (libtiger_core.so)
    - _Requirements: 10.1, 10.5, 10.6_

  - [x] 17.2 Implement Android 15-specific hook variants
    - Handle new `PackageManager.getPackageInfo()` behavior changes for app hiding hooks
    - Handle updated APEX certificate management for Android 15
    - Handle privacy sandbox APIs and attribution reporting changes
    - Implement version-based hook variant selection with return value validation
    - _Requirements: 10.2, 10.3, 10.4, 10.7_

- [x] 18. Extended tigerd Protocol Commands
  - [x] 18.1 Implement new tigerd protocol messages
    - Add `ProcessCmd` message (START/STOP/STATUS) for ipt2socks and other managed processes
    - Add `ProxyStatusCmd` / `ProxyStatusResponse` for proxy health checks
    - Add `CertCmdV2` with APEX support fields (android_sdk_version, apex_cert_path, framework_type)
    - Update tigerd socket handler to route new command types
    - _Requirements: 13.4, 4.2, 4.3_

- [x] 19. Checkpoint - Platform compatibility and protocol verification
  - Ensure all tests pass, ask the user if questions arise.


- [x] 20. Flutter UI: Device Mask and OneKey Page
  - [x] 20.1 Implement Device Mask page with profile display and editing
    - Create Device Mask page with current Profile display (all fields)
    - Implement field-by-field editing with real-time validation (IMEI Luhn check, MAC format XX:XX:XX:XX:XX:XX, Build fingerprint format)
    - Add one-key new device button invoking OneKeyProvider
    - Persist changes to MMKV_Store and notify ConfigProvider within 200ms
    - Follow Material Design 3 with dynamic color theming, 48dp touch targets, 4.5:1 contrast
    - _Requirements: 14.1, 14.9, 14.10_

  - [x] 20.2 Implement SIM Mask page
    - Create SIM Mask page with carrier selection dropdown
    - Implement MCC/MNC configuration with validation
    - Implement phone number spoofing input
    - Implement eSIM slot management UI
    - Add 5G NR band configuration
    - _Requirements: 14.2, 14.9, 14.10_

- [x] 21. Flutter UI: App Management Pages
  - [x] 21.1 Implement App Hide page
    - Create App Hide page with installed app list (search/filter)
    - Implement per-app hide toggle
    - Add hide method selection (PackageManager/filesystem/process)
    - Add detection test button
    - _Requirements: 14.3, 14.9, 14.10_

  - [x] 21.2 Implement Location Mask page
    - Create Location Mask page with map-based location picker
    - Implement coordinate manual entry with validation
    - Add NMEA simulation toggle
    - Implement movement path recording/playback
    - Add geofence configuration
    - _Requirements: 14.4, 14.9, 14.10_

- [x] 22. Flutter UI: Network and Plugin Pages
  - [x] 22.1 Implement Network Proxy page
    - Create Network Proxy page with proxy type selection (SOCKS5/HTTP/Direct)
    - Implement server configuration form (host, port, auth)
    - Add per-app routing rules UI
    - Implement connection status indicator and latency display
    - Wire to ProxyEngine via MethodChannel
    - _Requirements: 14.5, 14.9, 14.10_

  - [x] 22.2 Implement Plugin Engine page
    - Create Plugin Engine page with installed plugin list
    - Add plugin marketplace browser
    - Implement plugin enable/disable toggles
    - Add plugin configuration panels
    - Show signature verification status (Ed25519)
    - _Requirements: 14.6, 14.9, 14.10_

- [x] 23. Flutter UI: Diagnostics and Settings Pages
  - [x] 23.1 Implement Diagnostics page
    - Create Diagnostics page with hook status per target app
    - Display active Profile summary
    - Show daemon status (running/stopped/restarting)
    - Display root framework info (type, version, capabilities)
    - Show risk scores per app with recommended spoofing level
    - Add crash report history viewer
    - _Requirements: 14.7, 14.9, 14.10_

  - [x] 23.2 Implement Settings page
    - Create Settings page with language selection
    - Add theme toggle (light/dark/system) with Material 3 dynamic color
    - Implement cloud sync configuration
    - Add auto-start toggle
    - Implement notification preferences
    - Add data export/import functionality
    - _Requirements: 14.8, 14.9, 14.10_

- [x] 24. Checkpoint - Flutter UI verification
  - Ensure all tests pass, ask the user if questions arise.

- [x] 25. Integration Wiring and Final Assembly
  - [x] 25.1 Wire OAID Service to Boot Persistence and ConfigProvider
    - Connect BootGuardService → OAIDService startup on boot
    - Connect OAIDService → MmkvConfigStore for profile seed reads
    - Connect ConfigProvider → MMKV_Store for cross-process config sharing
    - Verify OAID service runs in `:boot` process with correct manifest declarations
    - _Requirements: 1.9, 5.1, 5.5, 6.1_

  - [x] 25.2 Wire OneKey Engine to Flutter UI and Xposed hooks
    - Connect Flutter UI one-key button → MethodChannel → OneKeyProviderImpl
    - Connect OneKeyProviderImpl → Rust core `generate_fingerprint()`
    - Connect profile apply → MMKV version increment → ContentProvider notify → Xposed hot-reload
    - Verify end-to-end: tap button → new profile → hooks updated without app restart
    - _Requirements: 2.7, 2.8, 6.4_

  - [x] 25.3 Wire Proxy Engine to Flutter UI and tigerd
    - Connect Flutter Network Proxy page → MethodChannel → ProxyEngine
    - Connect ProxyEngine → tigerd socket → ipt2socks lifecycle
    - Connect ProxyEngine → iptables rule management via tigerd
    - Connect proxy status → persistent notification update
    - _Requirements: 13.1, 13.4, 13.5, 13.7_

  - [x] 25.4 Wire Risk Scoring to Flutter UI and Xposed module
    - Connect Flutter Diagnostics page → risk score display per app
    - Connect Xposed module app scope addition → trigger risk scoring
    - Connect Risk Scoring → MMKV cache store/retrieve
    - Connect eBPF monitor endpoint detection → runtime bonus update
    - _Requirements: 9.1, 9.5, 9.6, 9.8_

  - [x] 25.5 Wire Crash Reporter across all layers
    - Connect Flutter exception handler → Bugly SDK
    - Connect Xposed hook exceptions → CrashReporter.reportHookException()
    - Connect native crashes (libtiger_core.so) → Bugly native crash monitor
    - Verify PII sanitization in all crash paths
    - _Requirements: 12.1, 12.2, 12.3, 12.5_

- [x] 26. Final Checkpoint - Full integration verification
  - Ensure all tests pass, ask the user if questions arise.


## Notes

- Tasks marked with `*` are optional and can be skipped for faster MVP
- Each task references specific requirements for traceability
- Checkpoints ensure incremental validation at logical boundaries
- Property tests validate universal correctness properties from the design document (19 properties)
- Unit tests validate specific examples and edge cases
- The four-layer architecture (Flutter/Kotlin/Rust/tigerd) requires careful ordering: Rust core first, then Kotlin services, then Flutter UI, then integration wiring
- MMKV storage is foundational — many other components depend on it for cross-process config
- Root framework abstraction is foundational — certificate installer, boot persistence, and proxy engine all depend on it
- Android 15 compatibility (task 17) should be applied after core features are stable
- Integration wiring (task 25) connects all components and validates end-to-end flows

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1.1", "2.1", "4.1"] },
    { "id": 1, "tasks": ["1.2", "2.2", "4.2", "5.1"] },
    { "id": 2, "tasks": ["1.3", "1.4", "2.3", "4.3", "5.2", "6.1"] },
    { "id": 3, "tasks": ["5.3", "5.4", "6.2", "8.1"] },
    { "id": 4, "tasks": ["6.3", "6.4", "6.5", "8.2", "8.3", "9.1"] },
    { "id": 5, "tasks": ["8.4", "9.2", "9.3", "9.4", "10.1"] },
    { "id": 6, "tasks": ["10.2", "10.3", "12.1", "13.1"] },
    { "id": 7, "tasks": ["12.2", "12.3", "13.2", "13.3", "14.1"] },
    { "id": 8, "tasks": ["14.2", "14.3", "16.1", "17.1", "18.1"] },
    { "id": 9, "tasks": ["16.2", "16.3", "16.4", "16.5", "17.2"] },
    { "id": 10, "tasks": ["20.1", "20.2", "21.1", "21.2"] },
    { "id": 11, "tasks": ["22.1", "22.2", "23.1", "23.2"] },
    { "id": 12, "tasks": ["25.1", "25.2", "25.3"] },
    { "id": 13, "tasks": ["25.4", "25.5"] }
  ]
}
```
