# Design Document: Tiger Device Spoofer

## Overview

Tiger Device Spoofer 是一款面向已 Root Android 设备（Android 10–15）的全方位设备伪装与隐私保护工具箱。系统采用四层混合架构：

- **Flutter UI Layer** — 基于 Material 3 的跨平台 UI（`com.tiger.mask`）
- **Kotlin Xposed Layer** — LSPosed 模块，运行于目标进程内执行 Hook
- **Rust Native Layer** — `libtiger_core.so`：WASM 引擎（Wasmtime）、密码学（AES-256-GCM / SM4-GCM / Ed25519 / SM2）、指纹生成引擎、AI 验证器
- **Root Daemon Layer** — `tigerd`：通过 `app_process` 启动的 Root 守护进程，执行 iptables / eBPF / 文件系统 / wm 命令

支持 Magisk / KernelSU / APatch 三大 Root 框架 + LSPosed / LSPosed_mod Xposed 框架。

### Design Goals

1. **深度伪装**：覆盖 Java API / Native / 文件系统 / 内核接口四层，无死角
2. **关联一致性**：所有伪装字段来自同一真机指纹，经 AI 校验自然度
3. **反检测**：对抗 Root / Xposed / Frida / 模拟器检测，堆栈无痕
4. **可扩展**：WASM 插件系统支持热加载、沙箱隔离、社区生态
5. **安全**：E2E 加密云同步、国密/国际双算法、设备绑定密钥
6. **性能**：Hook 开销 < 1ms/call，tigerd 内存 < 20MB，UI 60fps

### Competitor Analysis (熊猫玩机 v1.432)

从 `apktool_out/` 反编译结果分析：

| 维度 | 熊猫玩机 | Tiger (目标) |
|------|----------|-------------|
| 架构 | Flutter + Kotlin Xposed + libwasmtime_bridge.so + libz9_sec.so | Flutter + Kotlin Xposed + libtiger_core.so (Rust) + tigerd |
| Root 框架 | Magisk/KSU/APatch | 同 + 自动探测 + Shamiko/KPM 协同 |
| 进程模型 | `:boot` 进程 + OAIDService | `:boot` 进程 + tigerd (独立 app_process) |
| 配置共享 | ContentProvider (`me.caz.z9.config`) | ContentProvider (`com.tiger.mask.config`) + Unix Socket |
| WASM | libwasmtime_bridge.so (基础) | Wasmtime 完整沙箱 + tigerdk SDK + 插件市场 |
| 加密 | libz9_sec.so (未知算法) | AES-256-GCM / SM4-GCM + HMAC + Keystore |
| WebView | 基础 UA 修改 | Canvas/WebGL/Audio/Font/UA 五维防御 |
| 网络 | iptables 代理 | iptables + eBPF + 流量录制重放 |
| AI | 无 | TFLite 自然度评分 |
| 5G/eSIM | 无 | 完整 NR 参数 + eSIM profile |

---

## Architecture

### High-Level Architecture Diagram

```mermaid
graph TB
    subgraph "User Device (Rooted Android 10-15)"
        subgraph "Tiger App Process"
            UI[Flutter UI<br/>Material 3]
            FC[Flutter MethodChannel]
            KP[Kotlin Platform Layer]
            RC[Rust FFI Bridge<br/>libtiger_core.so]
        end

        subgraph "Boot Process (:boot)"
            BG[BootGuard Service]
            CP[ConfigProvider<br/>ContentProvider]
            NP[NotificationProvider]
            OK[OneKeyProvider]
        end

        subgraph "tigerd Process (app_process)"
            TD[Root Daemon - tigerd]
            IPT[iptables Controller]
            EBPF[eBPF Loader]
            FS[Filesystem Ops]
            WM[Window Manager Cmds]
        end

        subgraph "Target App Process (per-app)"
            XM[Xposed Module<br/>Hook Engine]
            DM[DeviceMask Hooks]
            SM[SimMask Hooks]
            AH[AppHide Hooks]
            LM[LocationMask Hooks]
            WS[WebViewShield]
            FK[FridaKiller]
            HT[HookTracer]
        end

        subgraph "Rust Core (libtiger_core.so)"
            FG[Fingerprint Generator]
            PE[Plugin Engine<br/>Wasmtime WASM Runtime]
            CR[Crypto Module<br/>AES/SM4/Ed25519/SM2]
            AV[AI Validator<br/>TFLite]
            DB[DeviceDB<br/>10K+ fingerprints]
            RDG[Random Data Generator]
        end

        subgraph "Root Framework"
            MG[Magisk / KernelSU / APatch]
            LSP[LSPosed / LSPosed_mod]
        end
    end

    subgraph "Cloud Services"
        CS[Cloud Sync Server<br/>E2E Encrypted Blob Store]
        DU[DeviceDB Update Server<br/>Ed25519 Signed]
    end

    UI --> FC
    FC --> KP
    KP --> RC
    RC --> FG
    RC --> PE
    RC --> CR
    RC --> AV
    RC --> DB
    RC --> RDG

    KP --> CP
    CP --> XM
    BG --> TD
    BG --> CP

    TD --> IPT
    TD --> EBPF
    TD --> FS
    TD --> WM

    XM --> DM
    XM --> SM
    XM --> AH
    XM --> LM
    XM --> WS
    XM --> FK
    XM --> HT

    MG --> LSP
    LSP --> XM

    UI --> CS
    DB --> DU
```

### Process Model

```mermaid
graph LR
    subgraph "Process Boundaries"
        P1["com.tiger.mask<br/>(Main App)"]
        P2["com.tiger.mask:boot<br/>(Boot Service)"]
        P3["tigerd<br/>(Root Daemon via app_process)"]
        P4["target.app.process<br/>(Xposed Module injected)"]
    end

    P1 -->|"MethodChannel"| P2
    P2 -->|"Unix Socket<br/>/dev/socket/tigerd"| P3
    P2 -->|"ContentProvider<br/>content://com.tiger.mask.config"| P4
    P1 -->|"ContentProvider"| P4
    P3 -->|"iptables/eBPF/fs"| P4
```

### IPC Mechanisms

| Source → Target | Mechanism | Data Format | Auth |
|----------------|-----------|-------------|------|
| Flutter → Kotlin | MethodChannel | JSON/Binary | In-process |
| Kotlin → Rust | JNI/FFI | Protobuf-encoded bytes | In-process |
| App → :boot | Binder (ContentProvider) | Bundle | Package signature |
| :boot → tigerd | Unix Domain Socket | Length-prefixed Protobuf | UID check + HMAC |
| :boot → Xposed | ContentProvider query/call | Bundle (encrypted payload) | Package signature |
| Xposed → Rust | Direct JNI (loaded in target) | FFI structs | N/A (same process) |
| App → Cloud | HTTPS (TLS 1.3 + cert pin) | AES-256-GCM encrypted blob | Argon2id-derived key |

---


## Components and Interfaces

### Component Dependency Diagram

