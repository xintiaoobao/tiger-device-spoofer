# Design Document: Tiger 2.0 Upgrade

## Overview

Tiger 2.0 是 Tiger Device Spoofer 的重大升级版本，目标是在现有四层混合架构（Flutter UI / Kotlin Xposed / Rust Native / Root Daemon）基础上，实现对竞品 熊猫玩机 v1.432 的全面超越。本次升级涵盖 14 个核心需求领域：

**新增能力：**
- OAID 全厂商拦截服务（华为/OPPO/Vivo/三星/MSA/荣耀）
- 一键换机引擎（单击生成完整关联指纹）
- KernelPatch/APatch Root 框架扩展支持
- 系统 CA 证书跨版本安装
- 开机持久化与守护进程自动重启
- MMKV 高性能存储迁移（替代 SharedPreferences）
- Rust 编译期字符串加密（原生反逆向）
- 原生反调试/反篡改保护
- WASM 应用风险评分引擎
- Android 15 (SDK 36) 平台兼容
- MIUI/HyperOS 专属 Hook
- Bugly 崩溃上报集成
- SOCKS5/HTTP 透明代理（ipt2socks）
- Flutter UI 功能页面补全

**设计原则：**
1. **增量扩展**：在 Tiger 1.0 架构上增量构建，不破坏现有模块接口
2. **进程隔离**：OAID 服务运行在 `:boot` 进程，与主进程生命周期解耦
3. **确定性生成**：所有伪装标识符从 Profile seed 确定性派生，保证一致性
4. **防御纵深**：编译期加密 + 运行时反调试 + 完整性校验三层防护
5. **性能优先**：MMKV 替代 SP，跨进程读取 < 1ms，一键换机 < 500ms
6. **框架无关**：统一 Root 框架抽象层，Magisk/KSU/KPatch/APatch 透明切换

---

## Architecture

### Tiger 2.0 Enhanced Architecture Diagram

```mermaid
graph TB
    subgraph "User Device (Rooted Android 10-15, SDK 36)"
        subgraph "Tiger App Process (com.tiger.mask)"
            UI[Flutter UI<br/>Material 3 + Riverpod]
            FC[Flutter MethodChannel / Pigeon]
            KP[Kotlin Platform Layer]
            RC[Rust FFI Bridge<br/>libtiger_core.so]
            MMKV_APP[MMKV Store<br/>Multi-Process Mode]
            BUGLY[Bugly SDK<br/>Crash Reporter]
        end

        subgraph "Boot Process (:boot)"
            BG[BootGuard Service<br/>Foreground + WatchDog]
            CP[ConfigProvider<br/>MMKV-backed]
            OAID[OAID Spoofing Service<br/>Multi-Manufacturer]
            OK[OneKey Provider]
            NP[Notification Provider]
            MMKV_BOOT[MMKV Store<br/>Shared with App]
        end

        subgraph "tigerd Process (app_process root)"
            TD[Root Daemon - tigerd]
            IPT[iptables Controller]
            IPT2S[ipt2socks Relay]
            EBPF[eBPF Loader]
            FS[Filesystem Ops]
            WM[Window Manager Cmds]
            CERT[Certificate Installer]
        end

        subgraph "Target App Process (per-app)"
            XM[Xposed Module<br/>Hook Engine]
            DM[DeviceMask Hooks]
            SM[SimMask Hooks]
            AH[AppHide Hooks]
            LM[LocationMask Hooks]
            WS[WebViewShield]
            FK[FridaKiller]
            MIUI[MIUI/HyperOS Hooks]
            OAID_H[OAID Hook Intercept]
            ANTID[Anti-Debug Shield]
        end

        subgraph "Rust Core (libtiger_core.so)"
            FG[Fingerprint Generator<br/>+ OneKey Engine]
            PE[Plugin Engine<br/>Wasmtime WASM]
            CR[Crypto Module<br/>+ String Encryption]
            AV[AI Validator]
            RS[Risk Scoring Engine<br/>WASM-based]
            DB[DeviceDB 10K+]
            SEC[Security Module<br/>Anti-Debug/Tamper]
        end

        subgraph "Root Framework Abstraction"
            RFA[Root Framework Manager]
            MG[Magisk]
            KSU[KernelSU]
            KP_ROOT[KernelPatch]
            AP[APatch]
            LSP[LSPosed / LSPosed_mod]
        end
    end

    UI --> FC --> KP --> RC
    RC --> FG & PE & CR & AV & RS & DB & SEC
    KP --> MMKV_APP
    KP --> CP
    BG --> TD & OAID & OK
    CP --> MMKV_BOOT
    CP --> XM
    TD --> IPT & IPT2S & EBPF & FS & WM & CERT
    XM --> DM & SM & AH & LM & WS & FK & MIUI & OAID_H & ANTID
    RFA --> MG & KSU & KP_ROOT & AP
    LSP --> XM
    BUGLY -.-> UI
```

### New Process Communication Paths (Tiger 2.0 Additions)

| Source → Target | Mechanism | Purpose | New in 2.0 |
|----------------|-----------|---------|------------|
| Target App → OAID_Service | Binder (AIDL) | OAID spoofing intercept | ✓ |
| Boot → ipt2socks | Process spawn via tigerd | SOCKS5 relay | ✓ |
| Rust Core → WASM Risk Engine | Wasmtime invoke | App risk scoring | ✓ |
| Flutter → Bugly SDK | In-process | Crash reporting | ✓ |
| All processes → MMKV | mmap shared file | Config read/write | ✓ (replaces SP) |
| RootFrameworkManager → KPatch/APatch | Shell/API | Module management | ✓ |

### OAID Service Architecture

```mermaid
graph LR
    subgraph "Target App Process"
        APP[Target App]
        SDK_HW[Huawei OAID SDK]
        SDK_OP[OPPO/OnePlus SDK]
        SDK_VV[Vivo SDK]
        SDK_SS[Samsung SDK]
        SDK_MSA[MSA SDK]
        SDK_HN[Honor SDK]
    end

    subgraph ":boot Process"
        OAID_SVC[OAIDService<br/>Exported Service]
        AIDL_HW[IOpenDeviceIdentifierService]
        AIDL_OP[IOpenID]
        AIDL_VV[Vivo ContentProvider]
        AIDL_SS[IDeviceIdService]
        AIDL_MSA[IMsaService]
        AIDL_HN[IHonorIdService]
        SEED[Profile Seed<br/>HMAC-SHA256 Derivation]
    end

    APP --> SDK_HW --> AIDL_HW
    APP --> SDK_OP --> AIDL_OP
    APP --> SDK_VV --> AIDL_VV
    APP --> SDK_SS --> AIDL_SS
    APP --> SDK_MSA --> AIDL_MSA
    APP --> SDK_HN --> AIDL_HN

    AIDL_HW & AIDL_OP & AIDL_VV & AIDL_SS & AIDL_MSA & AIDL_HN --> OAID_SVC
    OAID_SVC --> SEED
```

### Boot Persistence & Watchdog Architecture

```mermaid
sequenceDiagram
    participant SYS as Android System
    participant BR as BootReceiver
    participant BG as BootGuardService
    participant WD as WatchDog Thread
    participant TD as tigerd
    participant OAID as OAIDService

    SYS->>BR: ACTION_LOCKED_BOOT_COMPLETED
    BR->>BG: startForegroundService()
    BG->>BG: Create notification channel
    BG->>BG: Start foreground (persistent notification)
    BG->>TD: Launch tigerd via app_process
    BG->>OAID: Start OAID service
    BG->>WD: Start watchdog thread (5s interval)

    loop Every 5 seconds
        WD->>TD: Health check (socket ping)
        alt tigerd dead
            WD->>TD: Restart tigerd
            WD->>BG: Update notification (restarting...)
        end
        WD->>OAID: Check service binding
        alt OAID dead
            WD->>OAID: Rebind service
        end
    end

    Note over WD: Backoff: 3 kills in 60s → exponential delay
```


### Root Framework Abstraction Layer

```mermaid
graph TD
    subgraph "Unified API (RootFrameworkManager)"
        API[installModule / uninstallModule<br/>getSuBinary / executeAsRoot<br/>getFrameworkInfo / checkCapabilities]
    end

    subgraph "Detection Priority Chain"
        D1{/data/adb/magisk?}
        D2{/data/adb/ksu?}
        D3{/data/adb/kpatch?}
        D4{/data/adb/apatch?}
        D5[No Root Detected]
    end

    subgraph "Framework Adapters"
        MA[MagiskAdapter<br/>magiskd socket<br/>Shamiko integration]
        KA[KernelSUAdapter<br/>ksud socket<br/>KSU module API]
        KPA[KernelPatchAdapter<br/>kpm_man API<br/>KPM module format]
        APA[APatchAdapter<br/>apd socket<br/>APatch module API]
    end

    API --> D1
    D1 -->|Yes| MA
    D1 -->|No| D2
    D2 -->|Yes| KA
    D2 -->|No| D3
    D3 -->|Yes| KPA
    D3 -->|No| D4
    D4 -->|Yes| APA
    D4 -->|No| D5
```

### Proxy Engine Architecture (ipt2socks)

```mermaid
graph TD
    subgraph "Target App"
        TA[App Traffic<br/>UID-based routing]
    end

    subgraph "Kernel (iptables)"
        NAT[nat/OUTPUT REDIRECT<br/>--uid-owner target_uid<br/>-j REDIRECT --to-port 1088]
    end

    subgraph "tigerd managed"
        IPT2S[ipt2socks<br/>Local :1088<br/>SOCKS5/HTTP relay]
    end

    subgraph "External"
        PROXY[Upstream Proxy<br/>SOCKS5 / HTTP<br/>host:port + auth]
    end

    TA -->|TCP| NAT
    NAT -->|Redirected| IPT2S
    IPT2S -->|Forwarded| PROXY
    PROXY -->|Internet| WEB[Internet]
```

---

## Components and Interfaces

### New Components in Tiger 2.0

