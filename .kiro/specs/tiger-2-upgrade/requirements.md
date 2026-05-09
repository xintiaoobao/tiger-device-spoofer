# Requirements Document — Tiger 2.0 Upgrade

## Introduction

Tiger 2.0 is a comprehensive upgrade of the Tiger Device Spoofer toolkit to achieve feature parity with and exceed the competitor product 熊猫玩机 (Panda Player) v1.432. The upgrade spans six domains: OAID spoofing, one-key new device identity generation, expanded root framework support (KernelPatch/APatch), certificate installation, boot persistence and daemon reliability, high-performance storage migration, native security hardening, app risk scoring intelligence, platform compatibility expansion (SDK 36 + MIUI/HyperOS), and UX/operational improvements (crash reporting, proxy integration, Flutter UI completion).

## Glossary

- **Tiger_System**: The complete Tiger Device Spoofer application including Flutter UI, Kotlin Android layer, Rust native core, and eBPF monitor
- **OAID_Service**: The Open Anonymous Device Identifier service component that impersonates manufacturer OAID providers to return spoofed advertising identifiers
- **OneKey_Engine**: The one-key new device identity generation engine that produces a complete, correlated device fingerprint in a single operation
- **Root_Framework_Manager**: The component responsible for detecting, integrating with, and managing root frameworks (Magisk, KernelSU, KernelPatch/APatch)
- **Cert_Installer**: The module that installs user CA certificates into the system trust store across Android versions and root frameworks
- **Boot_Persistence_Service**: The foreground service and boot receiver system that ensures tigerd and OAID service survive reboots and process kills
- **MMKV_Store**: The MMKV-based high-performance key-value storage layer replacing SharedPreferences for cross-process configuration
- **Native_Security_Module**: The Rust-based security hardening layer providing string encryption, anti-debug, anti-tamper, and integrity verification
- **Risk_Scoring_Engine**: The WASM-based scoring engine that evaluates target app fingerprinting aggressiveness and recommends spoofing intensity
- **Xposed_Module**: The Xposed/LSPosed hook module running inside target app processes
- **tigerd**: The root daemon process launched via app_process with root privileges
- **ConfigProvider**: The ContentProvider-based cross-process configuration sharing mechanism
- **Profile**: A complete device identity configuration including device info, SIM, location, hidden apps, and per-app rules
- **NMEA**: National Marine Electronics Association sentence format for GPS data
- **WASM_Plugin**: A WebAssembly plugin running in the Wasmtime sandbox with Ed25519 signature verification
- **eBPF_Monitor**: The extended Berkeley Packet Filter based kernel-level traffic monitoring component
- **MIUI_Hook_Module**: Xposed hooks specifically targeting MIUI/HyperOS system packages
- **Crash_Reporter**: The crash collection and reporting subsystem
- **Proxy_Engine**: The SOCKS5/HTTP proxy integration component using ipt2socks binary
- **Flutter_UI**: The Flutter-based user interface layer using Riverpod, GoRouter, and Freezed


## Requirements

### Requirement 1: OAID Spoofing Service

**User Story:** As a privacy-conscious user, I want Tiger to intercept and spoof OAID (Open Anonymous Device Identifier) requests from all major manufacturer SDKs, so that target apps cannot track my real advertising identity across app installations.

#### Acceptance Criteria