```mermaid
graph TD
    subgraph "Flutter UI Layer"
        HomePage[Home Page]
        ProfileMgr[Profile Manager UI]
        DeviceEditor[Device Editor UI]
        LocationUI[Location Map UI]
        ProxyUI[Proxy Config UI]
        PluginUI[Plugin Manager UI]
        TracerUI[Hook Tracer UI]
        SettingsUI[Settings UI]
    end

    subgraph "Kotlin Platform Layer"
        PlatformBridge[PlatformBridge.kt]
        RootDetector[RootFrameworkDetector.kt]
        XposedRegistrar[XposedModuleRegistrar.kt]
        TigerdClient[TigerdSocketClient.kt]
        ConfigProviderImpl[ConfigProviderImpl.kt]
        BootGuardImpl[BootGuardService.kt]
        OneKeyImpl[OneKeyProviderImpl.kt]
        CertInstallerImpl[CertInstallerImpl.kt]
    end

    subgraph "Xposed Module (runs in target process)"
        HookMain[HookMain.kt - Entry Point]
        HookDispatcher[HookDispatcher.kt]
        DeviceMaskHook[DeviceMaskHook.kt]
        SimMaskHook[SimMaskHook.kt]
        AppHideHook[AppHideHook.kt]
        LocationMaskHook[LocationMaskHook.kt]
        WebViewShieldHook[WebViewShieldHook.kt]
        SensorHook[SensorMaskHook.kt]
        BatteryHook[BatteryMaskHook.kt]
        CameraHook[CameraMaskHook.kt]
        BluetoothHook[BluetoothMaskHook.kt]
        BiometricHook[BiometricBypassHook.kt]
        DetectionHook[DetectionEvasionHook.kt]
        FridaKillerHook[FridaKillerHook.kt]
        HoneyPotHook[HoneyPotHook.kt]
        IntegrityHook[IntegrityBypassHook.kt]
        LocaleHook[LocaleOverrideHook.kt]
        ProcHook[ProcFsHook.kt]
        NativeHook[NativeMethodHook.kt]
    end

    subgraph "Rust Core (libtiger_core.so)"
        FingerprintGen[fingerprint_gen.rs]
        DeviceDatabase[device_db.rs]
        CryptoEngine[crypto.rs]
        WasmRuntime[plugin_engine.rs]
        AIValidator[ai_validator.rs]
        RandomGen[random_data_gen.rs]
        NmeaGen[nmea_generator.rs]
        ConfigCrypto[config_crypto.rs]
        CloudSyncCore[cloud_sync.rs]
        ScheduleCore[schedule_engine.rs]
    end

    subgraph "tigerd (Root Daemon)"
        DaemonMain[daemon_main.rs]
        IptablesCtrl[iptables_ctrl.rs]
        EbpfLoader[ebpf_loader.rs]
        FsOps[fs_operations.rs]
        WmCtrl[wm_controller.rs]
        CertOps[cert_operations.rs]
        TrafficRecord[traffic_recorder.rs]
        MockCleaner[mock_cleaner.rs]
    end

    ProfileMgr --> PlatformBridge
    PlatformBridge --> ConfigProviderImpl
    PlatformBridge --> TigerdClient
    ConfigProviderImpl --> HookDispatcher
    HookDispatcher --> DeviceMaskHook
    HookDispatcher --> SimMaskHook
    HookDispatcher --> AppHideHook
    HookDispatcher --> LocationMaskHook
    HookDispatcher --> WebViewShieldHook
    TigerdClient --> DaemonMain
```

### Core Interfaces

#### 1. Flutter ↔ Kotlin Platform Bridge

```kotlin
// PlatformBridge.kt - MethodChannel handler
interface TigerPlatformApi {
    // Profile Management
    fun createProfile(name: String, template: String?): ProfileResult
    fun activateProfile(profileId: String): ActivationResult
    fun deleteProfile(profileId: String): Boolean
    fun duplicateProfile(profileId: String, newName: String): ProfileResult
    fun exportProfile(profileId: String, password: String): ByteArray
    fun importProfile(data: ByteArray, password: String): ProfileResult
    fun listProfiles(): List<ProfileSummary>
    fun getActiveProfile(): ProfileDetail?

    // Device Generation
    fun generateFingerprint(model: String?, constraints: Map<String, Any>?): FingerprintResult
    fun validateFingerprint(profileId: String): ValidationScore
    fun searchDeviceDb(query: String): List<DeviceEntry>

    // Root & Framework
    fun detectRootFramework(): RootFrameworkInfo
    fun checkXposedStatus(): XposedStatus
    fun getTigerdStatus(): DaemonStatus

    // Proxy & Network
    fun configureProxy(appUid: Int, config: ProxyConfig): Boolean
    fun startEbpfMonitor(appUid: Int): Boolean
    fun getTrafficStats(appUid: Int): TrafficStats

    // Location
    fun setMockLocation(lat: Double, lng: Double, config: LocationConfig): Boolean
    fun importGpxRoute(gpxData: ByteArray): RouteInfo
    fun startRoutePlayback(routeId: String, speed: Double): Boolean

    // Plugin
    fun loadPlugin(wasmBytes: ByteArray, signature: ByteArray): PluginResult
    fun unloadPlugin(pluginId: String): Boolean
    fun listPlugins(): List<PluginInfo>

    // Automation
    fun createSchedule(rule: ScheduleRule): String
    fun deleteSchedule(scheduleId: String): Boolean
    fun executeOneKey(method: String, args: Bundle): Bundle

    // Cloud
    fun syncToCloud(profileIds: List<String>): SyncResult
    fun pullFromCloud(): List<CloudProfileEntry>

    // Tracer
    fun enableTracer(filters: TracerFilter): Boolean
    fun disableTracer(): Boolean
    fun getTraceEntries(offset: Int, limit: Int): List<TraceEntry>
}
```

#### 2. Kotlin ↔ Rust FFI Bridge

```rust
// lib.rs - JNI exports from libtiger_core.so
#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_generateFingerprint(
    env: JNIEnv, _: JClass,
    model: JString,
    constraints_json: JString,
) -> jbyteArray; // Returns Protobuf-encoded DeviceFingerprint

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_validateFingerprint(
    env: JNIEnv, _: JClass,
    fingerprint_proto: jbyteArray,
) -> jfloat; // Returns 0.0-100.0 naturalness score

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_encryptProfile(
    env: JNIEnv, _: JClass,
    profile_json: jbyteArray,
    mode: jint, // 0=AES-256-GCM, 1=SM4-GCM
) -> jbyteArray; // Returns encrypted blob with HMAC

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_decryptProfile(
    env: JNIEnv, _: JClass,
    encrypted_blob: jbyteArray,
    mode: jint,
) -> jbyteArray; // Returns decrypted profile JSON

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_loadWasmPlugin(
    env: JNIEnv, _: JClass,
    wasm_bytes: jbyteArray,
    signature: jbyteArray,
    capabilities_json: JString,
) -> jlong; // Returns plugin handle

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_queryDeviceDb(
    env: JNIEnv, _: JClass,
    query: JString,
    limit: jint,
) -> jbyteArray; // Returns Protobuf-encoded DeviceEntry list

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_generateNmea(
    env: JNIEnv, _: JClass,
    lat: jdouble, lng: jdouble,
    altitude: jdouble, speed: jdouble,
    satellite_count: jint,
) -> jbyteArray; // Returns NMEA sentence strings

#[no_mangle]
pub extern "C" fn Java_com_tiger_mask_native_TigerCore_deriveKey(
    env: JNIEnv, _: JClass,
    hardware_seed: jbyteArray,
    purpose: jint,
) -> jbyteArray; // Returns derived 256-bit key
```

#### 3. ConfigProvider Interface (Cross-Process)

```kotlin
// ConfigProviderImpl.kt
class TigerConfigProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.tiger.mask.config"
        const val URI_PROFILE = "content://com.tiger.mask.config/profile"
        const val URI_PER_APP = "content://com.tiger.mask.config/per_app"
        const val URI_HOOK_CONFIG = "content://com.tiger.mask.config/hooks"
        const val URI_TRACER = "content://com.tiger.mask.config/tracer"
    }

    // Methods exposed via ContentProvider.call()
    // call("getActiveProfile", targetPkg, extras) -> Bundle with encrypted profile
    // call("getPerAppRules", targetPkg, extras) -> Bundle with per-app overrides
    // call("reportHookTrace", null, traceBundle) -> null (fire-and-forget)
    // call("getPluginHooks", pluginId, extras) -> Bundle with dynamic hook defs
    // call("notifyProfileChanged", null, extras) -> triggers re-read in all modules

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // Verify caller signature matches com.tiger.mask
        if (!verifyCallerSignature()) return null
        // Decrypt and serve configuration
        // ...
    }
}
```

#### 4. tigerd Socket Protocol