#### 1. OAID Spoofing Service

```kotlin
// OAIDService.kt - Runs in :boot process
class OAIDService : Service() {
    
    // Huawei OAID (com.uodis.opendevice.OPENIDS_SERVICE)
    private val huaweiOaidBinder = object : IOpenDeviceIdentifierService.Stub() {
        override fun getOaid(): String = deriveOaid("huawei")
        override fun isOaidTrackLimited(): Boolean = false
    }
    
    // OPPO/OnePlus (com.heytap.openid.OPEN_ID_SERVICE)
    private val oppoOaidBinder = object : IOpenID.Stub() {
        override fun getSerID(pkgName: String, sign: String, type: Int): String = deriveOaid("oppo")
    }
    
    // Samsung (com.samsung.android.deviceidservice.DEVICEID_SERVICE)
    private val samsungBinder = object : IDeviceIdService.Stub() {
        override fun getOAID(): String = deriveOaid("samsung")
        override fun getTIFA(): String = deriveTifa()
    }
    
    // MSA (com.bun.msa.action.bindto.service)
    private val msaBinder = object : IMsaService.Stub() {
        override fun getOAID(): String = deriveOaid("msa")
    }
    
    // Honor (com.hihonor.id)
    private val honorBinder = object : IHonorIdService.Stub() {
        override fun getOAID(): String = deriveOaid("honor")
    }
    
    override fun onBind(intent: Intent): IBinder? {
        return when (intent.action) {
            "com.uodis.opendevice.OPENIDS_SERVICE" -> huaweiOaidBinder
            "com.heytap.openid.OPEN_ID_SERVICE",
            "action.com.heytap.openid.OPEN_ID_SERVICE" -> oppoOaidBinder
            "action.com.oplus.stdid.ID_SERVICE" -> oppoOaidBinder
            "com.bun.msa.action.bindto.service",
            "com.bun.msa.action.start.service" -> msaBinder
            "com.samsung.android.deviceidservice.DEVICEID_SERVICE" -> samsungBinder
            "com.hihonor.id.service" -> honorBinder
            else -> null
        }
    }
    
    /**
     * Deterministic OAID derivation from Profile seed.
     * HMAC-SHA256(profile_seed, "oaid:" + manufacturer) → UUID format
     */
    private fun deriveOaid(manufacturer: String): String {
        val seed = MmkvConfigStore.getActiveProfileSeed()
        val hmac = TigerCore.hmacSha256(seed, "oaid:$manufacturer".toByteArray())
        return hmac.toUuidFormat() // Convert first 16 bytes to UUID string
    }
}
```

#### 2. OneKey Engine Interface

```kotlin
// OneKeyProviderImpl.kt
class OneKeyProviderImpl : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.tiger.mask.onekey"
    }
    
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        verifyCallerSignature() ?: return null
        
        return when (method) {
            "generate" -> {
                val constraints = extras?.getString("constraints")?.let { 
                    Json.decodeFromString<GenerationConstraints>(it) 
                }
                val result = TigerCore.generateFingerprint(
                    model = extras?.getString("model"),
                    constraintsJson = constraints?.toJson()
                )
                Bundle().apply {
                    putByteArray("fingerprint", result)
                    putBoolean("success", true)
                }
            }
            "apply" -> {
                val profileBytes = extras?.getByteArray("profile") ?: return errorBundle("missing profile")
                applyProfile(profileBytes)
                notifyAllHookInstances()
                Bundle().apply { putBoolean("success", true) }
            }
            else -> null
        }
    }
    
    private fun notifyAllHookInstances() {
        // Notify via MMKV flag + ContentProvider notification
        MmkvConfigStore.incrementProfileVersion()
        context?.contentResolver?.notifyChange(
            Uri.parse("content://com.tiger.mask.config/profile"), null
        )
    }
}
```

#### 3. Root Framework Manager

```kotlin
// RootFrameworkManager.kt
interface RootFrameworkAdapter {
    val frameworkType: FrameworkType
    val version: String
    val capabilities: Set<Capability>
    
    suspend fun installModule(modulePath: String, verifyHash: String? = null): Result<Unit>
    suspend fun uninstallModule(moduleId: String): Result<Unit>
    suspend fun listModules(): Result<List<ModuleInfo>>
    suspend fun executeCommand(command: String): Result<CommandOutput>
    fun getSuBinaryPath(): String
}

enum class FrameworkType { MAGISK, KERNELSU, KERNELPATCH, APATCH, NONE }

enum class Capability {
    MODULE_INSTALL, MODULE_UNINSTALL, ZYGISK, SHAMIKO,
    DENYLIST, SU_GRANT, OVERLAY_FS, KERNEL_MODULE
}

class RootFrameworkManager {
    private var activeAdapter: RootFrameworkAdapter? = null
    
    fun detect(): RootFrameworkAdapter {
        val adapter = when {
            File("/data/adb/magisk").exists() -> MagiskAdapter()
            File("/data/adb/ksu").exists() -> KernelSUAdapter()
            File("/data/adb/kpatch").exists() -> KernelPatchAdapter()
            File("/data/adb/apatch").exists() -> APatchAdapter()
            else -> throw NoRootException("No supported root framework detected")
        }
        activeAdapter = adapter
        return adapter
    }
    
    fun getActiveFramework(): RootFrameworkAdapter = 
        activeAdapter ?: throw IllegalStateException("detect() not called")
}

// KernelPatch-specific adapter
class KernelPatchAdapter : RootFrameworkAdapter {
    override val frameworkType = FrameworkType.KERNELPATCH
    override val version: String get() = readKPatchVersion()
    override val capabilities = setOf(
        Capability.MODULE_INSTALL, Capability.MODULE_UNINSTALL,
        Capability.KERNEL_MODULE, Capability.SU_GRANT
    )
    
    override suspend fun installModule(modulePath: String, verifyHash: String?): Result<Unit> {
        // Verify SHA-256 hash before loading
        if (verifyHash != null) {
            val actualHash = computeSha256(modulePath)
            if (actualHash != verifyHash) {
                return Result.failure(IntegrityException("Hash mismatch: expected=$verifyHash actual=$actualHash"))
            }
        }
        // Use kpm_man equivalent API
        return executeCommand("kpatch module load $modulePath").map { }
    }
}

// APatch-specific adapter
class APatchAdapter : RootFrameworkAdapter {
    override val frameworkType = FrameworkType.APATCH
    override val version: String get() = readAPatchVersion()
    override val capabilities = setOf(
        Capability.MODULE_INSTALL, Capability.MODULE_UNINSTALL,
        Capability.SU_GRANT, Capability.OVERLAY_FS
    )
    
    override suspend fun installModule(modulePath: String, verifyHash: String?): Result<Unit> {
        if (verifyHash != null) {
            val actualHash = computeSha256(modulePath)
            if (actualHash != verifyHash) {
                return Result.failure(IntegrityException("Hash mismatch"))
            }
        }
        // APatch module installation via apd
        return executeCommand("apd module install $modulePath").map { }
    }
}
```

#### 4. Certificate Installer

```kotlin
// CertInstallerImpl.kt
class CertInstallerImpl(
    private val rootFramework: RootFrameworkManager,
    private val tigerdClient: TigerdSocketClient
) {
    /**
     * Install CA certificate into system trust store.
     * Strategy varies by Android version and root framework.
     */
    suspend fun installCertificate(certData: ByteArray, format: CertFormat): Result<CertInstallResult> {
        // 1. Parse and validate certificate
        val cert = parseCertificate(certData, format)
            ?: return Result.failure(CertParseException("Failed to parse certificate"))
        
        // 2. Compute OpenSSL subject hash for filename
        val subjectHash = computeX509NameHash(cert)
        val filename = "${subjectHash}.0"
        
        // 3. Choose installation strategy based on Android version
        val strategy = when {
            Build.VERSION.SDK_INT >= 34 -> ApexCertStrategy(filename)  // Android 14+
            else -> SystemCertStrategy(filename)                        // Android 7-13
        }
        
        // 4. Choose root method based on framework
        val method = when (rootFramework.getActiveFramework().frameworkType) {
            FrameworkType.MAGISK -> MagiskModuleOverlay(filename)
            FrameworkType.KERNELSU -> KsuModuleOverlay(filename)
            FrameworkType.KERNELPATCH -> DirectMountMethod(filename)
            FrameworkType.APATCH -> APatchModuleOverlay(filename)
            else -> return Result.failure(NoRootException("Root required"))
        }
        
        // 5. Execute installation via tigerd
        val cmd = CertCmd(
            action = CertCmd.Action.INSTALL,
            certData = cert.encoded,
            certHash = filename,
            useModuleMethod = method.requiresModule
        )
        return tigerdClient.sendCommand(cmd).map { 
            CertInstallResult(filename, strategy.targetPath) 
        }
    }
    
    suspend fun verifyCertInstalled(certHash: String): Boolean {
        val keyStore = KeyStore.getInstance("AndroidCAStore")
        keyStore.load(null)
        return keyStore.aliases().asSequence().any { alias ->
            alias.contains(certHash.removeSuffix(".0"))
        }
    }
}
```


#### 5. Boot Persistence Service