1. WHEN a target app binds to the OAID service via intent action `com.uodis.opendevice.OPENIDS_SERVICE`, THE OAID_Service SHALL intercept the binding and return a spoofed OAID value from the active Profile
2. WHEN a target app binds to the OAID service via intent action `com.heytap.openid.OPEN_ID_SERVICE` or `action.com.heytap.openid.OPEN_ID_SERVICE`, THE OAID_Service SHALL intercept the binding and return a spoofed OAID value matching OPPO/OnePlus/Realme format
3. WHEN a target app binds to the OAID service via intent action `action.com.oplus.stdid.ID_SERVICE`, THE OAID_Service SHALL intercept the binding and return a spoofed OAID value matching Oplus standard ID format
4. WHEN a target app binds to the OAID service via intent action `com.bun.msa.action.bindto.service` or `com.bun.msa.action.start.service`, THE OAID_Service SHALL intercept the binding and return a spoofed OAID value matching MSA (Mobile Security Alliance) format
5. WHEN a target app binds to the OAID service via intent action `com.samsung.android.deviceidservice.DEVICEID_SERVICE`, THE OAID_Service SHALL intercept the binding and return a spoofed OAID value matching Samsung device ID format
6. WHEN a target app queries the Vivo OAID ContentProvider at authority path matching Vivo ID provider pattern, THE OAID_Service SHALL return a spoofed OAID value matching Vivo format
7. WHEN a target app queries Huawei HMS OAID via `com.huawei.hwid` or `com.huawei.hms` package interfaces, THE OAID_Service SHALL return a spoofed OAID value matching Huawei OAID format
8. WHEN a target app queries Honor OAID via `com.hihonor.id` package interfaces, THE OAID_Service SHALL return a spoofed OAID value matching Honor OAID format
9. THE OAID_Service SHALL run in a separate process (`:boot`) to avoid lifecycle coupling with the main Tiger application process
10. WHEN the OAID_Service generates a spoofed OAID, THE OAID_Service SHALL derive the OAID deterministically from the active Profile seed using HMAC-SHA256 so that the same Profile always produces the same OAID
11. IF a manufacturer SDK version is unrecognized or the AIDL interface version is unsupported, THEN THE OAID_Service SHALL return a valid random UUID-format OAID and log a warning for diagnostic purposes

### Requirement 2: One-Key New Device Identity Generation

**User Story:** As a user who needs to quickly assume a new device identity, I want a single-tap operation that generates and applies a complete, internally consistent new device fingerprint, so that I can reset my device identity without manually configuring dozens of parameters.

#### Acceptance Criteria

1. WHEN the user triggers the one-key new device action, THE OneKey_Engine SHALL generate a complete device Profile containing: device model, brand, manufacturer, Build fingerprint, IMEI(s), MEID, serial number, Android ID, MAC addresses (WiFi + Bluetooth), OAID, Google Advertising ID, SIM operator data, display metrics, and hardware characteristics
2. WHEN the OneKey_Engine generates a new Profile, THE OneKey_Engine SHALL select a base device from the real device database (10K+ entries) and derive all correlated identifiers from that base to ensure internal consistency
3. WHEN the OneKey_Engine generates IMEI values, THE OneKey_Engine SHALL produce values that pass Luhn checksum validation and match the TAC (Type Allocation Code) of the selected base device model
4. WHEN the OneKey_Engine generates a Build fingerprint string, THE OneKey_Engine SHALL produce a value matching the format `brand/product/device:version/buildId/incrementalBuild:type/keys` with all fields consistent with the selected base device
5. WHEN the OneKey_Engine generates MAC addresses, THE OneKey_Engine SHALL use OUI (Organizationally Unique Identifier) prefixes that correspond to the selected device manufacturer's known WiFi chipset vendors
6. THE OneKey_Engine SHALL complete the full identity generation and application within 500 milliseconds on a device with ARM Cortex-A78 or equivalent processor
7. WHEN the OneKey_Engine applies a new Profile, THE OneKey_Engine SHALL notify all active Xposed hook instances via ConfigProvider to hot-reload the new identity without requiring app restarts
8. WHEN the user triggers one-key new device, THE OneKey_Engine SHALL expose the operation via a ContentProvider (authority: `{package}.onekey`) so that both the Flutter UI and external automation tools can invoke it
9. IF the device database query fails or returns no matching device, THEN THE OneKey_Engine SHALL fall back to pure random generation with valid format constraints and log the database failure

### Requirement 3: KernelPatch/APatch Root Framework Support

**User Story:** As a user running KernelPatch or APatch instead of Magisk/KernelSU, I want Tiger to fully support these root frameworks for module installation, certificate management, and daemon persistence, so that I am not limited to a single root solution.

#### Acceptance Criteria