```protobuf
// tigerd_protocol.proto
syntax = "proto3";

message TigerdRequest {
    string request_id = 1;
    bytes hmac = 2; // HMAC-SHA256 of payload
    oneof command {
        IptablesCmd iptables = 10;
        EbpfCmd ebpf = 11;
        FsCmd filesystem = 12;
        WmCmd window_manager = 13;
        CertCmd certificate = 14;
        CleanCmd mock_clean = 15;
        TrafficCmd traffic = 16;
        StatusCmd status = 17;
    }
}

message IptablesCmd {
    enum Action { ADD = 0; DELETE = 1; FLUSH = 2; }
    Action action = 1;
    int32 target_uid = 2;
    string proxy_type = 3; // "socks5" | "http" | "https"
    string proxy_host = 4;
    int32 proxy_port = 5;
    repeated string bypass_domains = 6;
    bool fail_closed = 7;
    string chain_config_json = 8; // For proxy chains
    string custom_dns = 9;
}

message EbpfCmd {
    enum Action { LOAD = 0; UNLOAD = 1; QUERY_STATS = 2; }
    Action action = 1;
    int32 target_uid = 2;
    string program_path = 3;
}

message FsCmd {
    enum Action { HIDE_PATH = 0; UNHIDE_PATH = 1; BIND_MOUNT = 2; COPY = 3; DELETE = 4; }
    Action action = 1;
    string source_path = 2;
    string target_path = 3;
    int32 permissions = 4;
}

message WmCmd {
    enum Action { SET_SIZE = 0; RESET_SIZE = 1; SET_DENSITY = 2; RESET_DENSITY = 3; }
    Action action = 1;
    int32 width = 2;
    int32 height = 3;
    int32 density = 4;
}

message CertCmd {
    enum Action { INSTALL = 0; UNINSTALL = 1; LIST = 2; }
    Action action = 1;
    bytes cert_data = 2;
    string cert_hash = 3;
    bool use_module_method = 4; // Generate Magisk/KSU module
}

message TigerdResponse {
    string request_id = 1;
    bool success = 2;
    string error_message = 3;
    bytes payload = 4;
}
```

#### 5. Xposed Module Hook Dispatcher

```kotlin
// HookDispatcher.kt - Central hook routing
class HookDispatcher(
    private val configProvider: ConfigReader,
    private val pluginBridge: PluginBridge,
    private val tracer: HookTracer?,
) {
    private val hookModules = mapOf(
        "device" to DeviceMaskHook::class,
        "sim" to SimMaskHook::class,
        "app_hide" to AppHideHook::class,
        "location" to LocationMaskHook::class,
        "webview" to WebViewShieldHook::class,
        "sensor" to SensorMaskHook::class,
        "battery" to BatteryMaskHook::class,
        "camera" to CameraMaskHook::class,
        "bluetooth" to BluetoothMaskHook::class,
        "biometric" to BiometricBypassHook::class,
        "detection" to DetectionEvasionHook::class,
        "frida_killer" to FridaKillerHook::class,
        "honey_pot" to HoneyPotHook::class,
        "integrity" to IntegrityBypassHook::class,
        "locale" to LocaleOverrideHook::class,
    )

    fun initializeForPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val targetPkg = lpparam.packageName
        val config = configProvider.getConfigForPackage(targetPkg) ?: return

        // Check whitelist (excluded apps)
        if (config.isWhitelisted) return

        // Initialize enabled hook modules based on per-app rules
        for ((category, enabled) in config.enabledCategories) {
            if (!enabled) continue
            hookModules[category]?.let { hookClass ->
                val instance = hookClass.constructors.first().call(config, tracer)
                (instance as BaseHookModule).install(lpparam)
            }
        }

        // Load dynamic plugin hooks
        pluginBridge.getPluginHooks(targetPkg).forEach { pluginHook ->
            pluginHook.install(lpparam)
        }
    }
}
```

#### 6. WASM Plugin SDK Interface (tigerdk)

```rust
// tigerdk/src/lib.rs - Plugin-facing API
#![no_std]

/// Declare a hook on a Java method
#[macro_export]
macro_rules! tiger_hook {
    (class = $class:expr, method = $method:expr, params = [$($param:expr),*]) => { /* ... */ };
}

/// Declare a hook on a Java field
#[macro_export]
macro_rules! tiger_field_hook {
    (class = $class:expr, field = $field:expr) => { /* ... */ };
}

/// Host-provided functions (imported from Tiger runtime)
extern "C" {
    /// Get current profile field value
    pub fn tiger_get_profile_field(field_name_ptr: *const u8, field_name_len: u32, out_ptr: *mut u8, out_len: *mut u32) -> i32;

    /// Register a hook handler
    pub fn tiger_register_hook(hook_def_ptr: *const u8, hook_def_len: u32, handler_fn_idx: u32) -> i32;

    /// Log a message
    pub fn tiger_log(level: u32, msg_ptr: *const u8, msg_len: u32);

    /// Access DeviceDB
    pub fn tiger_query_device_db(query_ptr: *const u8, query_len: u32, out_ptr: *mut u8, out_len: *mut u32) -> i32;

    /// Generate random data using Rust crypto
    pub fn tiger_random_bytes(out_ptr: *mut u8, len: u32) -> i32;

    /// Send message to another plugin via message bus
    pub fn tiger_send_message(target_plugin_ptr: *const u8, target_len: u32, msg_ptr: *const u8, msg_len: u32) -> i32;

    /// Receive pending messages
    pub fn tiger_recv_message(out_ptr: *mut u8, out_len: *mut u32) -> i32;
}

/// Plugin entry point - called on load
#[no_mangle]
pub extern "C" fn tiger_plugin_init() -> i32;

/// Plugin cleanup - called on unload
#[no_mangle]
pub extern "C" fn tiger_plugin_destroy();

/// Hook handler signature
/// Returns: modified value as serialized bytes, or null ptr for passthrough
pub type HookHandler = extern "C" fn(
    method_name_ptr: *const u8, method_name_len: u32,
    args_ptr: *const u8, args_len: u32,
    out_ptr: *mut u8, out_len: *mut u32,
) -> i32;
```


---

## Data Models

### Profile Data Model