```kotlin
// BootGuardService.kt (Enhanced for Tiger 2.0)
class BootGuardService : Service() {
    
    private val watchdogInterval = 5_000L // 5 seconds
    private var killCount = 0
    private var lastKillTime = 0L
    private var backoffDelay = 10_000L // Initial backoff: 10s
    
    private val watchdogHandler = Handler(Looper.getMainLooper())
    
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildStatusNotification("Initializing..."))
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_BOOT, ACTION_LOCKED_BOOT -> {
                launchTigerd()
                startOaidService()
                startWatchdog()
            }
            ACTION_CONNECTIVITY_CHANGE,
            ACTION_POWER_CONNECTED,
            ACTION_POWER_DISCONNECTED,
            ACTION_MY_PACKAGE_REPLACED -> {
                ensureServicesRunning()
            }
        }
        return START_STICKY
    }
    
    private fun startWatchdog() {
        watchdogHandler.postDelayed(object : Runnable {
            override fun run() {
                checkTigerdHealth()
                checkOaidServiceHealth()
                updateNotification()
                watchdogHandler.postDelayed(this, watchdogInterval)
            }
        }, watchdogInterval)
    }
    
    private fun checkTigerdHealth() {
        if (!TigerdSocketClient.isAlive()) {
            val now = System.currentTimeMillis()
            if (now - lastKillTime < 60_000) {
                killCount++
            } else {
                killCount = 1
            }
            lastKillTime = now
            
            if (killCount > 3) {
                // Exponential backoff
                Handler(Looper.getMainLooper()).postDelayed({
                    launchTigerd()
                }, backoffDelay)
                backoffDelay = (backoffDelay * 2).coerceAtMost(300_000L) // Max 5 min
            } else {
                launchTigerd()
            }
        } else {
            // Reset backoff on successful health check
            killCount = 0
            backoffDelay = 10_000L
        }
    }
    
    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_BOOT = "com.tiger.mask.BOOT"
        const val ACTION_LOCKED_BOOT = "com.tiger.mask.LOCKED_BOOT"
    }
}
```

#### 6. MMKV Storage Layer

```kotlin
// MmkvConfigStore.kt
object MmkvConfigStore {
    
    private lateinit var mainStore: MMKV      // Main app config
    private lateinit var profileStore: MMKV   // Active profile data (multi-process)
    private lateinit var cacheStore: MMKV     // Risk scores, temp data
    
    fun initialize(context: Context) {
        MMKV.initialize(context)
        
        mainStore = MMKV.mmkvWithID("tiger_main", MMKV.MULTI_PROCESS_MODE)
        profileStore = MMKV.mmkvWithID("tiger_profile", MMKV.MULTI_PROCESS_MODE)
        cacheStore = MMKV.mmkvWithID("tiger_cache", MMKV.MULTI_PROCESS_MODE)
        
        // Migrate from SharedPreferences if needed
        if (!mainStore.getBoolean("migration_complete", false)) {
            migrateFromSharedPreferences(context)
        }
    }
    
    private fun migrateFromSharedPreferences(context: Context) {
        val spNames = listOf("tiger_config", "tiger_profiles", "tiger_per_app")
        var totalMigrated = 0
        
        for (spName in spNames) {
            val sp = context.getSharedPreferences(spName, Context.MODE_PRIVATE)
            val allEntries = sp.all
            val targetStore = when (spName) {
                "tiger_profiles" -> profileStore
                else -> mainStore
            }
            
            // Migrate all entries
            for ((key, value) in allEntries) {
                when (value) {
                    is String -> targetStore.putString(key, value)
                    is Int -> targetStore.putInt(key, value)
                    is Long -> targetStore.putLong(key, value)
                    is Float -> targetStore.putFloat(key, value)
                    is Boolean -> targetStore.putBoolean(key, value)
                    is Set<*> -> targetStore.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
                totalMigrated++
            }
            
            // Verify migration
            val migratedCount = targetStore.allKeys()?.size ?: 0
            if (migratedCount < allEntries.size) {
                Log.e("MMKV", "Migration incomplete for $spName: expected=${allEntries.size} actual=$migratedCount")
                // Don't mark complete, will retry next launch
                return
            }
        }
        
        mainStore.putBoolean("migration_complete", true)
        Log.i("MMKV", "Migration complete: $totalMigrated entries migrated")
    }
    
    // Profile operations (< 1ms read latency)
    fun getActiveProfileSeed(): ByteArray = profileStore.getBytes("active_seed", byteArrayOf())!!
    fun getActiveProfileJson(): String? = profileStore.getString("active_profile", null)
    fun setActiveProfile(profileJson: String, seed: ByteArray) {
        profileStore.putString("active_profile", profileJson)
        profileStore.putBytes("active_seed", seed)
        incrementProfileVersion()
    }
    
    fun incrementProfileVersion() {
        val version = profileStore.getLong("profile_version", 0) + 1
        profileStore.putLong("profile_version", version)
    }
    
    fun getProfileVersion(): Long = profileStore.getLong("profile_version", 0)
    
    // Risk score cache
    fun cacheRiskScore(packageName: String, score: Int, versionCode: Long) {
        cacheStore.putInt("risk_$packageName", score)
        cacheStore.putLong("risk_ver_$packageName", versionCode)
        cacheStore.putLong("risk_ts_$packageName", System.currentTimeMillis())
    }
    
    fun getCachedRiskScore(packageName: String, currentVersionCode: Long): Int? {
        val cachedVersion = cacheStore.getLong("risk_ver_$packageName", -1)
        val cachedTs = cacheStore.getLong("risk_ts_$packageName", 0)
        val ttl = 7 * 24 * 60 * 60 * 1000L // 7 days
        
        if (cachedVersion != currentVersionCode || System.currentTimeMillis() - cachedTs > ttl) {
            return null // Cache miss or expired
        }
        return cacheStore.getInt("risk_$packageName", -1).takeIf { it >= 0 }
    }
}
```

#### 7. Native Security Module (Rust)

```rust
// security/mod.rs - Anti-debug, anti-tamper, string encryption

/// Compile-time string encryption via procedural macro
/// Usage: let s = obfstr!("sensitive string");
/// At compile time: XOR encrypts with per-string random key
/// At runtime: decrypts on access, zeros after use
#[proc_macro]
pub fn obfstr(input: TokenStream) -> TokenStream {
    let lit = parse_macro_input!(input as LitStr);
    let plaintext = lit.value();
    let key: Vec<u8> = (0..plaintext.len())
        .map(|_| rand::random::<u8>())
        .collect();
    let encrypted: Vec<u8> = plaintext.bytes()
        .zip(key.iter())
        .map(|(b, k)| b ^ k)
        .collect();
    
    // Generate decryption code
    quote! {
        {
            static ENCRYPTED: &[u8] = &[#(#encrypted),*];
            static KEY: &[u8] = &[#(#key),*];
            let mut buf = Vec::with_capacity(ENCRYPTED.len());
            for i in 0..ENCRYPTED.len() {
                buf.push(ENCRYPTED[i] ^ KEY[i]);
            }
            let s = unsafe { String::from_utf8_unchecked(buf) };
            // Note: caller must zero after use via SecureString wrapper
            SecureString::new(s)
        }
    }.into()
}

/// Anti-debug checks performed at library load and periodically
pub struct AntiDebugGuard {
    text_section_crc: u32,
    check_interval: Duration,
    running: AtomicBool,
}

impl AntiDebugGuard {
    pub fn initialize() -> Result<Self, SecurityError> {
        // 1. Compute .text section CRC at load time
        let text_crc = Self::compute_text_section_crc()?;
        
        // 2. Perform initial anti-debug checks
        Self::check_ptrace()?;
        Self::check_tracer_pid()?;
        Self::check_frida()?;
        
        let guard = Self {
            text_section_crc: text_crc,
            check_interval: Duration::from_secs(30),
            running: AtomicBool::new(true),
        };
        
        // 3. Start periodic check thread
        guard.start_periodic_checks();
        
        Ok(guard)
    }
    
    fn check_ptrace() -> Result<(), SecurityError> {
        // Attempt self-ptrace; if already traced, this fails
        let result = unsafe { libc::ptrace(libc::PTRACE_TRACEME, 0, 0, 0) };
        if result == -1 {
            return Err(SecurityError::DebuggerDetected("ptrace self-attach failed"));
        }
        // Detach immediately
        unsafe { libc::ptrace(libc::PTRACE_DETACH, 0, 0, 0) };
        Ok(())
    }
    
    fn check_tracer_pid() -> Result<(), SecurityError> {
        let status = std::fs::read_to_string("/proc/self/status")
            .map_err(|_| SecurityError::ProcReadFailed)?;
        for line in status.lines() {
            if line.starts_with("TracerPid:") {
                let pid: i32 = line.split_whitespace()
                    .nth(1)
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(0);
                if pid != 0 {
                    return Err(SecurityError::DebuggerDetected("TracerPid non-zero"));
                }
            }
        }
        Ok(())
    }
    
    fn check_frida() -> Result<(), SecurityError> {
        // Scan /proc/self/maps for Frida artifacts
        let maps = std::fs::read_to_string("/proc/self/maps")
            .map_err(|_| SecurityError::ProcReadFailed)?;
        
        let frida_patterns = [
            "frida-agent", "frida-gadget", "frida-server",
            "linjector", "re.frida.server"
        ];
        
        for line in maps.lines() {
            for pattern in &frida_patterns {
                if line.contains(pattern) {
                    return Err(SecurityError::FridaDetected(line.to_string()));
                }
            }
        }
        
        // Check Frida default port
        if Self::is_port_open(27042) {
            return Err(SecurityError::FridaDetected("port 27042 open"));
        }
        
        Ok(())
    }
    
    fn check_text_integrity(&self) -> Result<(), SecurityError> {
        let current_crc = Self::compute_text_section_crc()?;
        if current_crc != self.text_section_crc {
            return Err(SecurityError::TamperDetected(
                format!("CRC mismatch: expected={:#x} actual={:#x}", 
                    self.text_section_crc, current_crc)
            ));
        }
        Ok(())
    }
    
    fn check_timing_anomaly() -> Result<(), SecurityError> {
        let start = std::time::Instant::now();
        // Execute a known-duration operation (calibrated at init)
        let _ = (0..1000).fold(0u64, |acc, x| acc.wrapping_add(x));
        let elapsed = start.elapsed();
        
        // If > 10x expected (calibrated ~1μs), likely single-stepping
        if elapsed > Duration::from_micros(10) {
            return Err(SecurityError::TimingAnomaly(elapsed));
        }
        Ok(())
    }
    
    fn on_security_violation(&self, error: &SecurityError) {
        // 1. Log to encrypted diagnostic file
        self.log_violation(error);
        // 2. Zero sensitive memory
        self.zero_sensitive_memory();
        // 3. Terminate process
        unsafe { libc::_exit(1) };
    }
}
```