1. THE Root_Framework_Manager SHALL detect the active root framework by probing for Magisk (magiskd socket, /data/adb/magisk), KernelSU (/data/adb/ksu), KernelPatch (/data/adb/kpatch), and APatch (/data/adb/apatch) in priority order
2. WHEN KernelPatch is detected as the active root framework, THE Root_Framework_Manager SHALL use the KernelPatch module installation API (kpm_man equivalent) to install and manage Tiger's kernel-level modules
3. WHEN APatch is detected as the active root framework, THE Root_Framework_Manager SHALL use APatch's module management interface to install and manage Tiger's system-level modules
4. WHEN the user requests module installation, THE Root_Framework_Manager SHALL select the correct installation method based on the detected root framework without requiring manual framework selection by the user
5. THE Root_Framework_Manager SHALL expose a unified API to the Flutter UI layer that abstracts root framework differences, reporting framework type, version, and available capabilities
6. IF no supported root framework is detected, THEN THE Root_Framework_Manager SHALL inform the user that root access is required and list supported frameworks with installation guidance links
7. WHEN the Root_Framework_Manager installs a module via KernelPatch, THE Root_Framework_Manager SHALL verify module integrity using SHA-256 hash comparison before loading

### Requirement 4: System CA Certificate Installation

**User Story:** As a user who needs to intercept HTTPS traffic for security research, I want Tiger to install user CA certificates into the system trust store across all supported Android versions and root frameworks, so that I can perform traffic analysis without per-app certificate pinning issues.

#### Acceptance Criteria

1. WHEN the user provides a CA certificate file (PEM or DER format), THE Cert_Installer SHALL install the certificate into the system trust store at `/system/etc/security/cacerts/` (Android 7-13) or the equivalent APEX-managed location (Android 14-15)
2. WHEN the target device runs Android 14 or higher, THE Cert_Installer SHALL use the APEX certificate directory (`/apex/com.android.conscrypt/cacerts/`) with appropriate bind-mount or namespace manipulation to install the certificate
3. THE Cert_Installer SHALL support installation via all detected root frameworks: Magisk (module overlay), KernelSU (module overlay), KernelPatch (direct mount), and APatch (module overlay)
4. WHEN a certificate is installed, THE Cert_Installer SHALL compute the OpenSSL subject hash (`X509_NAME_hash`) and rename the certificate file to `{hash}.0` format as required by Android's certificate store
5. WHEN the user requests certificate removal, THE Cert_Installer SHALL remove the installed certificate and restore the original system trust store state
6. IF the certificate file is malformed or cannot be parsed, THEN THE Cert_Installer SHALL return a descriptive error indicating the parse failure reason and expected format
7. WHEN a certificate is successfully installed, THE Cert_Installer SHALL verify installation by checking that the certificate appears in the system trust store via `KeyStore.getInstance("AndroidCAStore")`

### Requirement 5: Boot Persistence and Daemon Auto-Restart

**User Story:** As a user who relies on continuous device spoofing, I want Tiger's daemon and OAID service to automatically start on boot and recover from process kills, so that my spoofed identity remains active without manual intervention.

#### Acceptance Criteria

1. WHEN the device completes boot (ACTION_BOOT_COMPLETED), THE Boot_Persistence_Service SHALL start the tigerd daemon process and the OAID_Service foreground service within 10 seconds of receiving the boot broadcast
2. WHEN the device completes direct boot (ACTION_LOCKED_BOOT_COMPLETED), THE Boot_Persistence_Service SHALL start the tigerd daemon process in credential-encrypted storage mode
3. THE Boot_Persistence_Service SHALL register a foreground service with notification channel to prevent Android system from killing the OAID service process
4. WHEN the tigerd daemon process is killed unexpectedly, THE Boot_Persistence_Service SHALL detect the termination within 5 seconds and restart the daemon automatically
5. WHEN the OAID_Service process is killed unexpectedly, THE Boot_Persistence_Service SHALL restart the service via the foreground service mechanism within 5 seconds
6. THE Boot_Persistence_Service SHALL respond to connectivity change broadcasts (CONNECTIVITY_CHANGE), power events (ACTION_POWER_CONNECTED, ACTION_POWER_DISCONNECTED), and package replacement (MY_PACKAGE_REPLACED) as additional restart triggers
7. WHILE the Boot_Persistence_Service is running, THE Boot_Persistence_Service SHALL maintain a persistent notification indicating daemon status (running/stopped) and active Profile name
8. IF the system repeatedly kills the service (more than 3 kills within 60 seconds), THEN THE Boot_Persistence_Service SHALL enter a backoff mode with exponentially increasing restart delays starting at 10 seconds