```mermaid
erDiagram
    PROFILE {
        string id PK "UUID v4"
        string name "Unique display name"
        int version "Schema version"
        timestamp created_at
        timestamp updated_at
        bool is_active
        string encryption_mode "aes256gcm | sm4gcm"
    }

    DEVICE_CONFIG {
        string profile_id FK
        string brand
        string model
        string manufacturer
        string product
        string device
        string hardware
        string board
        string display
        string fingerprint "brand/product/device:ver/id/inc:type/tags"
        string serial
        string host
        string build_id
        string tags
        string type
        long time
        string bootloader
        string radio
        string user
        string cpu_abi
        string cpu_abi2
        string[] supported_abis
        int sdk_int
        string version_release
        string security_patch
        string version_incremental
        string codename
        string base_os
        string android_id "16-char hex"
        string imei "15-digit Luhn-valid"
        string imei2
        string meid
        string mac_wifi "XX:XX:XX:XX:XX:XX"
        string mac_bluetooth
        string mac_eth
        string widevine_id "Base64"
        string gsf_id
    }

    DISPLAY_CONFIG {
        string profile_id FK
        int width_pixels
        int height_pixels
        float density
        int density_dpi
        float scaled_density
        float xdpi
        float ydpi
        int refresh_rate "60|90|120|144"
        int[] supported_refresh_rates
        bool physical_override "Use wm commands"
    }

    SIM_CONFIG {
        string profile_id FK
        int slot "0 or 1"
        string operator_code "MCC+MNC"
        string operator_name
        string country_iso
        string sim_serial
        string subscriber_id "IMSI"
        string line1_number
        int network_type
        int phone_type
        int sim_state
        string eid "eSIM EID"
        string esim_profile_json
    }

    FIVE_G_CONFIG {
        string profile_id FK
        int nr_band
        int ssb_index
        long gnb_id
        int rsrp_ss
        int rsrq_ss
        int sinr_ss
    }

    LOCATION_CONFIG {
        string profile_id FK
        double latitude
        double longitude
        double altitude
        float speed
        float bearing
        float accuracy
        float vertical_accuracy
        int satellite_count
        string cell_info_json "CellIdentity + SignalStrength"
        string wifi_scan_json "BSSID/RSSI/SSID list"
        bool joystick_enabled
        string gpx_route_id
        float route_speed_multiplier
    }

    APP_HIDE_CONFIG {
        string profile_id FK
        string[] hidden_packages
        bool hide_tiger_self
        bool hide_lsposed
        bool hide_magisk
        bool hide_kernelsu
        bool hide_apatch
    }

    WEBVIEW_CONFIG {
        string profile_id FK
        string user_agent
        string sec_ch_ua
        string platform
        int hardware_concurrency
        float device_memory
        string[] languages
        string gpu_vendor
        string gpu_renderer
        string gl_version
        string[] gl_extensions
        string[] font_list
        bytes canvas_noise_seed "32 bytes"
        bytes audio_noise_seed "32 bytes"
        bytes webgl_noise_seed "32 bytes"
    }

    BATTERY_CONFIG {
        string profile_id FK
        int capacity_percent
        int status "charging|discharging|full|not_charging"
        int temperature_tenths
        int voltage_mv
        string technology
        int health
        int design_capacity_mah
        int charge_cycles
    }

    CPU_CONFIG {
        string profile_id FK
        string cpu_model
        int core_count
        int[] frequencies_mhz
        string architecture
    }

    MEMORY_CONFIG {
        string profile_id FK
        long total_ram_bytes
        long available_ram_bytes
    }

    STORAGE_CONFIG {
        string profile_id FK
        long total_internal_bytes
        long free_internal_bytes
        long total_external_bytes
        long free_external_bytes
    }

    CAMERA_CONFIG {
        string profile_id FK
        string cameras_json "id/facing/sensor_size/focal_length/aperture/max_resolution"
    }

    BLUETOOTH_CONFIG {
        string profile_id FK
        string bt_name
        string bt_address
        bool bt_enabled
        string[] bonded_devices_json
    }

    LOCALE_CONFIG {
        string profile_id FK
        string timezone_id
        string language
        string country
        string time_format "12|24"
    }

    SENSOR_CONFIG {
        string profile_id FK
        string sensors_json "vendor/name/resolution/max_range per sensor type"
        bytes noise_seed "32 bytes for natural perturbation"
    }

    PER_APP_RULE {
        string profile_id FK
        string package_name
        bool device_enabled
        bool sim_enabled
        bool location_enabled
        bool app_hide_enabled
        bool webview_enabled
        bool battery_enabled
        bool cpu_enabled
        bool memory_enabled
        bool storage_enabled
        bool camera_enabled
        bool bluetooth_enabled
        bool biometric_bypass "off|pass|fail"
        string locale_override_json
        string device_override_json "field-level overrides"
    }

    HONEY_POT_CONFIG {
        string profile_id FK
        string aaid "Google Advertising ID"
        string oaid "Huawei OAID"
        string vaid "Vivo VAID"
        string tifa "Samsung TIFA"
        string fb_referrer
        string install_referrer_json
        string adjust_id
        string appsflyer_id
        string branch_id
        string kochava_id
    }

    INTEGRITY_CONFIG {
        string profile_id FK
        string pif_json "Play Integrity Fix config"
        int widevine_level "1|2|3"
        string verified_boot_state "green|yellow|orange"
        string verity_mode "enforcing"
        bool flash_locked
    }

    PROFILE ||--|| DEVICE_CONFIG : has
    PROFILE ||--|| DISPLAY_CONFIG : has
    PROFILE ||--|{ SIM_CONFIG : "has 1-2"
    PROFILE ||--o| FIVE_G_CONFIG : has
    PROFILE ||--|| LOCATION_CONFIG : has
    PROFILE ||--|| APP_HIDE_CONFIG : has
    PROFILE ||--|| WEBVIEW_CONFIG : has
    PROFILE ||--|| BATTERY_CONFIG : has
    PROFILE ||--|| CPU_CONFIG : has
    PROFILE ||--|| MEMORY_CONFIG : has
    PROFILE ||--|| STORAGE_CONFIG : has
    PROFILE ||--|| CAMERA_CONFIG : has
    PROFILE ||--|| BLUETOOTH_CONFIG : has
    PROFILE ||--|| LOCALE_CONFIG : has
    PROFILE ||--|| SENSOR_CONFIG : has
    PROFILE ||--|{ PER_APP_RULE : "has 0-N"
    PROFILE ||--|| HONEY_POT_CONFIG : has
    PROFILE ||--o| INTEGRITY_CONFIG : has
```

### DeviceDB Entry Schema

```json
{
  "id": "string (UUID)",
  "brand": "Samsung",
  "model": "SM-S918B",
  "marketing_name": "Galaxy S23 Ultra",
  "year": 2023,
  "build": {
    "fingerprint": "samsung/dm3q/dm3q:14/UP1A.231005.007/S918BXXS5CXA1:user/release-keys",
    "product": "dm3q",
    "device": "dm3q",
    "hardware": "qcom",
    "board": "kalama",
    "display": "UP1A.231005.007.S918BXXS5CXA1",
    "bootloader": "S918BXXS5CXA1",
    "radio": "S918BXXS5CXA1",
    "sdk_int": 34,
    "release": "14",
    "security_patch": "2024-01-01",
    "incremental": "S918BXXS5CXA1"
  },
  "display": {
    "width": 1440,
    "height": 3088,
    "density_dpi": 560,
    "refresh_rates": [60, 120]
  },
  "sensors": [
    {"type": 1, "vendor": "STM", "name": "LSM6DSO Accelerometer", "resolution": 0.0012, "max_range": 78.4532}
  ],
  "cameras": [
    {"id": "0", "facing": "back", "megapixels": 200, "focal_length": 6.3, "aperture": 1.7}
  ],
  "gpu": {
    "vendor": "Qualcomm",
    "renderer": "Adreno (TM) 740",
    "gl_version": "OpenGL ES 3.2 V@0615.0 (GIT@a])",
    "extensions": ["GL_OES_EGL_image", "GL_OES_depth_texture", "..."]
  },
  "cpu": {
    "model": "Snapdragon 8 Gen 2",
    "cores": 8,
    "frequencies": [2000, 2800, 3200],
    "architecture": "arm64-v8a"
  },
  "memory_gb": 12,
  "storage_gb": 256,
  "battery_mah": 5000,
  "bluetooth_version": "5.3",
  "nfc": true,
  "fonts": ["Roboto", "NotoSansCJK", "..."],
  "user_agent_template": "Mozilla/5.0 (Linux; Android 14; SM-S918B Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.144 Mobile Safari/537.36",
  "imei_tac": "35397012",
  "mac_oui": ["9C:FC:01", "A4:77:33"]
}
```

### Schedule Rule Model

```json
{
  "id": "string (UUID)",
  "name": "工作日切换工作机",
  "enabled": true,
  "trigger": {
    "type": "cron | event",
    "cron": "0 0 8 * * 1-5",
    "event": {
      "type": "wifi_connected | location_enter | charging_start | battery_low",
      "params": {"ssid": "Office-5G", "threshold": 20}
    }
  },
  "actions": [
    {"type": "switch_profile", "profile_id": "uuid-work"},
    {"type": "randomize_location", "radius_meters": 500},
    {"type": "start_proxy", "config_id": "uuid-proxy-work"}
  ],
  "last_run": "2024-01-15T08:00:00Z",
  "last_result": "success",
  "history": []
}
```

### Cloud Sync Blob Format

```
+-------------------+
| Magic: "TGRS" (4B)|
| Version: u16      |
| Nonce: 12B        |
| Salt: 32B (Argon2)|
| Vector Clock: var |
| Encrypted Payload |
| (AES-256-GCM)     |
| Auth Tag: 16B     |
+-------------------+
```

### Plugin Manifest

```json
{
  "name": "custom-build-hook",
  "version": "1.0.0",
  "author": "developer@example.com",
  "description": "Custom Build.MODEL replacement",
  "min_tiger_version": "1.0.0",
  "capabilities": ["read_profile", "hook_java_method"],
  "hooks": [
    {
      "class": "android.os.Build",
      "field": "MODEL",
      "type": "field_get"
    }
  ],
  "signature": "Ed25519 signature hex"
}
```


---

## Security Design

### Threat Model

```mermaid
graph TD
    subgraph "Threats"
        T1[Target app detects Root/Xposed]
        T2[Target app reads /proc/self/maps]
        T3[Target app uses Frida detection]
        T4[Target app cross-validates fingerprint fields]
        T5[Attacker extracts profile from device]
        T6[Attacker intercepts cloud sync]
        T7[Malicious WASM plugin escapes sandbox]
        T8[Target app detects Tiger via package/process]
        T9[Play Integrity attestation fails]
        T10[Target app behavioral fingerprinting]
    end

    subgraph "Mitigations"
        M1[DetectionEvasion: /proc filtering + stack sanitization]
        M2[FridaKiller: .so scan + port check + magic byte intercept]
        M3[Fingerprint_Generator: correlated fields from DeviceDB]
        M4[ConfigCrypto: AES-256-GCM + device-bound key]
        M5[CloudSync: Argon2id + E2E encryption]
        M6[PluginEngine: Wasmtime sandbox + capability system]
        M7[AppHide: PM + FS + proc + Intent filtering]
        M8[IntegrityBypass: PIF integration + verified boot spoof]
        M9[TrafficRecord: behavioral replay]
    end

    T1 --> M1
    T2 --> M1
    T3 --> M2
    T4 --> M3
    T5 --> M4
    T6 --> M5
    T7 --> M6
    T8 --> M7
    T9 --> M8
    T10 --> M9
```