#### 8. Risk Scoring Engine

```rust
// risk_scoring.rs - WASM-based app risk analysis

pub struct RiskScoringEngine {
    wasm_engine: wasmtime::Engine,
    scoring_module: Option<wasmtime::Module>,
    fallback_scorer: BuiltinHeuristicScorer,
}

impl RiskScoringEngine {
    /// Score a target app's fingerprinting aggressiveness (0-100)
    pub fn score_app(&self, apk_analysis: &ApkAnalysis) -> RiskScore {
        // Try WASM plugin first
        if let Some(ref module) = self.scoring_module {
            match self.execute_wasm_scorer(module, apk_analysis) {
                Ok(score) => return score,
                Err(e) => {
                    log::warn!("WASM scorer failed, using fallback: {}", e);
                }
            }
        }
        
        // Fallback to built-in heuristic
        self.fallback_scorer.score(apk_analysis)
    }
    
    fn execute_wasm_scorer(
        &self, 
        module: &wasmtime::Module, 
        analysis: &ApkAnalysis
    ) -> Result<RiskScore, ScoringError> {
        let mut store = wasmtime::Store::new(&self.wasm_engine, ());
        let instance = wasmtime::Instance::new(&mut store, module, &[])?;
        
        let score_fn = instance.get_typed_func::<(i32, i32), i32>(&mut store, "score_app")?;
        
        // Serialize analysis to WASM memory
        let memory = instance.get_memory(&mut store, "memory")
            .ok_or(ScoringError::NoMemory)?;
        let input_bytes = serde_json::to_vec(analysis)?;
        memory.write(&mut store, 0, &input_bytes)?;
        
        let raw_score = score_fn.call(&mut store, (0, input_bytes.len() as i32))?;
        
        Ok(RiskScore {
            total: raw_score.clamp(0, 100) as u8,
            api_score: analysis.sensitive_api_count.min(50) as u8,
            meta_score: analysis.sdk_fingerprints.len().min(50) as u8,
            recommended_level: SpoofingLevel::from_score(raw_score as u8),
        })
    }
}

/// Built-in heuristic scorer (fallback when WASM fails)
struct BuiltinHeuristicScorer;

impl BuiltinHeuristicScorer {
    fn score(&self, analysis: &ApkAnalysis) -> RiskScore {
        let mut score: u32 = 0;
        
        // Sensitive API calls (max 40 points)
        let api_score = (analysis.sensitive_api_count * 2).min(40);
        score += api_score;
        
        // Known fingerprinting SDKs (max 30 points)
        let known_sdks = ["appsflyer", "adjust", "tongdun", "shumei", 
                          "firebase_analytics", "umeng", "talkingdata"];
        let sdk_score = analysis.sdk_fingerprints.iter()
            .filter(|s| known_sdks.iter().any(|k| s.contains(k)))
            .count() as u32 * 10;
        score += sdk_score.min(30);
        
        // Permission count (max 15 points)
        let perm_score = (analysis.permission_count.saturating_sub(10)) * 1;
        score += perm_score.min(15);
        
        // Native libraries (max 15 points)
        let native_score = if analysis.has_native_libs { 10 } else { 0 }
            + if analysis.obfuscation_level > 0.5 { 5 } else { 0 };
        score += native_score;
        
        let total = score.min(100) as u8;
        RiskScore {
            total,
            api_score: api_score.min(100) as u8,
            meta_score: (sdk_score + perm_score + native_score).min(100) as u8,
            recommended_level: SpoofingLevel::from_score(total),
        }
    }
}

#[derive(Debug, Clone)]
pub struct RiskScore {
    pub total: u8,           // 0-100
    pub api_score: u8,       // Sensitive API sub-score
    pub meta_score: u8,      // Metadata sub-score
    pub recommended_level: SpoofingLevel,
}

#[derive(Debug, Clone)]
pub enum SpoofingLevel {
    Minimal,     // 0-25: device model only
    Moderate,    // 26-50: device + SIM + basic IDs
    Aggressive,  // 51-75: all identifiers + sensors
    Maximum,     // 76-100: all hooks + anti-detection + network
}

impl SpoofingLevel {
    fn from_score(score: u8) -> Self {
        match score {
            0..=25 => Self::Minimal,
            26..=50 => Self::Moderate,
            51..=75 => Self::Aggressive,
            _ => Self::Maximum,
        }
    }
}
```


#### 9. Proxy Engine (ipt2socks Integration)

```kotlin
// ProxyEngine.kt
class ProxyEngine(
    private val tigerdClient: TigerdSocketClient,
    private val mmkvStore: MmkvConfigStore
) {
    private var ipt2socksProcess: Process? = null
    private val localPort = 1088
    
    /**
     * Start transparent proxy for specified app UIDs.
     * Uses iptables REDIRECT + ipt2socks relay.
     */
    suspend fun startProxy(config: ProxyConfig, targetUids: List<Int>): Result<Unit> {
        // 1. Deploy ipt2socks binary if needed
        deployIpt2socksBinary()
        
        // 2. Start ipt2socks relay via tigerd
        val ipt2socksCmd = buildIpt2socksCommand(config)
        tigerdClient.sendCommand(TigerdRequest(
            command = ProcessCmd(
                action = ProcessCmd.Action.START,
                binaryPath = getIpt2socksPath(),
                args = ipt2socksCmd,
                uid = 0 // root
            )
        )).getOrThrow()
        
        // 3. Add iptables REDIRECT rules for each target UID
        for (uid in targetUids) {
            val iptCmd = IptablesCmd(
                action = IptablesCmd.Action.ADD,
                targetUid = uid,
                proxyType = config.type.name.lowercase(),
                proxyHost = "127.0.0.1",
                proxyPort = localPort,
                bypassDomains = config.bypassDomains,
                failClosed = config.failClosed
            )
            tigerdClient.sendCommand(TigerdRequest(command = iptCmd)).getOrThrow()
        }
        
        return Result.success(Unit)
    }
    
    suspend fun stopProxy(targetUids: List<Int>): Result<Unit> {
        // 1. Remove iptables rules
        for (uid in targetUids) {
            tigerdClient.sendCommand(TigerdRequest(
                command = IptablesCmd(
                    action = IptablesCmd.Action.DELETE,
                    targetUid = uid
                )
            ))
        }
        
        // 2. Kill ipt2socks process
        tigerdClient.sendCommand(TigerdRequest(
            command = ProcessCmd(
                action = ProcessCmd.Action.STOP,
                binaryPath = getIpt2socksPath()
            )
        ))
        
        return Result.success(Unit)
    }
    
    private fun buildIpt2socksCommand(config: ProxyConfig): List<String> {
        val args = mutableListOf(
            "-s", config.host,
            "-p", config.port.toString(),
            "-l", localPort.toString(),
            "-R" // Enable TCP redirect mode
        )
        
        when (config.type) {
            ProxyType.SOCKS5 -> {
                args.addAll(listOf("-4")) // SOCKS5 mode
                if (config.username != null) {
                    args.addAll(listOf("-u", config.username, "-k", config.password ?: ""))
                }
            }
            ProxyType.HTTP -> {
                args.addAll(listOf("-H")) // HTTP mode
            }
        }
        
        return args
    }
    
    private fun deployIpt2socksBinary() {
        val targetPath = "${context.filesDir}/bin/ipt2socks"
        val targetFile = File(targetPath)
        if (!targetFile.exists() || needsUpdate(targetFile)) {
            context.assets.open("bin/ipt2socks").use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            targetFile.setExecutable(true)
        }
    }
}

data class ProxyConfig(
    val type: ProxyType,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val bypassDomains: List<String> = emptyList(),
    val failClosed: Boolean = true // Block traffic if proxy unreachable
)

enum class ProxyType { SOCKS5, HTTP }
```

#### 10. MIUI/HyperOS Hook Module

```kotlin
// MiuiHookModule.kt
class MiuiHookModule(
    private val config: ProfileConfig,
    private val tracer: HookTracer?
) : BaseHookModule() {
    
    companion object {
        val MIUI_PACKAGES = setOf(
            "com.miui.securitycenter",
            "com.miui.core",
            "com.xiaomi.xmsf"
        )
        
        fun isMiuiDevice(): Boolean {
            return SystemProperties.get("ro.miui.ui.version.name").isNotEmpty() ||
                   SystemProperties.get("ro.mi.os.version.name").isNotEmpty()
        }
    }
    
    override fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (!isMiuiDevice()) return // Skip on non-MIUI ROMs
        if (lpparam.packageName !in MIUI_PACKAGES) return
        
        val isXiaomiProfile = config.deviceConfig.brand.equals("Xiaomi", ignoreCase = true) ||
                              config.deviceConfig.brand.equals("Redmi", ignoreCase = true) ||
                              config.deviceConfig.brand.equals("POCO", ignoreCase = true)
        
        when (lpparam.packageName) {
            "com.miui.securitycenter" -> hookSecurityCenter(lpparam, isXiaomiProfile)
            "com.miui.core" -> hookMiuiCore(lpparam, isXiaomiProfile)
            "com.xiaomi.xmsf" -> hookXmsf(lpparam, isXiaomiProfile)
        }
    }
    
    private fun hookSecurityCenter(lpparam: XC_LoadPackage.LoadPackageParam, isXiaomi: Boolean) {
        // Hook device ID queries in SecurityCenter
        findAndHookMethod(
            "com.miui.securitycenter.device.DeviceIdManager",
            lpparam.classLoader,
            "getDeviceId",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isXiaomi) {
                        param.result = deriveMiuiDeviceId()
                    } else {
                        // Non-Xiaomi profile: suppress MIUI identifiers
                        param.result = ""
                    }
                    tracer?.log("miui.securitycenter.getDeviceId", param.result)
                }
            }
        )
    }
    
    private fun hookMiuiCore(lpparam: XC_LoadPackage.LoadPackageParam, isXiaomi: Boolean) {
        // Hook SystemProperties reads for MIUI-specific props
        val miuiProps = mapOf(
            "ro.miui.ui.version.name" to { if (isXiaomi) deriveMiuiVersion() else "" },
            "ro.miui.ui.version.code" to { if (isXiaomi) deriveMiuiVersionCode() else "" },
            "ro.mi.os.version.name" to { if (isXiaomi) deriveHyperOsVersion() else "" },
            "persist.sys.miui.optimization" to { "true" }
        )
        
        findAndHookMethod(
            "android.os.SystemProperties",
            lpparam.classLoader,
            "get", String::class.java, String::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args[0] as? String ?: return
                    miuiProps[key]?.let { valueProvider ->
                        param.result = valueProvider()
                        tracer?.log("miui.core.sysprop.$key", param.result)
                    }
                }
            }
        )
    }
    
    private fun hookXmsf(lpparam: XC_LoadPackage.LoadPackageParam, isXiaomi: Boolean) {
        // Hook Xiaomi Service Framework device registration
        findAndHookMethod(
            "com.xiaomi.xmsf.push.service.XMPushService",
            lpparam.classLoader,
            "getRegId",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isXiaomi) {
                        param.result = deriveXmsfRegId()
                    } else {
                        param.result = null // Suppress on non-Xiaomi profiles
                    }
                }
            }
        )
    }
    
    private fun deriveMiuiDeviceId(): String {
        val seed = MmkvConfigStore.getActiveProfileSeed()
        return TigerCore.hmacSha256(seed, "miui_device_id".toByteArray())
            .take(32).toHexString()
    }
}
```