### Requirement 6: MMKV High-Performance Storage Migration

**User Story:** As a developer maintaining Tiger, I want to migrate configuration storage from SharedPreferences to MMKV, so that cross-process configuration reads are faster and more reliable, eliminating ANR risks from SharedPreferences file locking.

#### Acceptance Criteria

1. THE MMKV_Store SHALL replace SharedPreferences as the primary configuration storage mechanism for all cross-process configuration data accessed by the Xposed_Module, OAID_Service, and tigerd
2. WHEN the Tiger_System starts for the first time after upgrade, THE MMKV_Store SHALL detect existing SharedPreferences data and migrate all configuration entries to MMKV format without data loss
3. WHEN the MMKV_Store performs migration, THE MMKV_Store SHALL verify migration completeness by comparing entry counts and checksums between source SharedPreferences and destination MMKV store
4. THE MMKV_Store SHALL support multi-process concurrent access from the main app process, the `:boot` process, and the Xposed hook processes without data corruption or lock contention
5. WHEN the ConfigProvider receives a configuration read request from the Xposed_Module, THE MMKV_Store SHALL return the requested value within 1 millisecond for single key lookups under normal load
6. IF MMKV initialization fails (corrupted file, insufficient storage), THEN THE MMKV_Store SHALL fall back to SharedPreferences and log a critical error for user notification
7. THE MMKV_Store SHALL use the CRC32 checksum mechanism provided by MMKV to detect and recover from file corruption caused by unexpected process termination

### Requirement 7: Native String Encryption

**User Story:** As a developer protecting Tiger from reverse engineering, I want all sensitive strings in the Rust native library to be encrypted at compile time and decrypted only at runtime, so that static analysis tools and the `strings` command cannot extract meaningful information from libtiger_core.so.

#### Acceptance Criteria

1. THE Native_Security_Module SHALL encrypt all string literals in libtiger_core.so at compile time using a build-time encryption pass, so that no plaintext sensitive strings are present in the compiled binary
2. WHEN the Rust native code requires a string value at runtime, THE Native_Security_Module SHALL decrypt the string on-demand using a runtime decryption routine and immediately zero the decrypted buffer after use
3. THE Native_Security_Module SHALL use XOR-based encryption with a per-string random key embedded alongside the ciphertext, combined with a global obfuscation key derived from build-time entropy
4. WHEN the `strings` command or equivalent static analysis tool is run against libtiger_core.so, THE Native_Security_Module SHALL ensure that no API endpoint URLs, configuration key names, cryptographic algorithm identifiers, or error messages are recoverable in plaintext
5. THE Native_Security_Module SHALL implement string encryption via a Rust procedural macro (`#[obfuscate]` or `obfstr!()`) that operates at compile time without runtime performance degradation exceeding 50 nanoseconds per string access
6. THE Native_Security_Module SHALL encrypt a minimum of: JNI method signatures, HTTP endpoint URLs, database schema strings, cryptographic constants, and error/log message templates

### Requirement 8: Native Anti-Debug and Anti-Tamper Protection

**User Story:** As a developer protecting Tiger from dynamic analysis, I want the native layer to detect and resist debugging, instrumentation, and binary tampering attempts, so that reverse engineers cannot easily analyze Tiger's runtime behavior.

#### Acceptance Criteria