### Cryptographic Architecture

```mermaid
graph TD
    subgraph "Key Hierarchy"
        HW[Hardware Seed<br/>Real Serial + Keystore HBK]
        MK[Master Key<br/>HKDF-SHA256 from HW seed]
        PK[Profile Encryption Key<br/>HKDF(MK, "profile" || profile_id)]
        EK[Export Key<br/>HKDF(MK, "export" || user_password)]
        CK[Cloud Key<br/>Argon2id(user_passphrase, salt)]
        SK[Signing Key<br/>Ed25519 or SM2]
    end

    HW --> MK
    MK --> PK
    MK --> EK
    MK --> SK
    CK -.->|"Independent"| CK

    subgraph "Operations"
        OP1[Profile at-rest: AES-256-GCM(PK, profile)]
        OP2[Export file: AES-256-GCM(EK, profile) + HMAC-SHA256]
        OP3[Cloud blob: AES-256-GCM(CK, profile)]
        OP4[Config integrity: HMAC-SHA256(MK, config)]
        OP5[Plugin signature: Ed25519.verify(pub, wasm)]
        OP6[DeviceDB update: Ed25519.verify(server_pub, delta)]
    end

    PK --> OP1
    EK --> OP2
    CK --> OP3
    MK --> OP4
    SK --> OP5
```

### Key Storage

| Key | Storage Location | Protection |
|-----|-----------------|------------|
| Master Key seed | Android Keystore (StrongBox/TEE) | Hardware-backed, non-exportable |
| Profile Encryption Keys | Derived at runtime | Never persisted |
| Cloud Passphrase | User memory only | Never stored on device |
| Plugin Signing Public Keys | Embedded in APK + cloud-updatable | Ed25519 public keys |
| DeviceDB Update Public Key | Embedded in libtiger_core.so | Compile-time constant |
| HMAC keys | Derived from Master Key | Per-purpose derivation |

### National Crypto (国密) Mode

When user enables 国密模式:

| Function | International | 国密 |
|----------|--------------|------|
| Symmetric Encryption | AES-256-GCM | SM4-GCM |
| Hash / HMAC | SHA-256 / HMAC-SHA256 | SM3 / HMAC-SM3 |
| Asymmetric Sign | Ed25519 | SM2 |
| Key Derivation | HKDF-SHA256 | HKDF-SM3 |
| Cloud KDF | Argon2id | Argon2id (unchanged) |

### ConfigProvider Security

1. **Caller Verification**: Every `call()` to ConfigProvider verifies the calling package's signature against the hardcoded Tiger APK signing certificate hash
2. **Encrypted Payload**: Profile data transmitted via Bundle is always encrypted with a session key derived from a shared secret (established at module init)
3. **Anti-Replay**: Each response includes a monotonic counter; Xposed module rejects stale responses
4. **Process Isolation**: ConfigProvider runs in `:boot` process, separate from main app (survives app kill)

### WASM Sandbox Security

```mermaid
graph LR
    subgraph "Wasmtime Sandbox"
        P[Plugin WASM]
        API[Tiger Host API<br/>Whitelisted functions only]
    end

    subgraph "Denied"
        FS[Filesystem]
        NET[Network]
        MEM[Other plugin memory]
        JNI[Non-whitelisted JNI]
    end

    P --> API
    P -.->|"DENIED"| FS
    P -.->|"DENIED"| NET
    P -.->|"DENIED"| MEM
    P -.->|"DENIED"| JNI
```

**Sandbox Constraints:**
- Memory limit: 64MB per plugin instance
- CPU time limit: 100ms per hook invocation
- No direct filesystem access
- No network access
- No access to other plugin memory spaces
- Only whitelisted host functions callable
- Capability-based: plugin must declare needed capabilities in manifest
- User must approve capabilities at install time

### Anti-Detection Stack

| Layer | Detection Method | Countermeasure |
|-------|-----------------|----------------|
| Java | `Class.forName("de.robv.android.xposed...")` | Hook ClassLoader to throw ClassNotFoundException |
| Java | Stack trace inspection | Remove Xposed frames from Throwable.getStackTrace() |
| Native | `/proc/self/maps` scanning | Hook `open()` + `read()` for /proc paths, filter entries |
| Native | Frida gadget .so detection | FridaKiller: intercept dlopen/mmap, hide frida-agent |
| Native | Port 27042 connection | Hook `connect()` for Frida default port |
| System | Package manager queries | AppHide: filter from all PM query results |
| System | Process enumeration | Filter /proc/[pid] entries for hidden packages |
| System | File existence checks | Return ENOENT for hidden app paths |
| System | ServiceManager listing | Filter "lspd" and related services |
| Integrity | Play Integrity API | PIF module integration + verified boot spoofing |
| Integrity | SafetyNet attestation | CTS profile match via spoofed Build props |
| Behavioral | Network pattern analysis | Traffic record & replay system |

---

## Implementation Approach

### Technology Stack

| Layer | Technology | Rationale |
|-------|-----------|-----------|
| UI | Flutter 3.x + Material 3 | Cross-platform, competitor uses same, rich widget ecosystem |
| UI State | Riverpod + freezed | Type-safe, testable state management |
| Platform Bridge | Pigeon (type-safe codegen) | Eliminates MethodChannel string errors |
| Xposed Module | Kotlin + LSPosed API | Modern, null-safe, good Xposed ecosystem support |
| Native Core | Rust (no_std capable) | Memory safety, zero-cost abstractions, WASM host |
| WASM Runtime | Wasmtime 17+ | Production-grade, AOT compilation, fuel metering |
| Crypto | ring + sm-crypto crates | Audited implementations, hardware acceleration |
| AI Model | TensorFlow Lite (via Rust bindings) | Small model size, fast inference on mobile |
| Database | SQLCipher (profiles) + embedded SQLite (DeviceDB) | Encrypted at-rest, fast queries |
| IPC | Protobuf (prost crate) | Compact, schema-evolving, cross-language |
| Root Daemon | Rust binary (cross-compiled aarch64) | Memory safe daemon, no GC pauses |
| eBPF | libbpf-rs + custom BPF programs | Kernel-level traffic monitoring |
| Build | Gradle (Android) + Cargo (Rust) + Flutter | Standard toolchain |

### Module Breakdown & Build Structure