#### 11. Crash Reporter Integration

```kotlin
// CrashReporter.kt
object CrashReporter {
    
    fun initialize(context: Context) {
        // Initialize Bugly SDK
        val strategy = CrashReport.UserStrategy(context).apply {
            appChannel = "tiger_internal"
            appVersion = BuildConfig.VERSION_NAME
            isEnableNativeCrashMonitor = true
            setCrashHandleCallback(TigerCrashCallback())
        }
        
        CrashReport.initCrashReport(context, BUGLY_APP_ID, BuildConfig.DEBUG, strategy)
        
        // Set custom crash handler for Xposed hook exceptions
        Thread.setDefaultUncaughtExceptionHandler(TigerUncaughtHandler(
            Thread.getDefaultUncaughtExceptionHandler()
        ))
    }
    
    /**
     * Report Xposed hook exception with context.
     * Strips user-identifiable information before sending.
     */
    fun reportHookException(
        exception: Throwable,
        hookClass: String,
        targetMethod: String,
        targetPackage: String
    ) {
        val sanitized = sanitizeException(exception)
        CrashReport.postCatchedException(sanitized, Thread.currentThread()).apply {
            // Add hook context as extra data (no PII)
            putExtra("hook_class", hookClass)
            putExtra("target_method", targetMethod)
            putExtra("target_package_hash", targetPackage.sha256().take(8))
            putExtra("android_version", Build.VERSION.SDK_INT.toString())
            putExtra("root_framework", RootFrameworkManager.detect().frameworkType.name)
        }
    }
    
    /**
     * Strip all user-identifiable information from crash reports.
     */
    private fun sanitizeException(exception: Throwable): Throwable {
        val sanitizedMessage = exception.message?.let { msg ->
            // Remove potential Profile data, spoofed values, package names
            msg.replace(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "[UUID]")
               .replace(Regex("\\d{15}"), "[IMEI]")
               .replace(Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}"), "[MAC]")
               .replace(Regex("com\\.[a-z]+\\.[a-z.]+"), "[PKG]")
        }
        return RuntimeException(sanitizedMessage, exception.cause).apply {
            stackTrace = exception.stackTrace
        }
    }
    
    private class TigerCrashCallback : CrashReport.CrashHandleCallback() {
        override fun onCrashHandleStart(
            crashType: Int, errorType: String?,
            errorMessage: String?, errorStack: String?
        ): Map<String, String> {
            // Add device context without PII
            return mapOf(
                "tiger_version" to BuildConfig.VERSION_NAME,
                "daemon_status" to (if (TigerdSocketClient.isAlive()) "alive" else "dead"),
                "mmkv_status" to (if (MmkvConfigStore.isInitialized()) "ok" else "failed"),
                "profile_active" to (MmkvConfigStore.getActiveProfileJson() != null).toString()
            )
        }
        
        override fun onCrashHandleStart2GetExtraDatas(): ByteArray? {
            // Native crash: include last 10 hook trace entries (sanitized)
            return null // No extra binary data to avoid PII leakage
        }
    }
}
```


---

## Data Models

### New Data Models for Tiger 2.0

#### OAID Configuration (Extension to HONEY_POT_CONFIG)

```json
{
  "oaid_config": {
    "huawei_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "oppo_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "oplus_std_id": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "vivo_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "samsung_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "samsung_tifa": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "msa_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "honor_oaid": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    "derivation_seed": "base64_encoded_32_bytes",
    "track_limited": false
  }
}
```

All OAID values are deterministically derived: `HMAC-SHA256(profile_seed, "oaid:" + manufacturer)` → first 16 bytes → UUID format.

#### Risk Score Model

```json
{
  "risk_score": {
    "package_name": "com.example.target",
    "version_code": 1234,
    "total_score": 72,
    "api_score": 35,
    "meta_score": 25,
    "runtime_bonus": 12,
    "recommended_level": "aggressive",
    "details": {
      "sensitive_apis": [
        "TelephonyManager.getDeviceId",
        "Settings.Secure.ANDROID_ID",
        "WifiInfo.getMacAddress",
        "Build.SERIAL",
        "SensorManager.getSensorList"
      ],
      "detected_sdks": ["appsflyer", "tongdun"],
      "permission_count": 28,
      "has_native_libs": true,
      "obfuscation_level": 0.7,
      "fingerprint_endpoints": [
        "device-api.example.com",
        "risk.antifraud.cn"
      ]
    },
    "computed_at": "2024-01-15T10:30:00Z",
    "expires_at": "2024-01-22T10:30:00Z"
  }
}
```

#### Proxy Configuration Model

```json
{
  "proxy_config": {
    "id": "uuid",
    "name": "Work Proxy",
    "enabled": true,
    "type": "socks5",
    "host": "proxy.example.com",
    "port": 1080,
    "auth": {
      "username": "user",
      "password": "encrypted_password_base64"
    },
    "target_uids": [10123, 10456],
    "bypass_domains": ["*.local", "10.0.0.0/8"],
    "fail_closed": true,
    "dns_override": "8.8.8.8",
    "ipt2socks_local_port": 1088,
    "status": {
      "connected": true,
      "latency_ms": 45,
      "last_check": "2024-01-15T10:30:00Z",
      "bytes_sent": 1048576,
      "bytes_received": 5242880
    }
  }
}
```

#### Boot Persistence State Model

```json
{
  "boot_persistence": {
    "tigerd_status": "running",
    "tigerd_pid": 1234,
    "tigerd_uptime_seconds": 86400,
    "oaid_service_status": "bound",
    "last_boot_time": "2024-01-15T08:00:00Z",
    "restart_count_since_boot": 2,
    "current_backoff_ms": 10000,
    "kill_history": [
      {"timestamp": "2024-01-15T09:00:00Z", "reason": "system_kill"},
      {"timestamp": "2024-01-15T09:00:05Z", "reason": "oom_adj"}
    ],
    "notification_channel_id": "tiger_daemon_status",
    "active_profile_name": "Work Phone"
  }
}
```

#### MMKV Store Schema

```
tiger_main (MULTI_PROCESS_MODE):
  - migration_complete: Boolean
  - app_version: String
  - root_framework: String (magisk|ksu|kpatch|apatch)
  - auto_start_enabled: Boolean
  - crash_reporting_enabled: Boolean
  - language: String
  - theme_mode: String (light|dark|system)

tiger_profile (MULTI_PROCESS_MODE):
  - active_profile: String (JSON)
  - active_seed: ByteArray (32 bytes)
  - profile_version: Long (monotonic counter)
  - profile_list: String (JSON array of summaries)

tiger_cache (MULTI_PROCESS_MODE):
  - risk_{package}: Int (score 0-100)
  - risk_ver_{package}: Long (version code)
  - risk_ts_{package}: Long (timestamp ms)
  - cert_installed_{hash}: Boolean
  - proxy_status: String (JSON)
```

#### Crash Report Model (Sanitized)

```json
{
  "crash_report": {
    "id": "uuid",
    "type": "native|flutter|xposed",
    "timestamp": "2024-01-15T10:30:00Z",
    "tiger_version": "2.0.0",
    "android_sdk": 34,
    "root_framework": "magisk",
    "daemon_status": "alive",
    "error_type": "SIGSEGV",
    "error_message": "[sanitized]",
    "stack_trace": "...",
    "hook_context": {
      "hook_class": "DeviceMaskHook",
      "target_method": "getDeviceId",
      "target_package_hash": "a1b2c3d4"
    },
    "uploaded": false,
    "upload_attempts": 0,
    "size_bytes": 4096
  }
}
```

#### Certificate Installation Record

```json
{
  "cert_record": {
    "hash": "a1b2c3d4.0",
    "subject_dn": "CN=My CA, O=Research",
    "installed_at": "2024-01-15T10:30:00Z",
    "method": "magisk_module",
    "target_path": "/system/etc/security/cacerts/a1b2c3d4.0",
    "android_version": 34,
    "verified": true
  }
}
```

#### MIUI Hook Configuration

```json
{
  "miui_config": {
    "is_miui_device": true,
    "miui_version": "V14.0.5.0.TKCMIXM",
    "hyperos_version": "1.0.2.0",
    "hooked_packages": [
      "com.miui.securitycenter",
      "com.miui.core",
      "com.xiaomi.xmsf"
    ],
    "suppress_miui_ids": false,
    "derived_miui_device_id": "hex_string_32",
    "derived_xmsf_reg_id": "hex_string_24"
  }
}
```