1. WHEN libtiger_core.so is loaded into a process, THE Native_Security_Module SHALL perform anti-debug checks including: ptrace self-attachment test, `/proc/self/status` TracerPid verification, and `/proc/self/wchan` analysis
2. WHEN a debugger attachment is detected, THE Native_Security_Module SHALL terminate the host process within 100 milliseconds and zero all sensitive memory regions before exit
3. THE Native_Security_Module SHALL verify the integrity of its own `.text` section by computing a CRC32 checksum at load time and comparing against an embedded expected value
4. WHEN binary tampering is detected (checksum mismatch), THE Native_Security_Module SHALL refuse to initialize and return error codes to all JNI calls
5. THE Native_Security_Module SHALL detect Frida instrumentation by scanning `/proc/self/maps` for Frida agent libraries, checking for Frida's default port (27042), and detecting inline hook trampolines in critical functions
6. WHILE the Tiger_System is running, THE Native_Security_Module SHALL perform periodic anti-debug checks (every 30 seconds via a background thread) to detect late-attach debugging attempts
7. THE Native_Security_Module SHALL implement timing-based detection by measuring execution time of critical code paths and flagging anomalies exceeding 10x expected duration as potential single-step debugging
8. IF any anti-tamper check fails, THEN THE Native_Security_Module SHALL record the failure type and timestamp to an encrypted log accessible only via tigerd for diagnostic purposes

### Requirement 9: App Risk Scoring Engine

**User Story:** As a user who wants optimal spoofing without over-spoofing simple apps, I want Tiger to analyze target apps and score their fingerprinting aggressiveness, so that I can apply proportional spoofing intensity — heavy spoofing for aggressive apps and minimal spoofing for benign ones.

#### Acceptance Criteria

1. WHEN the user adds a target app to Tiger's scope, THE Risk_Scoring_Engine SHALL analyze the app's APK to compute a risk score between 0 (no fingerprinting) and 100 (extremely aggressive fingerprinting)
2. THE Risk_Scoring_Engine SHALL compute a Sensitive API Score by scanning the target app's DEX bytecode for calls to known fingerprinting APIs (TelephonyManager, Build.*, Settings.Secure, WifiInfo, SensorManager, PackageManager.getInstalledPackages)
3. THE Risk_Scoring_Engine SHALL compute a Meta Score by analyzing the target app's metadata: requested permissions count, declared native libraries, known SDK fingerprints (AppsFlyer, Adjust, Firebase Analytics, 同盾, 数美), and obfuscation level
4. THE Risk_Scoring_Engine SHALL execute scoring logic via WASM plugins loaded in the Wasmtime sandbox, allowing scoring algorithms to be updated without app updates
5. WHEN the Risk_Scoring_Engine produces a score, THE Risk_Scoring_Engine SHALL map the score to a recommended spoofing level: 0-25 (minimal: device model only), 26-50 (moderate: device + SIM + basic IDs), 51-75 (aggressive: all identifiers + sensors), 76-100 (maximum: all hooks + anti-detection + network replay)
6. THE Risk_Scoring_Engine SHALL cache computed scores in the MMKV_Store with a TTL of 7 days, recomputing only when the target app's version code changes
7. IF the WASM scoring plugin fails to load or execute, THEN THE Risk_Scoring_Engine SHALL fall back to a built-in heuristic scoring based on permission count and known SDK detection, and log the plugin failure
8. WHEN the eBPF_Monitor detects a target app making network requests to known fingerprinting endpoints (device-api.*, fingerprint.*, risk.*, antifraud.*), THE Risk_Scoring_Engine SHALL increase the app's runtime risk score by 10 points per detected endpoint (capped at +30)

### Requirement 10: Android 15 (SDK 36) Platform Compatibility

**User Story:** As a user running Android 15, I want Tiger to fully support the latest platform APIs and security changes, so that all spoofing features work correctly on the newest Android version.

#### Acceptance Criteria