```
tiger-device-spoofer/
├── android/                          # Android Gradle project
│   ├── app/                          # Main Flutter host app (com.tiger.mask)
│   │   ├── src/main/kotlin/com/tiger/mask/
│   │   │   ├── MainActivity.kt
│   │   │   ├── PlatformBridge.kt     # Pigeon-generated bridge
│   │   │   ├── boot/
│   │   │   │   ├── BootGuardService.kt
│   │   │   │   ├── ConfigProviderImpl.kt
│   │   │   │   ├── NotificationProvider.kt
│   │   │   │   └── OneKeyProviderImpl.kt
│   │   │   ├── root/
│   │   │   │   ├── RootFrameworkDetector.kt
│   │   │   │   └── TigerdSocketClient.kt
│   │   │   └── cert/
│   │   │       └── CertInstallerImpl.kt
│   │   └── src/main/jniLibs/
│   │       └── arm64-v8a/
│   │           └── libtiger_core.so
│   │
│   └── xposed/                       # Xposed module (separate source set)
│       └── src/main/kotlin/com/tiger/mask/xposed/
│           ├── HookMain.kt           # XposedInit entry
│           ├── HookDispatcher.kt
│           ├── config/
│           │   └── ConfigReader.kt   # Reads from ConfigProvider
│           ├── hooks/
│           │   ├── BaseHookModule.kt
│           │   ├── DeviceMaskHook.kt
│           │   ├── SimMaskHook.kt
│           │   ├── AppHideHook.kt
│           │   ├── LocationMaskHook.kt
│           │   ├── WebViewShieldHook.kt
│           │   ├── SensorMaskHook.kt
│           │   ├── BatteryMaskHook.kt
│           │   ├── CameraMaskHook.kt
│           │   ├── BluetoothMaskHook.kt
│           │   ├── BiometricBypassHook.kt
│           │   ├── DetectionEvasionHook.kt
│           │   ├── FridaKillerHook.kt
│           │   ├── HoneyPotHook.kt
│           │   ├── IntegrityBypassHook.kt
│           │   ├── LocaleOverrideHook.kt
│           │   ├── ProcFsHook.kt
│           │   └── NativeMethodHook.kt
│           ├── native/
│           │   └── NativeBridge.kt   # JNI to libtiger_core.so in target process
│           ├── plugin/
│           │   └── PluginBridge.kt   # Dynamic hook from WASM plugins
│           └── tracer/
│               └── HookTracer.kt
│
├── flutter/                          # Flutter UI module
│   ├── lib/
│   │   ├── main.dart
│   │   ├── app/
│   │   │   ├── router.dart
│   │   │   └── theme.dart
│   │   ├── features/
│   │   │   ├── profile/             # Profile CRUD + editor
│   │   │   ├── device/              # Device mask editor
│   │   │   ├── sim/                 # SIM mask editor
│   │   │   ├── location/            # Map + joystick + GPX
│   │   │   ├── app_hide/            # App selection list
│   │   │   ├── proxy/               # Proxy config
│   │   │   ├── webview/             # WebView shield config
│   │   │   ├── plugin/              # Plugin manager
│   │   │   ├── schedule/            # Automation rules
│   │   │   ├── tracer/              # Hook trace viewer
│   │   │   ├── cloud/               # Cloud sync
│   │   │   ├── integrity/           # Play Integrity tools
│   │   │   ├── mock_data/           # Clean + Generate
│   │   │   └── settings/            # General settings
│   │   ├── shared/
│   │   │   ├── widgets/
│   │   │   └── providers/
│   │   └── generated/               # Pigeon + freezed output
│   └── test/
│
├── rust/                             # Rust workspace
│   ├── Cargo.toml                    # Workspace root
│   ├── tiger_core/                   # Main library (→ libtiger_core.so)
│   │   ├── src/
│   │   │   ├── lib.rs
│   │   │   ├── jni.rs               # JNI entry points
│   │   │   ├── fingerprint_gen.rs
│   │   │   ├── device_db.rs
│   │   │   ├── crypto.rs            # AES/SM4/HMAC/HKDF/Ed25519/SM2
│   │   │   ├── plugin_engine.rs     # Wasmtime host
│   │   │   ├── ai_validator.rs      # TFLite inference
│   │   │   ├── random_data_gen.rs
│   │   │   ├── nmea_generator.rs
│   │   │   ├── config_crypto.rs
│   │   │   ├── cloud_sync.rs
│   │   │   └── schedule_engine.rs
│   │   └── Cargo.toml
│   ├── tigerd/                       # Root daemon binary
│   │   ├── src/
│   │   │   ├── main.rs
│   │   │   ├── socket_server.rs
│   │   │   ├── iptables_ctrl.rs
│   │   │   ├── ebpf_loader.rs
│   │   │   ├── fs_operations.rs
│   │   │   ├── wm_controller.rs
│   │   │   ├── cert_operations.rs
│   │   │   ├── traffic_recorder.rs
│   │   │   └── mock_cleaner.rs
│   │   └── Cargo.toml
│   ├── tigerdk/                      # Plugin SDK crate
│   │   ├── src/lib.rs
│   │   └── Cargo.toml
│   └── tiger_sign/                   # Plugin signing CLI tool
│       ├── src/main.rs
│       └── Cargo.toml
│
├── bpf/                              # eBPF programs (C)
│   ├── traffic_monitor.bpf.c
│   └── Makefile
│
└── docs/
    ├── tigerdk_guide.md
    └── plugin_examples/
```

### Deployment Model

```mermaid
graph TD
    subgraph "Installation Options"
        APK[Tiger APK Install]
        MAG[Magisk Module]
        KSU[KernelSU Module]
        APA[APatch Module]
    end

    subgraph "Runtime Components"
        APP[Tiger App<br/>com.tiger.mask]
        BOOT[":boot" Process<br/>ConfigProvider + BootGuard]
        XMOD[Xposed Module<br/>Registered in LSPosed]
        DAEMON[tigerd<br/>Root daemon via app_process]
    end

    APK --> APP
    APK --> BOOT
    MAG --> XMOD
    KSU --> XMOD
    APA --> XMOD
    BOOT --> DAEMON

    subgraph "Auto-Detection Flow"
        D1{Magisk detected?}
        D2{KernelSU detected?}
        D3{APatch detected?}
        D4[Configure su binary path]
        D5[Register Xposed module]
        D6[Sync Shamiko denylist]
    end

    APP --> D1
    D1 -->|Yes| D4
    D1 -->|No| D2
    D2 -->|Yes| D4
    D2 -->|No| D3
    D3 -->|Yes| D4
    D4 --> D5
    D5 --> D6
```

### Hook Execution Flow

```mermaid
sequenceDiagram
    participant TA as Target App
    participant XM as Xposed Module
    participant HD as HookDispatcher
    participant CP as ConfigProvider
    participant RC as Rust Core
    participant PE as PluginEngine

    Note over TA,PE: App Launch - Module Initialization
    TA->>XM: Zygote fork → handleLoadPackage
    XM->>CP: getConfigForPackage(pkg)
    CP-->>XM: Encrypted config bundle
    XM->>XM: Decrypt + cache config
    XM->>HD: initializeForPackage(lpparam)
    HD->>HD: Install all enabled hook modules
    HD->>PE: Load dynamic plugin hooks

    Note over TA,PE: Runtime - Hook Invocation
    TA->>XM: Build.MODEL access
    XM->>HD: beforeHookedMethod(param)
    HD->>HD: Check per-app rule
    HD->>RC: Get spoofed value (if complex generation needed)
    RC-->>HD: Spoofed value
    HD->>XM: param.setResult(spoofedValue)
    XM-->>TA: Returns spoofed MODEL

    Note over TA,PE: Optional - HookTracer
    HD->>HD: If tracer enabled: log to ring buffer
```

### Performance Budget

| Operation | Target | Measurement |
|-----------|--------|-------------|
| Hook invocation (cached value) | < 0.5ms | Benchmark per hook type |
| Hook invocation (Rust FFI call) | < 2ms | JNI round-trip |
| Hook invocation (WASM plugin) | < 5ms | Wasmtime fuel-metered |
| Profile activation (push to all modules) | < 2s | End-to-end |
| Fingerprint generation | < 500ms | Rust + DeviceDB query |
| AI validation | < 200ms | TFLite inference |
| tigerd command execution | < 100ms | Socket round-trip |
| UI frame rate | 60fps | Flutter DevTools |
| tigerd memory footprint | < 20MB | RSS measurement |
| libtiger_core.so size | < 15MB | Strip + LTO |
| DeviceDB query (full-text) | < 50ms | SQLite FTS5 |

### Android Version Compatibility Matrix

| Feature | Android 10 | Android 11 | Android 12 | Android 13 | Android 14 | Android 15 |
|---------|-----------|-----------|-----------|-----------|-----------|-----------|
| Core Hooks | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| Package visibility | N/A | Workaround | ✓ | ✓ | ✓ | ✓ |
| Foreground service type | Basic | Basic | Required | Required | Required | Required |
| APEX cacerts | N/A | N/A | N/A | N/A | bind mount | bind mount |
| eBPF | Limited | ✓ | ✓ | ✓ | ✓ | ✓ |
| Dynamic color | N/A | N/A | ✓ | ✓ | ✓ | ✓ |
| Predictive back | N/A | N/A | N/A | N/A | Opt-in | Default |


---

## Correctness Properties

*A property is a characteristic or behavior that should hold true across all valid executions of a system—essentially, a formal statement about what the system should do. Properties serve as the bridge between human-readable specifications and machine-verifiable correctness guarantees.*

### Property 1: Profile Persistence Round-Trip

*For any* valid profile data containing all configuration fields (device, sim, location, hidden_apps, per_app_rules, webview, battery, cpu, memory, storage, camera, bluetooth, locale, refresh_rate), creating the profile and then reading it back should produce data identical to the original input.

**Validates: Requirements 1.1**

### Property 2: Profile Deep Copy Independence

*For any* profile, duplicating it and then modifying any field in the copy should leave the original profile completely unchanged. No mutable reference is shared between original and copy.

**Validates: Requirements 1.5**

### Property 3: Profile Export/Import Round-Trip