### Extended tigerd Protocol (New Commands)

```protobuf
// Additional commands for Tiger 2.0

message ProcessCmd {
    enum Action { START = 0; STOP = 1; STATUS = 2; }
    Action action = 1;
    string binary_path = 2;
    repeated string args = 3;
    int32 uid = 4;
    string working_dir = 5;
}

message ProxyStatusCmd {
    string proxy_host = 1;
    int32 proxy_port = 2;
    int32 timeout_ms = 3;
}

message ProxyStatusResponse {
    bool reachable = 1;
    int32 latency_ms = 2;
    string error = 3;
}

// Extended CertCmd for Android 14+ APEX support
message CertCmdV2 {
    enum Action { INSTALL = 0; UNINSTALL = 1; LIST = 2; VERIFY = 3; }
    Action action = 1;
    bytes cert_data = 2;
    string cert_hash = 3;
    bool use_module_method = 4;
    int32 android_sdk_version = 5;
    string apex_cert_path = 6;  // /apex/com.android.conscrypt/cacerts/
    string framework_type = 7;  // magisk|ksu|kpatch|apatch
}
```

---

## Correctness Properties

*A property is a characteristic or behavior that should hold true across all valid executions of a system—essentially, a formal statement about what the system should do. Properties serve as the bridge between human-readable specifications and machine-verifiable correctness guarantees.*

### Property 1: OAID Derivation Determinism and Format Validity

*For any* profile seed (32 random bytes) and *for any* manufacturer string from the set {huawei, oppo, oplus, vivo, samsung, msa, honor, unknown}, the OAID derivation function `HMAC-SHA256(seed, "oaid:" + manufacturer)` → UUID format SHALL:
1. Always produce a valid UUID-format string (8-4-4-4-12 hex pattern)
2. Be deterministic: same (seed, manufacturer) pair always produces the same OAID
3. Produce different OAIDs for different seeds (collision resistance)
4. Produce different OAIDs for different manufacturers with the same seed

**Validates: Requirements 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.10**

### Property 2: OneKey Fingerprint Generation Completeness

*For any* generation request (with or without model constraints), the OneKey_Engine SHALL produce a Profile containing all required fields: brand, model, manufacturer, product, device, hardware, board, Build fingerprint, serial, IMEI (15 digits), IMEI2, MEID, Android ID (16 hex chars), MAC WiFi, MAC Bluetooth, OAID, Google Advertising ID, SIM operator data, display width/height/density, and CPU/memory characteristics. No required field SHALL be null or empty.

**Validates: Requirements 2.1, 2.2**

### Property 3: OneKey Fingerprint Internal Consistency

*For any* generated device fingerprint from the OneKey_Engine:
1. IMEI passes Luhn checksum validation AND its TAC (first 8 digits) exists in the known TAC database for the specified model
2. Build.FINGERPRINT matches format `{brand}/{product}/{device}:{version}/{buildId}/{incremental}:{type}/{tags}` with brand/product/device fields matching the profile's corresponding fields
3. MAC address OUI prefix (first 3 octets) exists in the known OUI list for the selected device manufacturer's WiFi chipset vendors
4. The (brand, model, device, product) tuple exists in DeviceDB as a real device combination
5. SDK_INT is consistent with version.release

**Validates: Requirements 2.3, 2.4, 2.5**

### Property 4: Module Integrity Verification (SHA-256)

*For any* byte sequence representing a module binary and *for any* SHA-256 hash string, the integrity verification SHALL pass if and only if the computed SHA-256 of the binary matches the provided hash. Modifying any single byte of the binary SHALL cause verification to fail.

**Validates: Requirements 3.7**

### Property 5: X.509 Subject Hash Determinism

*For any* valid X.509 certificate, the OpenSSL subject hash computation SHALL be deterministic (same certificate always produces the same hash) and the output filename SHALL match the format `{8_hex_chars}.0`.

**Validates: Requirements 4.4**

### Property 6: Boot Watchdog Backoff Computation

*For any* sequence of kill timestamps, the backoff logic SHALL:
1. Count kills within a 60-second sliding window
2. When kill count exceeds 3 within 60 seconds, compute delay as `initial_delay * 2^(excess_kills - 1)` capped at 300 seconds
3. Reset kill count and backoff delay when a successful health check occurs after the backoff period

**Validates: Requirements 5.8**

### Property 7: SharedPreferences to MMKV Migration Round-Trip

*For any* set of SharedPreferences entries (String, Int, Long, Float, Boolean, StringSet types), migrating all entries to MMKV and reading them back SHALL produce values identical to the original entries. The migrated entry count SHALL equal the source entry count.

**Validates: Requirements 6.2, 6.3**

### Property 8: String Encryption Round-Trip

*For any* string literal, the compile-time XOR encryption (with per-string random key) followed by runtime decryption SHALL produce the original string exactly. Additionally, the encrypted form SHALL differ from the plaintext for any non-empty string.

**Validates: Requirements 7.1, 7.2, 7.3**

### Property 9: Binary Integrity CRC32 Tamper Detection

*For any* byte sequence representing a .text section, the CRC32 computation SHALL be deterministic (same bytes → same CRC). Modifying any single bit in the byte sequence SHALL produce a different CRC32 value.

**Validates: Requirements 8.3**

### Property 10: Timing Anomaly Detection Threshold

*For any* measured execution duration and calibrated baseline duration, the timing anomaly detector SHALL flag the measurement as suspicious if and only if `measured > 10 * baseline`.

**Validates: Requirements 8.7**

### Property 11: Risk Score Bounded Output

*For any* ApkAnalysis input (with arbitrary sensitive_api_count ∈ [0, ∞), permission_count ∈ [0, ∞), sdk_fingerprints list of any length, has_native_libs boolean, obfuscation_level ∈ [0.0, 1.0]), the risk scoring function SHALL produce a total score in the range [0, 100] inclusive.

**Validates: Requirements 9.1, 9.2, 9.3**

### Property 12: Risk Score to Spoofing Level Mapping

*For any* risk score in [0, 100], the spoofing level mapping SHALL produce:
- Minimal for scores 0-25
- Moderate for scores 26-50
- Aggressive for scores 51-75
- Maximum for scores 76-100

The mapping SHALL be a total function (every valid score maps to exactly one level).

**Validates: Requirements 9.5**

### Property 13: Risk Score Cache Validity

*For any* cached risk score entry with (package_name, cached_version_code, cached_timestamp) and current query parameters (current_version_code, current_time), the cache SHALL return a hit if and only if `cached_version_code == current_version_code AND current_time - cached_timestamp <= 7 days`.

**Validates: Requirements 9.6**

### Property 14: Runtime Risk Score Bonus Capping

*For any* number of detected fingerprinting endpoints N ≥ 0, the runtime bonus SHALL equal `min(N * 10, 30)`. The total score after adding the bonus SHALL remain capped at 100.

**Validates: Requirements 9.8**

### Property 15: MIUI Identifier Conditional Derivation

*For any* profile configuration, MIUI-specific identifiers (MIUI device ID, MIUI version string, HyperOS version, XMSF registration ID) SHALL be:
- Non-empty and deterministically derived from the profile seed WHEN the profile brand is "Xiaomi", "Redmi", or "POCO"
- Empty string or null WHEN the profile brand is any other value

**Validates: Requirements 11.4, 11.5**

### Property 16: Crash Report PII Sanitization

*For any* crash report message string containing patterns matching UUIDs (8-4-4-4-12 hex), IMEIs (15 consecutive digits), MAC addresses (XX:XX:XX:XX:XX:XX), or package names (com.xxx.yyy), the sanitization function SHALL replace all such patterns with placeholder tokens ([UUID], [IMEI], [MAC], [PKG]) and the output SHALL contain zero instances of the original PII patterns.

**Validates: Requirements 12.5**

### Property 17: Crash Report Batch Size Constraint

*For any* collection of crash reports with individual sizes, the batching algorithm SHALL partition them into batches where each batch's total size does not exceed 1MB (1,048,576 bytes), and every report SHALL appear in exactly one batch.

**Validates: Requirements 12.4**

### Property 18: Crash Report Retention Policy

*For any* set of stored crash reports with timestamps and sizes, the retention policy SHALL:
1. Discard reports older than 7 days
2. If remaining reports exceed 10MB total, discard oldest reports until total ≤ 10MB
3. Never discard reports that are within 7 days AND within the 10MB budget

**Validates: Requirements 12.6**

### Property 19: Per-App Proxy Routing Correctness

*For any* set of per-app proxy rules mapping UIDs to proxy configurations, the iptables rule generator SHALL produce exactly one REDIRECT rule per target UID, each pointing to the correct local relay port for that UID's configured proxy. UIDs not in the rule set SHALL have no REDIRECT rules.

**Validates: Requirements 13.6**

---

## Error Handling

### Error Categories & Recovery Strategy (Tiger 2.0 Additions)