1. THE Tiger_System SHALL compile with targetSdkVersion 36 and pass all Android 15 compatibility requirements including foreground service type declarations and photo/video permission granularity
2. WHEN running on Android 15, THE Xposed_Module SHALL handle the new `PackageManager.getPackageInfo()` behavior changes that affect app hiding and package enumeration hooks
3. WHEN running on Android 15, THE Cert_Installer SHALL support the updated APEX certificate management that may differ from Android 14's implementation
4. WHEN running on Android 15, THE Xposed_Module SHALL handle the new privacy sandbox APIs and attribution reporting changes to prevent identity leakage through new platform channels
5. THE Tiger_System SHALL declare all required foreground service types (dataSync) in the manifest with the corresponding permission (`FOREGROUND_SERVICE_DATA_SYNC`) for Android 15 compliance
6. WHEN running on Android 15, THE Native_Security_Module SHALL handle the 16KB page size requirement for native libraries on devices that enable this kernel configuration
7. IF an API behavior change in Android 15 causes a hook to fail, THEN THE Xposed_Module SHALL detect the failure via return value validation and apply an Android 15-specific hook variant

### Requirement 11: MIUI/HyperOS Specific Hooks

**User Story:** As a user with a Xiaomi/Redmi/POCO device running MIUI or HyperOS, I want Tiger to hook MIUI-specific system packages that perform additional device fingerprinting beyond AOSP, so that my spoofed identity is consistent across all system components.

#### Acceptance Criteria

1. THE MIUI_Hook_Module SHALL include `com.miui.securitycenter` in the Xposed hook scope and intercept its device identification queries to return spoofed values consistent with the active Profile
2. THE MIUI_Hook_Module SHALL include `com.miui.core` in the Xposed hook scope and intercept MIUI-specific system property reads (ro.miui.*, persist.sys.miui.*) to return values consistent with the spoofed device model
3. THE MIUI_Hook_Module SHALL include `com.xiaomi.xmsf` (Xiaomi Service Framework) in the Xposed hook scope and intercept its device registration and push notification device ID queries
4. WHEN the active Profile specifies a non-Xiaomi device model, THE MIUI_Hook_Module SHALL suppress MIUI-specific identifiers entirely to avoid inconsistency between AOSP-level and MIUI-level device information
5. WHEN the active Profile specifies a Xiaomi device model, THE MIUI_Hook_Module SHALL generate consistent MIUI-specific identifiers (MIUI version string, HyperOS version, Xiaomi account device ID format) derived from the Profile seed
6. THE MIUI_Hook_Module SHALL detect whether the device is running MIUI or HyperOS by checking system properties (`ro.miui.ui.version.name`, `ro.mi.os.version.name`) and activate MIUI-specific hooks only when a compatible ROM is detected
7. IF MIUI-specific packages are not present on the device (non-Xiaomi ROM), THEN THE MIUI_Hook_Module SHALL skip all MIUI hooks without errors or performance impact


### Requirement 12: Crash Reporting System

**User Story:** As a developer maintaining Tiger, I want comprehensive crash reporting that captures native crashes, Xposed hook failures, and Flutter exceptions with full stack traces and device context, so that I can diagnose and fix issues reported by users in the field.

#### Acceptance Criteria

1. WHEN an unhandled exception occurs in the Flutter UI layer, THE Crash_Reporter SHALL capture the exception, stack trace, device info, active Profile name, and app state, then transmit the report to the configured crash reporting backend
2. WHEN a native crash (SIGSEGV, SIGABRT, SIGBUS) occurs in libtiger_core.so, THE Crash_Reporter SHALL capture the signal, register state, native backtrace, and memory maps, then write a minidump to persistent storage for upload on next launch
3. WHEN an Xposed hook throws an unhandled exception, THE Crash_Reporter SHALL capture the exception with the hook class name, target method signature, and target app package name
4. THE Crash_Reporter SHALL batch crash reports and upload them when network connectivity is available, respecting a maximum upload size of 1MB per batch
5. THE Crash_Reporter SHALL strip all user-identifiable information (Profile contents, spoofed values, target app lists) from crash reports before transmission to protect user privacy
6. WHILE the device has no network connectivity, THE Crash_Reporter SHALL store crash reports locally for up to 7 days, discarding oldest reports when local storage exceeds 10MB
7. THE Crash_Reporter SHALL integrate with Tencent Bugly SDK for the crash reporting backend, using the same integration pattern as the competitor for compatibility with existing infrastructure