*For any* valid profile and any export password, exporting the profile to a `.tiger` file and then importing it with the same password should produce a profile with identical field values. Additionally, importing with a different password or with any byte of the file tampered should fail with an HMAC verification error.

**Validates: Requirements 1.8, 1.9**

### Property 4: Field Format Validation Correctness

*For any* IMEI string, the validator accepts it if and only if it is exactly 15 digits and passes the Luhn checksum. *For any* MAC address string, the validator accepts it if and only if it matches `XX:XX:XX:XX:XX:XX` hex format. *For any* MCC/MNC pair, the validator accepts it if and only if MCC is 3 digits (001-999) and MNC is 2-3 digits from the ITU-T database.

**Validates: Requirements 1.3**

### Property 5: Hook Value Substitution

*For any* hooked API method (Build.*, SystemProperties.get(), TelephonyManager.*, Settings.Secure.ANDROID_ID, NetworkInterface.getHardwareAddress(), DisplayMetrics.*, SensorManager.*, BatteryManager.*, CameraManager.*, BluetoothAdapter.*, etc.) and *for any* profile-defined spoofed value for that method, the hook handler should return exactly the profile-defined value when the target app invokes that method.

**Validates: Requirements 2.1, 2.2, 2.3, 2.4, 2.5, 2.6, 2.7, 2.8, 2.9, 3.1, 3.2, 3.3, 3.6, 4.1, 4.2, 4.3, 4.4, 4.5, 4.6, 4.7, 4.8, 6.1, 13.1, 13.3, 18.1, 18.2, 18.3, 18.4, 18.5, 19.1, 19.2, 19.3, 19.4, 19.5**

### Property 6: Fingerprint Generation Consistency

*For any* generated device fingerprint from the Fingerprint_Generator:
1. Build.FINGERPRINT matches the format `{brand}/{product}/{device}:{version}/{id}/{incremental}:{type}/{tags}`
2. IMEI passes Luhn checksum and its TAC (first 8 digits) exists in the known TAC database for the specified model
3. The (brand, model, device, product) tuple exists in DeviceDB as a real device combination
4. MAC address OUI prefix exists in the IEEE OUI database and the locally-administered bit is correctly set to 0
5. All cross-field references are consistent (brand in FINGERPRINT matches brand field, model is a known model for that brand, SDK_INT matches the version.release)

**Validates: Requirements 2.10, 10.1, 10.2, 10.3, 10.4, 10.5**

### Property 7: Display-Model Resolution Consistency

*For any* generated fingerprint with a specific Build.MODEL, the associated display widthPixels × heightPixels should match one of the known resolutions for that model in DeviceDB.

**Validates: Requirements 3.7**

### Property 8: AppHide Package Filtering Completeness

*For any* list of installed packages and *for any* hidden_apps configuration, the filtered result returned by AppHide hooks should contain zero packages that appear in the hidden_apps list. Furthermore, all packages NOT in hidden_apps should remain in the filtered result (no false positives).

**Validates: Requirements 5.1, 5.2, 5.3, 5.4, 5.6**

### Property 9: NMEA Sentence Validity

*For any* valid coordinates (latitude ∈ [-90, 90], longitude ∈ [-180, 180], altitude ≥ 0), the generated NMEA sentences ($GPGGA, $GPRMC, $GPGSV, $GPGSA) should:
1. Have valid checksums (XOR of all characters between $ and *)
2. Contain parseable coordinate fields that, when decoded, are within 0.0001° of the input coordinates
3. Contain valid time fields

**Validates: Requirements 6.3**

### Property 10: Location Source Consistency

*For any* location configuration (lat, lng), the positions reported by GPS, network provider, cell info, and WiFi scan results should all be within 50 meters of each other (measured by haversine distance).

**Validates: Requirements 6.8**

### Property 11: Encryption Round-Trip (AES-256-GCM and SM4-GCM)

*For any* byte sequence (profile data) and *for either* encryption mode (AES-256-GCM or SM4-GCM), encrypting and then decrypting with the same derived key should return the original byte sequence exactly.

**Validates: Requirements 9.1**

### Property 12: HMAC Tamper Detection

*For any* valid configuration file with a correct HMAC (SHA-256 or SM3), modifying any single byte in the payload (but not the HMAC) should cause HMAC verification to fail.

**Validates: Requirements 9.3**

### Property 13: Device-Bound Key Derivation Determinism and Uniqueness

*For any* hardware seed, the key derivation function should be deterministic (same seed → same key). *For any* two distinct hardware seeds, the derived keys should be different (collision resistance).

**Validates: Requirements 9.4**

### Property 14: ConfigProvider Caller Rejection

*For any* calling package whose signature does not match the hardcoded `com.tiger.mask` signing certificate hash, the ConfigProvider should reject the query and return null/empty.

**Validates: Requirements 9.2**

### Property 15: WASM Sandbox Isolation

*For any* WASM plugin module that attempts to call a host function not in the whitelist, the Wasmtime runtime should trap the call and return an error without executing the function.

**Validates: Requirements 8.4**

### Property 16: Per-App Rule Resolution

*For any* target application with per-app rules defined, the configuration resolver should return the per-app override values for enabled categories. *For any* target application without per-app rules (or with a category disabled in per-app rules), the resolver should fall back to the global profile values.

**Validates: Requirements 11.1, 11.2**

### Property 17: Proc Maps Filtering

*For any* `/proc/self/maps` content containing lines with paths matching blacklisted patterns (xposed, magisk, lsposed, kernelsu, apatch, tiger, frida), the filtered output should contain zero lines matching any blacklisted pattern, while preserving all non-matching lines in their original order.

**Validates: Requirements 14.2, 14.3, 14.5**

### Property 18: AI Validator Scores Real Devices High

*For any* device fingerprint sourced directly from DeviceDB (known real device), the AI Validator should produce a naturalness score ≥ 70.

**Validates: Requirements 10.6**

### Property 19: Cloud Sync E2E Round-Trip

*For any* profile data and *for any* passphrase (≥ 12 characters), the cloud sync round-trip (Argon2id key derivation → AES-256-GCM encryption → decryption with same passphrase) should return the original profile data. Decryption with a different passphrase should fail.

**Validates: Requirements 25.1, 25.2, 25.3, 25.4**

### Property 20: Vector Clock Conflict Detection

*For any* two vector clocks where neither dominates the other (concurrent modifications), the conflict detection function should return true. *For any* two vector clocks where one strictly dominates, conflict detection should return false.

**Validates: Requirements 25.5**

### Property 21: Random Data Generator Phone Number Consistency

*For any* generated mock dataset (contacts + SMS + call logs), every phone number appearing in SMS sender/receiver fields and call log entries must also exist in the generated contacts list. All generated phone numbers must match valid Chinese mobile format (1[3-9]X-XXXX-XXXX, 11 digits).

**Validates: Requirements 16.1, 16.2, 16.3, 16.6**

### Property 22: Canvas/Audio Noise Determinism

*For any* profile with a fixed canvas_noise_seed, applying the Canvas noise function to the same input image data should always produce identical output (deterministic per-profile). *For any* two profiles with different canvas_noise_seeds, the noise outputs should differ.

**Validates: Requirements 17.2, 17.4**

### Property 23: Schedule Cron Parse Round-Trip

*For any* valid cron expression (matching the supported syntax: second minute hour day month weekday), parsing then serializing then parsing again should produce an equivalent schedule object.

**Validates: Requirements 26.1**

### Property 24: HookTracer Ring Buffer Bounds

*For any* sequence of N trace entries inserted into the ring buffer where N > 10,000, the buffer size should be exactly 10,000 and should contain the most recent 10,000 entries in insertion order.

**Validates: Requirements 27.1, 27.3**

### Property 25: DeviceDB Search Relevance

*For any* search query by brand name, all returned DeviceDB entries should have a brand field matching the query (case-insensitive). *For any* search query by model, all returned entries should contain the query string in their model or marketing_name field.

**Validates: Requirements 28.4**

### Property 26: DeviceDB Update Signature Verification

*For any* signed DeviceDB update payload, tampering with any byte of the payload (while keeping the signature unchanged) should cause Ed25519 signature verification to fail.

**Validates: Requirements 28.6**

### Property 27: Honey-Pot Field Per-Profile Uniqueness

*For any* two distinct profiles, their generated honey-pot tracking identifiers (AAID, OAID, VAID, TIFA, FB referrer, Adjust ID, AppsFlyer ID, Branch ID, Kochava ID) should all be different.