| Category | Examples | Strategy | New in 2.0 |
|----------|----------|----------|------------|
| **OAID Service Failure** | AIDL interface version mismatch, unknown manufacturer SDK | Return random valid UUID, log warning | ✓ |
| **OneKey DB Failure** | DeviceDB corrupted, query returns empty | Fall back to random generation with format constraints | ✓ |
| **Root Framework Missing** | No Magisk/KSU/KPatch/APatch detected | Inform user, disable root-dependent features, list supported frameworks | ✓ |
| **Certificate Parse Error** | Malformed PEM/DER, invalid X.509 | Return descriptive error with expected format hint | ✓ |
| **Boot Service Kill** | System OOM kill, aggressive battery optimization | Watchdog restart within 5s, exponential backoff after 3 kills/60s | ✓ |
| **MMKV Corruption** | CRC mismatch, mmap failure | Fall back to SharedPreferences, log critical error | ✓ |
| **MMKV Migration Failure** | Incomplete migration, count mismatch | Retry on next launch, don't mark complete | ✓ |
| **Anti-Debug Triggered** | Debugger attached, Frida detected, CRC mismatch | Zero memory, terminate process, log to encrypted file | ✓ |
| **WASM Scorer Failure** | Plugin load error, fuel exhaustion, trap | Fall back to built-in heuristic scorer | ✓ |
| **Proxy Unreachable** | SOCKS5/HTTP proxy timeout | Block traffic (fail-closed), notify user, retry every 30s | ✓ |
| **ipt2socks Crash** | Binary crash, port conflict | Restart via tigerd, re-apply iptables rules | ✓ |
| **MIUI Hook Failure** | Package not found, method signature changed | Skip MIUI hooks silently, no impact on core functionality | ✓ |
| **Bugly Upload Failure** | No network, server error | Queue locally (7 days / 10MB cap), retry on connectivity | ✓ |
| **KernelPatch Module Load** | Hash mismatch, incompatible kernel | Reject load, inform user of incompatibility | ✓ |
| **Android 15 Hook Failure** | API behavior change breaks hook | Detect via return value validation, apply version-specific variant | ✓ |
| **16KB Page Alignment** | Native library alignment issue on A15 | Build-time verification, fail CI if misaligned | ✓ |

### Error Propagation Flow (Tiger 2.0)

```mermaid
graph TD
    subgraph "OAID Service (:boot)"
        OE[OAID Error<br/>Unknown manufacturer]
        OE -->|fallback| RUUID[Return random UUID]
        OE -->|log| DIAG[Diagnostic log]
    end

    subgraph "Boot Persistence"
        KE[Kill Event]
        KE -->|count < 3| RESTART[Immediate restart]
        KE -->|count >= 3| BACKOFF[Exponential backoff]
        BACKOFF -->|delay| RESTART
    end

    subgraph "Native Security"
        SE[Security Violation]
        SE -->|log| ELOG[Encrypted log via tigerd]
        SE -->|zero| ZMEM[Zero sensitive memory]
        SE -->|exit| TERM[Process termination]
    end

    subgraph "Proxy Engine"
        PE[Proxy Error]
        PE -->|fail-closed| DROP[iptables DROP all]
        PE -->|notify| NOTIF[User notification]
        PE -->|retry| RETRY[30s retry loop]
        RETRY -->|success| RESTORE[Restore REDIRECT rules]
    end

    subgraph "Risk Scoring"
        RSE[Scoring Error]
        RSE -->|wasm fail| HEUR[Built-in heuristic]
        RSE -->|db fail| DEFAULT[Default score: 50]
    end
```

### Critical Error Scenarios (Tiger 2.0 Specific)

#### 1. OAID Service Receives Unknown Intent Action

```
Trigger: New manufacturer SDK version with different intent action
Detection: onBind() receives unrecognized action string
Response:
  1. Log the unknown action for future SDK support
  2. Return null IBinder (service won't bind)
  3. If Xposed hook intercepts the binding attempt in target process,
     return a random valid UUID via hook fallback
  4. No crash, no user-visible error
```

#### 2. KernelPatch Module Installation Fails

```
Trigger: Kernel version incompatible, module binary corrupted
Detection: kpatch command returns non-zero exit code or hash mismatch
Response:
  1. If hash mismatch: reject immediately, report integrity error
  2. If kernel incompatible: inform user with kernel version details
  3. Suggest alternative: try APatch module format or Magisk module
  4. Never load a module that fails integrity check
```

#### 3. MMKV Multi-Process Corruption

```
Trigger: Process killed during write, filesystem full
Detection: MMKV CRC32 check fails on open
Response:
  1. MMKV auto-recovers from CRC errors (built-in)
  2. If recovery fails: fall back to SharedPreferences for this session
  3. Log critical error to Bugly
  4. On next clean start: attempt MMKV re-initialization
  5. If persistent failure: offer user data export + clean reinstall
```

#### 4. Anti-Debug Detects Frida in Production

```
Trigger: User has Frida server running (legitimate security research on other apps)
Detection: /proc/self/maps contains frida-agent, port 27042 open
Response:
  1. Log detection event (type: frida, evidence: maps/port)
  2. Zero all decrypted profile data in memory
  3. Terminate libtiger_core.so (return error on all JNI calls)
  4. Main app shows "Security violation detected" dialog
  5. User must restart Tiger after stopping Frida
  Note: This protects Tiger from being analyzed, not from Frida existing on device
```

#### 5. Proxy Fail-Closed Blocks All Traffic

```
Trigger: Configured proxy server goes down
Detection: Connection timeout (10s) to proxy host:port
Response:
  1. Immediately: iptables DROP rule for all target UIDs (fail-closed)
  2. Persistent notification: "Proxy unreachable - traffic blocked"
  3. Background: retry proxy connection every 30s
  4. On recovery: remove DROP rules, restore REDIRECT rules
  5. User option: disable fail-closed to allow direct connection fallback
```

---

## Testing Strategy

### Testing Pyramid (Tiger 2.0)

```mermaid
graph TD
    subgraph "Testing Layers"
        E2E[E2E Tests<br/>Real device + LSPosed + Root<br/>~30 scenarios]
        INT[Integration Tests<br/>tigerd + OAID + Proxy + MMKV<br/>~150 tests]
        PROP[Property-Based Tests<br/>Rust core + Kotlin logic<br/>19 properties × 100+ iterations]
        UNIT[Unit Tests<br/>All layers<br/>~400 tests]
    end

    E2E --> INT --> PROP --> UNIT
```

### Property-Based Testing Configuration

**Library**: `fast-check` (Kotlin/JVM) + `proptest` (Rust)

**Minimum iterations**: 100 per property test

**Tag format**: `Feature: tiger-2-upgrade, Property {N}: {title}`

Each property test references its design document property number and validates the listed requirements.

### Test Distribution by Requirement

| Requirement | Property Tests | Unit Tests | Integration Tests | E2E Tests |
|-------------|---------------|------------|-------------------|-----------|
| 1. OAID Spoofing | P1 | Intent routing, format validation | AIDL binding | Full OAID flow |
| 2. OneKey Engine | P2, P3 | Field generation, Luhn, OUI lookup | ConfigProvider notify | One-tap generation |
| 3. Root Framework | P4 | Detection logic, adapter selection | Module install/uninstall | Framework switching |
| 4. Certificate Install | P5 | Hash computation, format parsing | Cert install/verify | Full cert flow |
| 5. Boot Persistence | P6 | Backoff calculation | Watchdog restart | Boot-to-service |
| 6. MMKV Migration | P7 | Type conversion, key mapping | Multi-process access | Upgrade migration |
| 7. String Encryption | P8 | XOR correctness, key generation | Binary analysis | — |
| 8. Anti-Debug | P9, P10 | CRC computation, threshold logic | Frida detection | — |
| 9. Risk Scoring | P11, P12, P13, P14 | Heuristic scoring, cache logic | WASM plugin load | Full scoring flow |
| 10. Android 15 | — | Version checks | Hook variants | A15 device test |
| 11. MIUI Hooks | P15 | Brand detection, derivation | MIUI package hooks | Xiaomi device test |
| 12. Crash Reporting | P16, P17, P18 | Sanitization, batching | Bugly upload | Crash capture |
| 13. Proxy | P19 | Rule generation, config parsing | ipt2socks lifecycle | Traffic routing |
| 14. Flutter UI | — | Widget tests | State persistence | Full UI flow |

### Rust Property Tests (proptest)