### Requirement 13: SOCKS5/HTTP Proxy Integration

**User Story:** As a user who needs to route target app traffic through a proxy for anonymity or geo-spoofing, I want Tiger to transparently redirect app traffic through a SOCKS5 or HTTP proxy without requiring per-app VPN configuration, so that my network identity matches my spoofed device identity.

#### Acceptance Criteria

1. WHEN the user configures a SOCKS5 proxy (host, port, optional username/password), THE Proxy_Engine SHALL redirect all TCP traffic from specified target apps through the configured proxy using iptables REDIRECT rules and a local ipt2socks relay
2. WHEN the user configures an HTTP proxy (host, port, optional username/password), THE Proxy_Engine SHALL redirect HTTP/HTTPS traffic from specified target apps through the configured proxy using iptables REDIRECT rules
3. THE Proxy_Engine SHALL bundle the `ipt2socks` binary (arm64) as an asset and deploy it to Tiger's private data directory on first run or version update
4. WHEN the Proxy_Engine starts the ipt2socks relay, THE Proxy_Engine SHALL launch it via tigerd with root privileges, binding to a local port (default: 1088) and forwarding to the configured upstream SOCKS5 proxy
5. WHEN the user disables the proxy, THE Proxy_Engine SHALL remove all iptables REDIRECT rules and terminate the ipt2socks process within 3 seconds, restoring direct network connectivity
6. THE Proxy_Engine SHALL support per-app proxy routing, allowing different target apps to use different proxy configurations or bypass the proxy entirely based on per-app rules in the active Profile
7. IF the upstream proxy becomes unreachable, THEN THE Proxy_Engine SHALL detect the connectivity failure within 10 seconds and notify the user via the persistent notification, optionally falling back to direct connection based on user preference
8. THE Proxy_Engine SHALL support proxy authentication using username/password for SOCKS5 (RFC 1929) and Basic/Digest authentication for HTTP proxies

### Requirement 14: Flutter UI Feature Page Completion

**User Story:** As a user interacting with Tiger, I want all feature pages in the Flutter UI to be fully functional with proper data binding, state management, and user interactions, so that I can configure and monitor all Tiger features through the graphical interface.

#### Acceptance Criteria

1. THE Flutter_UI SHALL implement a complete Device Mask page with: current Profile display, field-by-field editing, real-time validation of identifier formats (IMEI Luhn check, MAC format, Build fingerprint format), and one-key new device button
2. THE Flutter_UI SHALL implement a complete SIM Mask page with: carrier selection, MCC/MNC configuration, phone number spoofing, eSIM slot management, and 5G NR band configuration
3. THE Flutter_UI SHALL implement a complete App Hide page with: installed app list with search/filter, per-app hide toggle, hide method selection (PackageManager/filesystem/process), and detection test button
4. THE Flutter_UI SHALL implement a complete Location Mask page with: map-based location picker, coordinate manual entry, NMEA simulation toggle, movement path recording/playback, and geofence configuration
5. THE Flutter_UI SHALL implement a complete Network Proxy page with: proxy type selection (SOCKS5/HTTP/Direct), server configuration form, per-app routing rules, connection status indicator, and latency display
6. THE Flutter_UI SHALL implement a complete Plugin Engine page with: installed plugin list, plugin marketplace browser, plugin enable/disable toggles, plugin configuration panels, and signature verification status
7. THE Flutter_UI SHALL implement a complete Diagnostics page with: hook status per target app, active Profile summary, daemon status, root framework info, risk scores per app, and crash report history
8. THE Flutter_UI SHALL implement a complete Settings page with: language selection, theme toggle, cloud sync configuration, auto-start toggle, notification preferences, and data export/import
9. WHEN the user modifies any configuration in the Flutter_UI, THE Flutter_UI SHALL persist the change to MMKV_Store and notify the ConfigProvider within 200 milliseconds so that active hooks receive the update in real-time
10. THE Flutter_UI SHALL follow Material Design 3 guidelines with dynamic color theming support and maintain accessibility compliance (minimum touch target 48dp, contrast ratio 4.5:1 for text)