**Validates: Requirements 31.1, 31.2, 31.3, 31.4**

### Property 28: Profile Deletion Completeness

*For any* created profile, after deletion, querying any associated data (device config, SIM config, location config, per-app rules, honey-pot config, etc.) by that profile's ID should return null/empty.

**Validates: Requirements 1.4**


---

## Error Handling

### Error Categories & Strategy

| Category | Examples | Strategy |
|----------|----------|----------|
| **Hook Failure** | Target app uses reflection/obfuscation that breaks hook | Graceful fallback: return original value, log warning |
| **Config Unavailable** | ConfigProvider unreachable from Xposed module | Use last-cached config; if no cache, disable hooks for that app |
| **tigerd Crash** | Daemon OOM or signal kill | BootGuard auto-restart within 30s; iptables rules persist |
| **Plugin Crash** | WASM trap (OOB, stack overflow, fuel exhausted) | Terminate plugin instance, rollback to previous version if available |
| **Crypto Failure** | HMAC mismatch, decryption failure | Reject data, notify user, do NOT fall back to unencrypted |
| **Root Lost** | su binary removed, Magisk uninstalled | Detect on next tigerd command, notify user, disable root-dependent features |
| **Network Failure** | Cloud sync server unreachable | Retry with exponential backoff (max 5 retries), queue for later |
| **DeviceDB Corruption** | SQLite integrity check fails | Re-download full database from update server |
| **Validation Failure** | User enters invalid IMEI/MAC | Show inline error with format hint, prevent save |
| **Capacity Exceeded** | > 200 profiles, ring buffer full | Reject creation with clear message / circular overwrite |

### Error Propagation Flow

```mermaid
graph TD
    subgraph "Xposed Module (Target Process)"
        HE[Hook Exception]
        HE -->|catch| LOG[Log to HookTracer]
        HE -->|fallback| ORIG[Return original value]
    end

    subgraph "tigerd (Root Daemon)"
        DE[Daemon Error]
        DE -->|report| SOCK[Socket response: error]
        DE -->|critical| RESTART[Self-restart]
    end

    subgraph "Rust Core"
        RE[Rust panic/error]
        RE -->|Result::Err| JNI_ERR[JNI exception]
        JNI_ERR -->|catch in Kotlin| UI_ERR[Flutter error state]
    end

    subgraph "Flutter UI"
        UI_ERR --> SNACK[Snackbar / Dialog]
        UI_ERR --> RETRY[Retry button]
    end
```

### Critical Error Scenarios

#### 1. Xposed Module Cannot Reach ConfigProvider

```
Trigger: :boot process killed by system, ContentProvider unavailable
Detection: ContentResolver.call() returns null or throws RemoteException
Response:
  1. Use in-memory cached config (populated at module init)
  2. If no cache: disable all hooks for this app session
  3. Register ContentObserver to detect when provider comes back
  4. Log event to local ring buffer for later diagnosis
```

#### 2. Fingerprint Generation Produces Invalid Combination

```
Trigger: DeviceDB entry has incomplete data, or constraint solver fails
Detection: AI_Validator score < 50 (critically low)
Response:
  1. Retry with different random seed (up to 3 attempts)
  2. If all retries fail: fall back to a known-good template from DeviceDB
  3. Warn user that generated profile may not pass advanced detection
  4. Log the failure case for DeviceDB improvement
```

#### 3. WASM Plugin Exceeds Resource Limits

```
Trigger: Plugin infinite loop, excessive memory allocation
Detection: Wasmtime fuel exhaustion or memory limit trap
Response:
  1. Terminate the plugin instance immediately
  2. Unregister all hooks from that plugin
  3. Mark plugin as "crashed" in UI
  4. If hot-reload was in progress: rollback to previous version
  5. Notify user with crash details
```

#### 4. Proxy Server Unreachable (Fail-Closed)

```
Trigger: Configured SOCKS5/HTTP proxy becomes unreachable
Detection: Connection timeout to proxy (5s default)
Response:
  1. Block ALL traffic from target UID (iptables DROP)
  2. Do NOT fall back to direct connection
  3. Notify user via persistent notification
  4. Retry proxy connection every 30s
  5. Resume traffic only when proxy is reachable again
```

#### 5. Cloud Sync Conflict

```
Trigger: Same profile modified on two devices between syncs
Detection: Vector clock comparison shows concurrent modifications
Response:
  1. Download both versions
  2. Present diff to user in UI
  3. User chooses: keep local / keep remote / merge manually
  4. Update vector clock after resolution
  5. Push resolved version to cloud
```

---

## Testing Strategy

### Testing Pyramid

```mermaid
graph TD
    subgraph "Testing Layers"
        E2E[E2E Tests<br/>Real device + LSPosed<br/>~20 scenarios]
        INT[Integration Tests<br/>tigerd + ConfigProvider + Xposed mock<br/>~100 tests]
        PROP[Property-Based Tests<br/>Rust core + Kotlin logic<br/>28 properties × 100+ iterations]
        UNIT[Unit Tests<br/>All layers<br/>~500 tests]
    end

    E2E --> INT
    INT --> PROP
    PROP --> UNIT
```

### Property-Based Testing Configuration

**Library**: `proptest` (Rust) + `kotest-property` (Kotlin) + `dart_check` (Flutter/Dart)

**Configuration**:
- Minimum 100 iterations per property test
- Seed-based reproducibility for CI
- Shrinking enabled for minimal failing examples

**Tag Format**: Each property test is tagged with:
```
// Feature: tiger-device-spoofer, Property {N}: {property_text}
```

### Test Distribution by Layer

| Layer | Framework | Property Tests | Unit Tests | Integration Tests |
|-------|-----------|---------------|------------|-------------------|
| Rust Core (libtiger_core) | proptest + cargo test | Properties 1-6, 9, 11-13, 18-20, 22-28 | ~200 | ~30 |
| Kotlin Xposed | kotest-property + JUnit5 | Properties 5, 8, 14, 16, 17 | ~150 | ~40 |
| Flutter UI | dart_check + flutter_test | Property 23 (cron parsing) | ~100 | ~20 |
| tigerd | proptest + integration harness | — | ~50 | ~30 |

### Unit Test Focus Areas

- **Specific examples**: Known device fingerprints from DeviceDB produce expected hook values
- **Edge cases**: Empty profile fields, maximum-length strings, Unicode in names
- **Error conditions**: Invalid IMEI (wrong length, bad Luhn), corrupted .tiger files, expired certificates
- **Integration points**: ConfigProvider ↔ Xposed module handshake, tigerd socket protocol parsing

### Integration Test Focus Areas

- **tigerd commands**: iptables rule creation/deletion, eBPF program loading, cert installation
- **Cross-process**: Profile activation propagation timing (< 2s requirement)
- **Root framework**: su binary detection and command execution on Magisk/KSU/APatch
- **Plugin lifecycle**: Load → execute → hot-reload → unload cycle
- **Cloud sync**: Upload → download → decrypt with correct/incorrect passphrase

### E2E Test Scenarios (Real Device)

1. Full profile activation flow: create → generate fingerprint → activate → verify in target app
2. AppHide: install test app, hide Tiger, verify test app cannot detect Tiger
3. Location spoofing: set coordinates, verify Google Maps shows spoofed location
4. Proxy: configure SOCKS5, verify target app traffic routes through proxy
5. Detection evasion: run common root/Xposed detection apps, verify they report clean
6. Play Integrity: run YASNAC/Play Integrity checker, verify DEVICE_INTEGRITY passes
7. WebView: load fingerprint.js test page, verify spoofed values
8. Boot persistence: reboot device, verify Tiger auto-starts and profile is active

### CI/CD Pipeline

```mermaid
graph LR
    PR[Pull Request] --> LINT[Lint + Format]
    LINT --> RUST_TEST[Rust: cargo test<br/>+ proptest]
    LINT --> KT_TEST[Kotlin: ./gradlew test<br/>+ kotest]
    LINT --> DART_TEST[Flutter: flutter test]
    RUST_TEST --> BUILD[Build APK + .so]
    KT_TEST --> BUILD
    DART_TEST --> BUILD
    BUILD --> DEVICE[Device Farm<br/>E2E on Android 12-14]
    DEVICE --> RELEASE[Release Candidate]
```