```rust
// tests/property_tests.rs
use proptest::prelude::*;

// Property 1: OAID Derivation
proptest! {
    /// Feature: tiger-2-upgrade, Property 1: OAID Derivation Determinism and Format Validity
    #[test]
    fn prop_oaid_derivation_deterministic(
        seed in prop::array::uniform32(any::<u8>()),
        manufacturer in prop::sample::select(vec![
            "huawei", "oppo", "oplus", "vivo", "samsung", "msa", "honor", "unknown"
        ])
    ) {
        let oaid1 = derive_oaid(&seed, manufacturer);
        let oaid2 = derive_oaid(&seed, manufacturer);
        
        // Deterministic
        prop_assert_eq!(&oaid1, &oaid2);
        
        // Valid UUID format: 8-4-4-4-12
        let uuid_regex = regex::Regex::new(
            r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
        ).unwrap();
        prop_assert!(uuid_regex.is_match(&oaid1));
    }
    
    /// Feature: tiger-2-upgrade, Property 1: OAID uniqueness across seeds
    #[test]
    fn prop_oaid_unique_across_seeds(
        seed1 in prop::array::uniform32(any::<u8>()),
        seed2 in prop::array::uniform32(any::<u8>()),
        manufacturer in prop::sample::select(vec!["huawei", "oppo", "samsung"])
    ) {
        prop_assume!(seed1 != seed2);
        let oaid1 = derive_oaid(&seed1, manufacturer);
        let oaid2 = derive_oaid(&seed2, manufacturer);
        prop_assert_ne!(oaid1, oaid2);
    }
}

// Property 8: String Encryption Round-Trip
proptest! {
    /// Feature: tiger-2-upgrade, Property 8: String Encryption Round-Trip
    #[test]
    fn prop_string_encryption_roundtrip(
        plaintext in "[\\x20-\\x7e]{1,256}" // printable ASCII strings
    ) {
        let key: Vec<u8> = (0..plaintext.len())
            .map(|_| rand::random::<u8>())
            .collect();
        
        // Encrypt
        let encrypted: Vec<u8> = plaintext.bytes()
            .zip(key.iter())
            .map(|(b, k)| b ^ k)
            .collect();
        
        // Encrypted differs from plaintext (for non-zero keys)
        if key.iter().any(|&k| k != 0) {
            prop_assert_ne!(encrypted, plaintext.as_bytes());
        }
        
        // Decrypt
        let decrypted: Vec<u8> = encrypted.iter()
            .zip(key.iter())
            .map(|(e, k)| e ^ k)
            .collect();
        
        prop_assert_eq!(decrypted, plaintext.as_bytes());
    }
}

// Property 9: CRC32 Tamper Detection
proptest! {
    /// Feature: tiger-2-upgrade, Property 9: Binary Integrity CRC32 Tamper Detection
    #[test]
    fn prop_crc32_tamper_detection(
        data in prop::collection::vec(any::<u8>(), 64..4096),
        flip_index in any::<prop::sample::Index>()
    ) {
        let crc_original = crc32fast::hash(&data);
        
        // Deterministic
        prop_assert_eq!(crc_original, crc32fast::hash(&data));
        
        // Tamper one byte
        let mut tampered = data.clone();
        let idx = flip_index.index(tampered.len());
        tampered[idx] ^= 0x01; // Flip one bit
        
        let crc_tampered = crc32fast::hash(&tampered);
        prop_assert_ne!(crc_original, crc_tampered);
    }
}

// Property 11: Risk Score Bounded Output
proptest! {
    /// Feature: tiger-2-upgrade, Property 11: Risk Score Bounded Output
    #[test]
    fn prop_risk_score_bounded(
        api_count in 0u32..1000,
        perm_count in 0u32..200,
        sdk_count in 0usize..50,
        has_native in any::<bool>(),
        obfuscation in 0.0f64..1.0
    ) {
        let analysis = ApkAnalysis {
            sensitive_api_count: api_count,
            permission_count: perm_count,
            sdk_fingerprints: vec!["sdk".to_string(); sdk_count],
            has_native_libs: has_native,
            obfuscation_level: obfuscation,
        };
        
        let score = BuiltinHeuristicScorer.score(&analysis);
        prop_assert!(score.total <= 100);
        prop_assert!(score.total >= 0);
    }
}

// Property 12: Score to Level Mapping
proptest! {
    /// Feature: tiger-2-upgrade, Property 12: Risk Score to Spoofing Level Mapping
    #[test]
    fn prop_score_level_mapping(score in 0u8..=100) {
        let level = SpoofingLevel::from_score(score);
        match score {
            0..=25 => prop_assert!(matches!(level, SpoofingLevel::Minimal)),
            26..=50 => prop_assert!(matches!(level, SpoofingLevel::Moderate)),
            51..=75 => prop_assert!(matches!(level, SpoofingLevel::Aggressive)),
            76..=100 => prop_assert!(matches!(level, SpoofingLevel::Maximum)),
            _ => unreachable!(),
        }
    }
}

// Property 14: Runtime Bonus Capping
proptest! {
    /// Feature: tiger-2-upgrade, Property 14: Runtime Risk Score Bonus Capping
    #[test]
    fn prop_runtime_bonus_capped(
        endpoint_count in 0u32..100,
        base_score in 0u8..=100
    ) {
        let bonus = std::cmp::min(endpoint_count * 10, 30);
        let total = std::cmp::min(base_score as u32 + bonus, 100);
        
        prop_assert!(bonus <= 30);
        prop_assert!(total <= 100);
        
        if endpoint_count >= 3 {
            prop_assert_eq!(bonus, 30);
        } else {
            prop_assert_eq!(bonus, endpoint_count * 10);
        }
    }
}
```

### Kotlin Property Tests (fast-check via jqwik)

```kotlin
// src/test/kotlin/com/tiger/mask/PropertyTests.kt
import net.jqwik.api.*

class OaidPropertyTests {
    
    /// Feature: tiger-2-upgrade, Property 1: OAID Derivation Determinism
    @Property(tries = 200)
    fun `OAID derivation is deterministic`(
        @ForAll seed: @Size(32) ByteArray,
        @ForAll("manufacturers") manufacturer: String
    ) {
        val oaid1 = OaidDerivation.derive(seed, manufacturer)
        val oaid2 = OaidDerivation.derive(seed, manufacturer)
        
        assertThat(oaid1).isEqualTo(oaid2)
        assertThat(oaid1).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
    
    @Provide
    fun manufacturers(): Arbitrary<String> = Arbitraries.of(
        "huawei", "oppo", "oplus", "vivo", "samsung", "msa", "honor", "unknown"
    )
}

class MigrationPropertyTests {
    
    /// Feature: tiger-2-upgrade, Property 7: SP to MMKV Migration Round-Trip
    @Property(tries = 100)
    fun `SharedPreferences migration preserves all entries`(
        @ForAll("spEntries") entries: Map<String, Any>
    ) {
        val mockSp = MockSharedPreferences(entries)
        val mockMmkv = MockMmkvStore()
        
        MmkvMigrator.migrate(mockSp, mockMmkv)
        
        // All entries preserved
        assertThat(mockMmkv.allKeys().size).isEqualTo(entries.size)
        for ((key, value) in entries) {
            assertThat(mockMmkv.get(key)).isEqualTo(value)
        }
    }
    
    @Provide
    fun spEntries(): Arbitrary<Map<String, Any>> = Arbitraries.maps(
        Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(32),
        Arbitraries.oneOf(
            Arbitraries.strings().ofMaxLength(256) as Arbitrary<Any>,
            Arbitraries.integers() as Arbitrary<Any>,
            Arbitraries.longs() as Arbitrary<Any>,
            Arbitraries.booleans() as Arbitrary<Any>
        )
    ).ofMinSize(1).ofMaxSize(50)
}

class CrashReportPropertyTests {
    
    /// Feature: tiger-2-upgrade, Property 16: PII Sanitization
    @Property(tries = 200)
    fun `crash report sanitization removes all PII patterns`(
        @ForAll("messagesWithPii") message: String
    ) {
        val sanitized = CrashReporter.sanitizeMessage(message)
        
        // No UUIDs remain
        assertThat(sanitized).doesNotContainPattern(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        )
        // No IMEIs remain
        assertThat(sanitized).doesNotContainPattern("\\d{15}")
        // No MACs remain
        assertThat(sanitized).doesNotContainPattern(
            "[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}"
        )
    }
    
    /// Feature: tiger-2-upgrade, Property 17: Batch Size Constraint
    @Property(tries = 100)
    fun `crash report batches never exceed 1MB`(
        @ForAll("reportSizes") sizes: List<@IntRange(min = 100, max = 500000) Int>
    ) {
        val reports = sizes.map { MockCrashReport(it) }
        val batches = CrashReporter.batchReports(reports)
        
        // Each batch <= 1MB
        for (batch in batches) {
            assertThat(batch.sumOf { it.size }).isLessThanOrEqualTo(1_048_576)
        }
        // All reports included
        assertThat(batches.flatten().size).isEqualTo(reports.size)
    }
}

class BackoffPropertyTests {
    
    /// Feature: tiger-2-upgrade, Property 6: Watchdog Backoff Computation
    @Property(tries = 100)
    fun `backoff activates after 3 kills in 60 seconds`(
        @ForAll("killSequences") kills: List<Long>
    ) {
        val watchdog = WatchdogBackoff(initialDelay = 10_000L, maxDelay = 300_000L)
        
        for (timestamp in kills) {
            watchdog.recordKill(timestamp)
        }
        
        val killsInWindow = kills.count { it > kills.last() - 60_000 }
        if (killsInWindow > 3) {
            assertThat(watchdog.currentDelay).isGreaterThan(10_000L)
            assertThat(watchdog.currentDelay).isLessThanOrEqualTo(300_000L)
        }
    }
}
```

### Unit Test Coverage Targets

| Module | Target Coverage | Focus Areas |
|--------|----------------|-------------|
| OAID Derivation (Rust) | 95% | HMAC computation, UUID formatting |
| OneKey Engine (Rust) | 90% | Luhn validation, TAC lookup, OUI matching |
| Root Framework Detection (Kotlin) | 85% | Path probing, adapter selection |
| Certificate Installer (Kotlin) | 80% | Hash computation, format parsing |
| Boot Watchdog (Kotlin) | 90% | Backoff logic, kill counting |
| MMKV Migration (Kotlin) | 95% | Type conversion, completeness check |
| String Encryption (Rust proc_macro) | 95% | XOR correctness, key generation |
| Anti-Debug (Rust) | 80% | Detection checks, threshold logic |
| Risk Scoring (Rust) | 95% | Heuristic scoring, level mapping, caching |
| MIUI Hooks (Kotlin) | 85% | Brand detection, property derivation |
| Crash Reporter (Kotlin) | 90% | Sanitization, batching, retention |
| Proxy Engine (Kotlin) | 85% | Rule generation, config parsing |
| Flutter UI (Dart) | 70% | Widget tests, state management |

### Integration Test Scenarios

1. **OAID Full Flow**: Target app → AIDL bind → OAIDService → derive from profile → return UUID
2. **OneKey + ConfigProvider**: Generate → apply → notify → Xposed module reads new config
3. **Root Framework Switch**: Detect Magisk → install module → switch to KSU → verify module persists
4. **Certificate Lifecycle**: Install cert → verify in KeyStore → remove cert → verify removed
5. **Boot Persistence**: Simulate boot → verify tigerd starts → kill tigerd → verify restart
6. **MMKV Multi-Process**: Write from main process → read from :boot process → verify consistency
7. **Proxy Lifecycle**: Configure SOCKS5 → start ipt2socks → verify iptables rules → stop → verify cleanup
8. **Risk Scoring Pipeline**: Analyze APK → compute score → cache → verify cache hit → version change → recompute
9. **Crash Report Pipeline**: Trigger crash → capture → sanitize → batch → upload
10. **MIUI Conditional**: Set Xiaomi profile → verify MIUI IDs present → switch to Samsung → verify suppressed

### E2E Test Scenarios (Real Device Required)

1. Full OAID spoofing with real target app (WeChat/Alipay)
2. One-key new device with AI validation score > 70
3. Certificate installation on Android 14+ with APEX
4. Boot persistence across device reboot
5. Proxy routing verification with external SOCKS5 server
6. MIUI hooks on Xiaomi device with SecurityCenter
7. Anti-debug response when Frida is running
8. Crash capture for intentional native crash in libtiger_core.so
