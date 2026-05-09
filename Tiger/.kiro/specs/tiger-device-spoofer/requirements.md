# Requirements Document

## Introduction

Tiger Device Spoofer 是一款面向已 Root Android 设备（Android 10-15）的全方位设备伪装与隐私保护工具箱，目标是在功能覆盖面、伪装深度、反检测强度三个维度**全面超越熊猫玩机**。

系统采用 Flutter (UI) + Kotlin (Xposed + Android) + Rust (libtiger_core.so：WASM 引擎、密码学、指纹生成) + 独立 Root 守护进程 (tigerd) 的混合架构，支持 Magisk / KernelSU / APatch 三大 Root 框架及 LSPosed / LSPosed_mod Xposed 框架。

**核心定位**：对标产品（熊猫玩机 v1.432）能做的，我们更深更稳；对标产品做不到的（Canvas/WebGL 指纹、eBPF 流量、AI 指纹校验、E2E 云同步、热补丁 Hook、Play Integrity 绕过、国密加密、5G NR / eSIM 等），我们独家。

---

## Glossary

| 术语 | 定义 |
|------|------|
| **Tiger_App** | 主 Flutter Android 应用 (`com.tiger.mask`)，提供全部 UI |
| **Xposed_Module** | Kotlin 实现的 LSPosed 模块，运行于目标应用进程内，执行 Hook |
| **ConfigProvider** | Android ContentProvider，跨进程共享配置（Tiger_App 进程 ↔ Xposed 进程） |
| **Fingerprint_Generator** | Rust 实现的设备指纹生成引擎（libtiger_core.so），保证字段间关联一致 |
| **Profile** | 命名的伪装配置包，包含设备 / SIM / 定位 / 隐藏应用 / 分应用规则等字段 |
| **tigerd** | 通过 `app_process` 启动的 Root 守护进程，执行 iptables / eBPF / 文件系统操作 |
| **Target_App** | 被 Tiger 施加伪装的第三方应用 |
| **DeviceMask** | 设备硬件标识伪装子系统（IMEI / Serial / MAC / Build / 分辨率 / 传感器等） |
| **SimMask** | SIM 卡与运营商伪装子系统（含 eSIM 与 5G NR） |
| **AppHide** | 应用隐藏子系统（PackageManager / 文件系统 / 进程 / Intent） |
| **LocationMask** | GPS / 基站 / WiFi / NMEA 定位伪装子系统 |
| **NetProxy** | 网络代理与流量整形子系统（iptables + eBPF + VPN） |
| **PluginEngine** | 基于 Wasmtime 的 WASM 插件运行时，支持沙箱隔离与热补丁 |
| **MockDataCleaner** | 设备既有用户数据清理器（通讯录 / 短信 / 通话记录） |
| **RandomDataGenerator** | 伪造用户数据生成器（通讯录 / 短信 / 通话记录 / 图片 / 壁纸） |
| **WebViewShield** | WebView JS 层指纹防御（screen / Canvas / WebGL / AudioContext / 字体 / UA） |
| **BootGuard** | 开机自启 & 系统事件响应子系统（独立 `:boot` 进程） |
| **CertInstaller** | 用户 CA 证书迁移到系统证书目录的工具（用于 MITM / 抓包） |
| **OneKeyApi** | 对外 ContentProvider API，供 Tasker 等自动化工具调用 |
| **CloudSync** | E2E 加密的云端配置同步服务 |
| **HookTracer** | 实时 Hook 调用追踪调试器 |
| **DeviceDB** | 内置 10,000+ 真机指纹数据库，支持增量云更新 |
| **AI_Validator** | 机器学习模型，评分生成 Profile 的"自然度"并标记可疑组合 |
| **ScheduleEngine** | 定时/规则触发的自动化引擎（cron-like） |
| **IntegrityBypass** | Play Integrity / SafetyNet / Widevine L1 兼容配置与 Hook 集合 |
| **FridaKiller** | Frida / Xposed 反检测——检测并中和目标进程中的 Frida gadget |
| **Hook_Point** | Android 框架方法 / 字段 / Native 函数的一个具体拦截点 |
| **Correlated_Fingerprint** | 所有关联字段（Build.FINGERPRINT / Serial / IMEI / MAC 等）逻辑自洽的设备指纹集合 |
| **tigerdk** | Tiger 开发者 SDK，供第三方写 WASM 插件使用 |

---

## Requirements

### Requirement 1: Profile Management

**User Story:** 作为安全研究员，我需要创建、编辑、切换、删除、复制、导入导出命名的设备 Profile，以便快速伪装成不同设备身份进行测试。

#### Acceptance Criteria

1. WHEN 用户创建一个具有唯一名称的新 Profile, THE Tiger_App SHALL 持久化该 Profile，包含 device / sim / location / hidden_apps / per_app_rules / webview / battery / cpu / memory / storage / camera / bluetooth / locale / refresh_rate 全部配置字段
2. WHEN 用户激活一个 Profile, THE ConfigProvider SHALL 在 2 秒内将全部配置推送到所有活跃的 Xposed_Module 实例
3. WHEN 用户编辑某个 Profile 字段, THE Tiger_App SHALL 在保存前根据格式约束（IMEI Luhn、MAC OUI、MCC/MNC 合法性等）校验字段值
4. WHEN 用户删除一个 Profile, THE Tiger_App SHALL 删除全部关联配置，并通知 ConfigProvider 使缓存失效
5. WHEN 用户复制一个 Profile, THE Tiger_App SHALL 创建一个独立的副本，无任何可变引用共享
6. THE Tiger_App SHALL 支持同时存在至少 200 个命名 Profile
7. WHEN Tiger_App 启动, THE Tiger_App SHALL 恢复上次激活的 Profile 并显示其状态
8. WHEN 用户导出一个 Profile, THE Tiger_App SHALL 将其导出为加密的 `.tiger` 文件，文件含 HMAC 校验位
9. WHEN 用户导入一个 `.tiger` 文件, THE Tiger_App SHALL 校验 HMAC、版本兼容性、字段合法性后再载入

---

### Requirement 2: Device Information Spoofing (DeviceMask - Hardware Identifiers)

**User Story:** 作为隐私保护用户，我需要伪装全部设备硬件标识，使目标应用无法通过任何硬件指纹追踪到我的真实设备。

#### Acceptance Criteria

1. WHEN 目标应用读取 Build.* 字段 (BRAND / MODEL / MANUFACTURER / PRODUCT / DEVICE / HARDWARE / BOARD / DISPLAY / FINGERPRINT / SERIAL / HOST / ID / TAGS / TYPE / TIME / BOOTLOADER / RADIO / USER / CPU_ABI / CPU_ABI2 / SUPPORTED_ABIS / SUPPORTED_32_BIT_ABIS / SUPPORTED_64_BIT_ABIS / VERSION.SDK_INT / VERSION.RELEASE / VERSION.SECURITY_PATCH / VERSION.INCREMENTAL / VERSION.CODENAME / VERSION.BASE_OS), THE Xposed_Module SHALL 返回当前 Profile 定义的伪装值
2. WHEN 目标应用调用 `SystemProperties.get()` 查询 key 匹配 `ro.build.*` / `ro.product.*` / `ro.hardware.*` / `ro.bootloader.*` / `ro.boot.*` / `persist.sys.*` / `gsm.*` / `ril.*` / `net.*` / `ro.serialno` 前缀之一, THE Xposed_Module SHALL 返回 Profile 中对应的伪装值
3. WHEN 目标应用查询 `Settings.Secure.ANDROID_ID`, THE Xposed_Module SHALL 返回 Profile 中的伪装 Android ID
4. WHEN 目标应用调用 `TelephonyManager.getImei()` / `getDeviceId()` / `getMeid()`（任意 slot）, THE Xposed_Module SHALL 返回 Profile 中的伪装 IMEI/MEID
5. WHEN 目标应用通过 `NetworkInterface.getHardwareAddress()` / `WifiInfo.getMacAddress()` / `BluetoothAdapter.getAddress()` 获取 MAC 地址, THE Xposed_Module SHALL 返回 Profile 中的伪装 MAC 地址
6. WHEN 目标应用查询 `MediaDrm.getPropertyByteArray("deviceUniqueId")`, THE Xposed_Module SHALL 返回 Profile 中的伪装 Widevine DRM ID
7. WHEN 目标应用查询 GSF content provider (`content://com.google.android.gsf.gservices`), THE Xposed_Module SHALL 返回 Profile 中的伪装 GSF ID
8. WHEN 目标应用读取 `/sys/class/net/wlan0/address` 或 `/sys/class/net/eth0/address`, THE Xposed_Module SHALL 拦截文件读取并返回伪装 MAC
9. WHEN 目标应用调用 `Build.getSerial()` 或读取 `/sys/class/net/*/address`, THE Xposed_Module SHALL 返回 Profile 对应的伪装值
10. THE Fingerprint_Generator SHALL 生成满足关联一致性的设备身份集合——IMEI / Build.FINGERPRINT / SERIAL / MODEL / BRAND / HARDWARE 字段在语义上必须来自同一真实设备型号

---

### Requirement 3: Display & Screen Spoofing

**User Story:** 作为安全研究员，我需要伪装屏幕分辨率、像素密度、刷新率、屏幕尺寸，以应对 UI 指纹识别与反模拟器检测。

#### Acceptance Criteria

1. WHEN 目标应用调用 `DisplayMetrics.widthPixels` / `heightPixels` / `density` / `densityDpi` / `scaledDensity` / `xdpi` / `ydpi`, THE Xposed_Module SHALL 返回 Profile 中定义的伪装分辨率与密度
2. WHEN 目标应用调用 `Display.getSize()` / `getRealSize()` / `getMetrics()` / `getRealMetrics()` / `getCurrentWindowMetrics()` / `getRotation()`, THE Xposed_Module SHALL 返回 Profile 中的伪装值
3. WHEN 目标应用调用 `Display.getRefreshRate()` / `getSupportedRefreshRates()` / `getMode()`, THE Xposed_Module SHALL 返回 Profile 中配置的刷新率（60/90/120/144Hz）
4. WHEN 用户在 Tiger_App UI 中启用"物理修改屏幕分辨率", THE tigerd SHALL 通过 `wm size <W>x<H>` 与 `wm density <DPI>` 命令以 Root 权限修改系统级分辨率
5. WHEN 用户取消物理修改, THE tigerd SHALL 执行 `wm size reset` 与 `wm density reset`
6. WHEN 目标应用调用底层 `DisplayManagerService.getLogicalDensityDpi()` 或反射访问相关字段, THE Xposed_Module SHALL 返回伪装的 densityDpi
7. THE DeviceMask SHALL 保证 widthPixels × heightPixels 与 Build.MODEL 对应真机的标称分辨率匹配

---

### Requirement 4: SIM Card, Carrier, eSIM & 5G NR Spoofing (SimMask)

**User Story:** 作为应用测试工程师，我需要伪装 SIM 卡、运营商、eSIM profile、5G NR 网络参数，以模拟不同运营商环境而无需实体 SIM 卡。

#### Acceptance Criteria

1. WHEN 目标应用调用 `TelephonyManager` 方法 (getSimOperator / getSimOperatorName / getSimCountryIso / getSimSerialNumber / getSubscriberId / getLine1Number / getNetworkOperator / getNetworkOperatorName / getNetworkCountryIso / getNetworkType / getDataNetworkType / getVoiceNetworkType / getPhoneType / getSimState / getGroupIdLevel1 / getMmsUserAgent / getVisualVoicemailPackageName), THE Xposed_Module SHALL 返回 Profile 中的伪装值
2. WHEN 目标应用调用 `SubscriptionManager.getActiveSubscriptionInfoList()` / `getActiveSubscriptionInfo(int)` / `getAccessibleSubscriptionInfoList()`, THE Xposed_Module SHALL 返回反映 Profile SIM 配置的 SubscriptionInfo 对象
3. WHEN Profile 定义双 SIM 配置, THE Xposed_Module SHALL 为每个 slot 返回独立的伪装值
4. WHEN 目标应用调用 `TelephonyManager.getSignalStrength()` / `getAllCellInfo()`, THE Xposed_Module SHALL 返回 Profile 中的伪装信号强度与 5G NR / LTE / GSM 基站数据
5. WHEN `system_server` / `SystemUI` 进程读取运营商信息用于状态栏显示, THE Xposed_Module SHALL 提供一致的伪装运营商名称以维持视觉一致性
6. WHEN 目标应用查询 `EuiccManager.getEid()` 或 eSIM profile 列表, THE Xposed_Module SHALL 返回 Profile 中配置的伪装 EID 与 eSIM profile
7. WHEN 目标应用查询 5G NR 特定信息（NR Band / SSB Index / gNB ID / RSRP-SS / RSRQ-SS / SINR-SS）, THE Xposed_Module SHALL 返回 Profile 中配置的 5G 参数
8. WHEN Hook 到 `TelephonyRegistry.notifySignalStrengthForPhoneId` / `notifyServiceStateForPhoneId`, THE Xposed_Module SHALL 将传入的 `SignalStrength` / `ServiceState` 参数替换为伪装值

---

### Requirement 5: Application Hiding (AppHide)

**User Story:** 作为安全研究员，我需要对目标应用隐藏指定应用（如 Tiger 自身、LSPosed、Magisk Manager），使目标应用无法检测到环境异常。

#### Acceptance Criteria

1. WHEN 目标应用调用 PackageManager 查询方法 (getInstalledPackages / getInstalledApplications / getPackageInfo / getApplicationInfo / resolveActivity / resolveService / queryIntentActivities / queryIntentServices / queryIntentReceivers / queryIntentContentProviders / queryContentProviders / getPackageUid / getPackageUidAsUser / getPackagesForUid / getPackageGids / checkPermission / getComponentEnabledSetting / getApplicationEnabledSetting), THE Xposed_Module SHALL 从结果中过滤所有在当前 Profile `hidden_apps` 列表中的包
2. WHEN 目标应用尝试访问文件系统路径 `/data/app/[hidden_package]*` / `/data/data/[hidden_package]` / `/data/user/0/[hidden_package]` / `/data/user_de/0/[hidden_package]`, THE Xposed_Module SHALL 使该路径表现为不存在（access/stat/open 返回 ENOENT）
3. WHEN 目标应用读取 `/proc/` 枚举运行进程, THE Xposed_Module SHALL 过滤掉所有属于隐藏包的进程条目
4. WHEN 目标应用通过 Intent 解析（隐式或显式）本应匹配隐藏包组件的 Intent, THE Xposed_Module SHALL 将这些组件从解析结果中剔除
5. THE AppHide SHALL 默认隐藏 Tiger_App 自身 (`com.tiger.mask`)、LSPosed Manager、Magisk Manager、KernelSU Manager、APatch Manager，除非用户显式关闭
6. WHEN 目标应用调用 `ActivityManager.getRunningAppProcesses()` / `getRunningServices()`, THE Xposed_Module SHALL 过滤隐藏包
7. WHEN 目标应用通过 `ServiceManager.listServices()` 或 `dumpsys` 查询系统服务, THE Xposed_Module SHALL 过滤隐藏应用相关项（Best-effort，对于 shell 调用不可达）

---

### Requirement 6: GPS / NMEA / Cell / WiFi Location Spoofing (LocationMask)

**User Story:** 作为安全研究员，我需要在 GPS、NMEA 原始语句、基站、WiFi 四个位置来源上同时伪装位置，并保证它们互相一致，防止交叉验证。

#### Acceptance Criteria

1. WHEN 目标应用通过 LocationManager 请求位置 (getLastKnownLocation / requestLocationUpdates / requestSingleUpdate), THE Xposed_Module SHALL 返回 Profile 中配置的 lat / lng / altitude / speed / bearing / accuracy / verticalAccuracy / elapsedRealtimeNanos / extras
2. WHEN 目标应用注册 `GnssStatus.Callback`, THE Xposed_Module SHALL 推送至少 8 颗仿真卫星（count / azimuth / elevation / cn0DbHz / svid / constellationType 一致）
3. WHEN 目标应用注册 `OnNmeaMessageListener`, THE Xposed_Module SHALL 注入伪造的 NMEA 原始语句（$GPGGA / $GPRMC / $GPGSV / $GPGSA / $GLGSV / $GNGGA），含校验和
4. WHEN 目标应用查询 `TelephonyManager.getAllCellInfo()` / `getCellLocation()` / `getNeighboringCellInfo()`, THE Xposed_Module SHALL 返回与伪装地理位置一致的基站信息（CellIdentity / CellSignalStrength）
5. WHEN 目标应用调用 `WifiManager.getScanResults()`, THE Xposed_Module SHALL 返回与伪装位置一致的 WiFi 扫描结果（BSSID OUI 合法、RSSI 合理、SSID 多样）
6. WHEN 用户导入 GPX 路径文件, THE LocationMask SHALL 解析路径并按可配置速度模拟移动
7. WHEN 用户开启摇杆模式, THE LocationMask SHALL 根据 Flutter UI 的方向输入实时更新伪装位置（8 方向 + 连续变速）
8. WHILE 定位伪装生效, THE Xposed_Module SHALL 确保 GPS / network / cell / WiFi 四个来源的位置在 50 米以内保持一致
9. WHEN 用户启用"浮动窗口显示当前伪装位置", THE Tiger_App SHALL 显示一个可拖拽的实时坐标浮窗

---

### Requirement 7: Network Proxy & Traffic Control (NetProxy)

**User Story:** 作为安全研究员，我需要将目标应用的网络流量路由到指定代理服务器，支持 SOCKS5 / HTTP / HTTPS / 代理链，并能在内核级（eBPF）施加流量策略。

#### Acceptance Criteria

1. WHEN 用户为目标应用配置 SOCKS5 代理, THE tigerd SHALL 通过 iptables OUTPUT + owner UID 匹配规则，将该 UID 的 TCP 流量经 ipt2socks 透明转发到代理服务器
2. WHEN 用户配置 HTTP/HTTPS 代理, THE tigerd SHALL 通过 iptables REDIRECT 规则将目标 UID 的 80/443 流量重定向到本地代理端口
3. WHEN 配置为分应用代理, THE tigerd SHALL 将 iptables 规则作用域限定于目标应用的 UID，不影响其他应用
4. WHEN 用户配置代理链, THE tigerd SHALL 按配置顺序建立链路，流量依次经过每个代理
5. WHEN 用户指定自定义 DNS 服务器, THE tigerd SHALL 重定向目标应用的 DNS 查询（UDP/53 + DoH/DoT）到指定服务器
6. IF 配置的代理服务器变为不可达, THEN THE tigerd SHALL 阻断目标应用流量而非直连（fail-closed）
7. WHEN 用户启用 eBPF 流量监测, THE tigerd SHALL 加载 eBPF 程序到内核，采集目标 UID 的流量统计（字节数 / 包数 / 连接数 / 目标地址分布）
8. WHEN 用户开启 Legacy VPN 模式, THE tigerd SHALL 通过反射调用 `IConnectivityManager.startLegacyVpn` 建立 PPTP / L2TP / L2TP-IPSec-PSK VPN
9. WHEN 用户开启"全局代理绕过列表"（GFW/内网/广告域名）, THE tigerd SHALL 对列表中的目标绕过代理直连

---

### Requirement 8: WASM Plugin System (PluginEngine)

**User Story:** 作为高级用户和第三方开发者，我需要通过 WASM 插件扩展 Tiger 功能，支持热加载、沙箱隔离、零停机更新，并提供标准 SDK (tigerdk)。

#### Acceptance Criteria

1. WHEN 用户加载 WASM 插件文件, THE PluginEngine SHALL 校验插件签名、版本、能力声明，在 Wasmtime 沙箱中实例化，并注册其导出函数
2. WHEN 用户卸载插件, THE PluginEngine SHALL 终止实例、释放全部资源、取消全部 Hook 注册
3. THE PluginEngine SHALL 向插件暴露标准 API：读取当前 Profile、注册自定义 Hook Handler、返回修改后的值、访问 Rust 层指纹工具、调用受控的 JNI/Binder 接口
4. WHEN 插件尝试访问沙箱外资源（文件系统、网络、其他插件内存、Host 的 JNI 非白名单接口）, THE PluginEngine SHALL 拒绝访问并记录违规
5. WHEN 用户热重载插件（老版本运行中加载新版本）, THE PluginEngine SHALL 原子地完成实例切换，不中断正在进行的 Hook 处理
6. THE PluginEngine SHALL 支持插件间通信通过受控的 message bus，插件之间不能直接读写对方内存
7. WHEN 插件声明的能力（如"可修改 IMEI"）与当前用户权限不匹配, THE PluginEngine SHALL 拒绝加载并提示用户
8. THE Tiger_App SHALL 提供 `tigerdk` 开发者 SDK (Rust crate + 文档)，供第三方开发者编写 WASM 插件

---

### Requirement 9: Configuration Security (国密与国际双算法)

**User Story:** 作为隐私保护用户，我需要 Profile 数据加密存储、防篡改、跨进程访问受控，并支持国密 (SM2/SM3/SM4) 与国际 (AES/RSA/HMAC) 双算法。

#### Acceptance Criteria

1. THE Tiger_App SHALL 使用 AES-256-GCM（默认）或 SM4-GCM（国密模式）对所有 Profile 数据进行静态加密，密钥由 Fingerprint_Generator (Rust 层) 管理
2. WHEN ConfigProvider 收到查询, THE ConfigProvider SHALL 校验调用方的包签名是否匹配 `com.tiger.mask`，不匹配则拒绝返回配置数据
3. WHEN Tiger_App 检测到配置文件被篡改（HMAC-SHA256 或 HMAC-SM3 校验失败）, THE Tiger_App SHALL 拒绝加载并提示用户
4. THE Fingerprint_Generator SHALL 从设备绑定硬件信息（真实的 Serial + Android Keystore 硬件支撑密钥）派生加密密钥，使配置文件无法在其他设备解密
5. WHEN 用户启用"国密模式", THE Tiger_App SHALL 全局切换为 SM2（签名）/ SM3（哈希）/ SM4（加密）算法
6. THE Tiger_App SHALL 使用 Android Keystore 的 StrongBox（若硬件支持）或 TEE 存储根密钥

---

### Requirement 10: Fingerprint Consistency & AI Validator

**User Story:** 作为安全研究员，我需要生成的设备指纹内在自洽，并经 AI 模型校验"自然度"，避免被交叉验证检测。

#### Acceptance Criteria

1. WHEN Fingerprint_Generator 生成新设备身份, THE Fingerprint_Generator SHALL 保证 Build.FINGERPRINT 字符串匹配 `{brand}/{product}/{device}:{version}/{id}/{incremental}:{type}/{tags}` 格式
2. WHEN Fingerprint_Generator 生成新设备身份, THE Fingerprint_Generator SHALL 生成一个通过 Luhn 校验的 IMEI，且 TAC（前 8 位）匹配真实设备型号
3. WHEN Fingerprint_Generator 生成新设备身份, THE Fingerprint_Generator SHALL 从内置 DeviceDB（至少 10,000 个真机指纹）中选取 Build 属性，确保字段组合真实存在
4. WHEN Fingerprint_Generator 生成 MAC 地址, THE Fingerprint_Generator SHALL 使用真实硬件厂商 OUI 前缀，且 locally-administered 位正确
5. FOR ALL 生成身份的字段, THE Fingerprint_Generator SHALL 保证字段之间无矛盾（例如 Samsung MODEL 不会搭配 Xiaomi FINGERPRINT）
6. WHEN 用户生成或编辑 Profile, THE AI_Validator SHALL 给出 0-100 的"自然度"评分，并标记可疑字段组合（如安卓版本与设备发布年份不符）
7. WHEN AI_Validator 评分低于阈值（默认 70）, THE Tiger_App SHALL 警告用户并建议修正

---

### Requirement 11: Per-App Rules & Locale Override

**User Story:** 作为安全研究员，我需要对每个目标应用配置独立的伪装规则，包括时区、语言、国家/地区，以便不同应用看到不同环境。

#### Acceptance Criteria

1. WHEN 目标应用有 per-app 规则定义, THE Xposed_Module SHALL 使用该 app 的字段级覆盖而非 Profile 全局默认值
2. WHEN 目标应用无 per-app 规则, THE Xposed_Module SHALL 回落到激活 Profile 的全局设置
3. WHEN 用户将目标应用加入白名单（排除列表）, THE Xposed_Module SHALL 不对该应用施加任何 Hook
4. THE Tiger_App SHALL 允许用户为每个目标应用独立开关各伪装类别（device / sim / location / app_hide / webview / battery / cpu / memory / storage / camera / bluetooth）
5. WHEN 目标应用查询 `TimeZone.getDefault()` / `Calendar.getInstance()`, THE Xposed_Module SHALL 返回 per-app 规则中定义的时区
6. WHEN 目标应用查询 `Locale.getDefault()` / `Resources.getConfiguration().locale` / `Resources.getConfiguration().getLocales()`, THE Xposed_Module SHALL 返回 per-app 规则中定义的 Locale
7. WHEN 目标应用查询 `Settings.System.TIME_12_24` / date formats, THE Xposed_Module SHALL 返回与 Locale 一致的格式

---

### Requirement 12: Root Framework Compatibility

**User Story:** 作为多 Root 方案用户，我需要 Tiger 在 Magisk、KernelSU、APatch 三种 Root 环境下均可工作，并自动适配。

#### Acceptance Criteria

1. WHEN Tiger_App 启动, THE Tiger_App SHALL 自动探测已安装的 Root 框架（Magisk / KernelSU / APatch）并配置自身
2. WHEN tigerd 需要执行 Root 命令, THE tigerd SHALL 使用探测到的 Root 框架的 `su` 二进制获取权限
3. WHEN 用户将 Tiger 作为 Magisk / KSU / APatch 模块安装, THE Tiger_App SHALL 自动注册 Xposed 模块到 LSPosed（如果检测到）
4. WHEN Zygisk 可用（Magisk / APatch）, THE Tiger_App SHALL 提供 Zygisk 模式作为备选部署方案
5. WHEN Shamiko 已安装, THE Tiger_App SHALL 自动将自身 + 默认隐藏列表同步到 Shamiko 的 denylist
6. WHEN 检测到 KernelPatch, THE Tiger_App SHALL 通过 `kpm_man` 接口协调 KPM 内核模块

---

### Requirement 13: Sensor Fingerprint Spoofing

**User Story:** 作为安全研究员，我需要伪装传感器数据，防止目标应用使用传感器指纹识别我的真实设备。

#### Acceptance Criteria

1. WHEN 目标应用注册 `SensorEventListener`, THE Xposed_Module SHALL 拦截 `onSensorChanged` 回调，修改加速度计 / 陀螺仪 / 磁力计 / 气压计 / 环境光 / 距离传感器数据，匹配伪装设备 Profile
2. WHEN Fingerprint_Generator 生成传感器指纹, THE Fingerprint_Generator SHALL 生成与伪装型号已知传感器特征一致的基线值与噪声模式
3. WHEN 目标应用查询 `SensorManager.getSensorList()`, THE Xposed_Module SHALL 返回与伪装型号一致的传感器列表（厂商 / 名称 / 分辨率 / 最大量程）
4. THE Xposed_Module SHALL 在传感器数据中注入自然的随机扰动（模拟真机握持），避免数据过于规律被检测

---

### Requirement 14: Detection Evasion (Root / Xposed / Emulator / Frida)

**User Story:** 作为安全研究员，我需要 Tiger 能对抗常见的 Root / Xposed / 模拟器 / Frida 检测方法，使目标应用认为是在纯净真机运行。

#### Acceptance Criteria

1. WHEN 目标应用检测 Root (检查 su / Superuser.apk / test-keys / magisk 路径 / `busybox` / `Runtime.exec("su")`), THE Xposed_Module SHALL 拦截并返回非 Root 指示
2. WHEN 目标应用检测 Xposed (检查 `de.robv.android.xposed` 类加载 / `/proc/self/maps` 条目 / 堆栈帧 / Throwable.getStackTrace), THE Xposed_Module SHALL 隐藏所有 Xposed 相关痕迹
3. WHEN 目标应用读取 `/proc/self/maps` 或 `/proc/self/smaps`, THE Xposed_Module SHALL 过滤掉包含 xposed / magisk / lsposed / kernelsu / apatch / tiger 相关路径的条目
4. WHEN 目标应用进行模拟器检测 (Build 字段 / 传感器可用性 / 电池 / 蓝牙 / GPS 硬件 / CPU 核心数 / 温度), THE DeviceMask 与 SensorMask SHALL 提供真机一致的响应
5. WHEN 目标应用检测 Frida (扫描已加载的 .so / 读取 `/proc/self/maps` 匹配 frida / 连接 27042 端口 / Magic 字节), THE FridaKiller SHALL 拦截检测并返回"无 Frida"结果
6. WHEN 目标应用通过 `Debug.isDebuggerConnected()` / `ApplicationInfo.FLAG_DEBUGGABLE` 检测调试器, THE Xposed_Module SHALL 返回否
7. WHEN 目标应用检测 LSPosed `ServiceManager` 服务 ("lspd"), THE Xposed_Module SHALL 过滤掉该服务
8. THE Xposed_Module SHALL 在所有 Hook 操作中避免在目标进程的堆栈上留下自身类名

---

### Requirement 15: Mock User Data Cleaning (MockDataCleaner)

**User Story:** 作为隐私保护用户，我需要一键清理手机上的通讯录、短信、通话记录等历史数据，为新 Profile 提供干净环境。

#### Acceptance Criteria

1. WHEN 用户触发"清理通讯录", THE MockDataCleaner SHALL 通过 ContentResolver `content delete --uri content://com.android.contacts/raw_contacts` 和 `sqlite3 'DELETE FROM raw_contacts; DELETE FROM data;'` 双路径清理
2. WHEN 用户触发"清理短信", THE MockDataCleaner SHALL 通过 `content delete --uri content://sms` 与 sqlite3 直接清理双路径
3. WHEN 用户触发"清理通话记录", THE MockDataCleaner SHALL 通过 `content delete --uri content://call_log/calls` 与 sqlite3 双路径清理
4. WHEN 清理因 PRAGMA 约束失败, THE MockDataCleaner SHALL 降级尝试 `PRAGMA ignore_check_constraints=1`
5. WHEN 执行清理操作前, THE MockDataCleaner SHALL 先备份当前数据库到 `/sdcard/Tiger/backups/[timestamp]/` 目录
6. WHEN 清理完成, THE MockDataCleaner SHALL 向 Flutter UI 返回每个子任务的成功 / 失败 / 记录条数

---

### Requirement 16: Random User Data Generation (RandomDataGenerator)

**User Story:** 作为应用测试工程师，我需要生成伪造但真实感强的用户数据（通讯录、短信、通话记录、图片），为新 Profile 填充合理的使用痕迹。

#### Acceptance Criteria

1. WHEN 用户触发"生成假通讯录", THE RandomDataGenerator SHALL 从预置的姓名库（含家人 / 同事 / 客户 / 快递员分类：妈妈 / 爸爸 / 王总 / HR-Joy / 顺丰小哥等）与号段库（130-189 全号段）生成 50-200 条通讯录
2. WHEN 用户触发"生成假短信", THE RandomDataGenerator SHALL 按短信模板库（验证码 / 快递通知 / 账单提醒 / 营销 / 订单）生成 100-500 条短信，时间戳在过去 30 天内随机分布
3. WHEN 用户触发"生成假通话记录", THE RandomDataGenerator SHALL 生成与通讯录关联的 30-100 条通话记录，含时长（20-180 秒）、类型（拨入 / 拨出 / 未接）、时间
4. WHEN 用户触发"生成假图片/壁纸", THE RandomDataGenerator SHALL 从预置图片库或外部 API 下载图片到 `/sdcard/DCIM/`、`/sdcard/Pictures/Screenshots/`、设置壁纸
5. WHEN 生成时用户指定"一键同步"模式, THE RandomDataGenerator SHALL 按 runId 并行生成全部类型的数据并报告进度
6. THE RandomDataGenerator SHALL 保证生成的电话号码在通讯录、短信、通话记录三处一致

---

### Requirement 17: WebView Deep Fingerprint Defense (WebViewShield)

**User Story:** 作为安全研究员，我需要在 WebView 中注入 JS 指纹防御，防御 Canvas / WebGL / AudioContext / 字体 / UA 五大主流指纹技术。

#### Acceptance Criteria

1. WHEN 目标应用的 WebView 加载任何页面, THE WebViewShield SHALL 在页面 JS 执行前注入脚本，重写 `screen.width` / `height` / `availWidth` / `availHeight` / `colorDepth` / `pixelDepth` / `window.innerWidth` / `outerWidth` / `innerHeight` / `outerHeight` / `devicePixelRatio` 为伪装值
2. WHEN 页面调用 `HTMLCanvasElement.toDataURL()` / `CanvasRenderingContext2D.getImageData()`, THE WebViewShield SHALL 注入 per-Profile 的轻微噪声，保证同 Profile 结果一致、跨 Profile 结果不同
3. WHEN 页面调用 `WebGLRenderingContext.getParameter(gl.UNMASKED_VENDOR_WEBGL)` / `UNMASKED_RENDERER_WEBGL` / `VERSION` / `SHADING_LANGUAGE_VERSION` / `getExtension` / `getSupportedExtensions`, THE WebViewShield SHALL 返回与伪装设备型号一致的 GPU 信息
4. WHEN 页面调用 `AudioContext.getChannelData()` / `AnalyserNode.getFloatFrequencyData()`, THE WebViewShield SHALL 注入 per-Profile 一致的微小扰动
5. WHEN 页面枚举字体（通过 DOM offsetWidth 比较或 `document.fonts`）, THE WebViewShield SHALL 报告伪装字体列表
6. WHEN 目标应用 WebView 发起请求, THE WebViewShield SHALL 修改 User-Agent / Sec-CH-UA / Sec-CH-UA-Platform / Sec-CH-UA-Mobile 等请求头
7. WHEN 页面读取 `navigator.hardwareConcurrency` / `navigator.deviceMemory` / `navigator.platform` / `navigator.userAgentData`, THE WebViewShield SHALL 返回 Profile 对应值
8. WHEN 页面读取 `navigator.plugins` / `navigator.mimeTypes` / `navigator.languages`, THE WebViewShield SHALL 返回 per-Profile 配置值
9. WHEN 页面访问 `navigator.getBattery()`, THE WebViewShield SHALL 返回与系统 BatteryManager 一致的伪装值

---

### Requirement 18: Battery / Memory / CPU / Storage Spoofing

**User Story:** 作为安全研究员，我需要伪装电池、内存、CPU、存储信息，对抗反模拟器检测与资源指纹识别。

#### Acceptance Criteria

1. WHEN 目标应用查询 BatteryManager (`BATTERY_PROPERTY_CAPACITY` / `BATTERY_PROPERTY_STATUS` / `BATTERY_PROPERTY_CHARGE_COUNTER` / `BATTERY_PROPERTY_CURRENT_NOW` / `BATTERY_PROPERTY_CURRENT_AVERAGE` / `BATTERY_PROPERTY_ENERGY_COUNTER` / `getIntProperty`) 或注册 `ACTION_BATTERY_CHANGED` Intent Receiver, THE Xposed_Module SHALL 返回 Profile 中的伪装电量 / 充电状态 / 温度 / 电压 / 技术 / 健康度 / 设计容量 / 充电次数
2. WHEN 目标应用读取 `/proc/meminfo` 或查询 `ActivityManager.MemoryInfo`, THE Xposed_Module SHALL 返回 Profile 中的伪装总内存 / 可用内存 / 使用中内存
3. WHEN 目标应用读取 `/proc/cpuinfo` 或查询 `Runtime.availableProcessors()` / `/sys/devices/system/cpu/cpu*/*`, THE Xposed_Module SHALL 返回 Profile 中的伪装 CPU 型号 / 核心数 / 频率 / 架构
4. WHEN 目标应用调用 `StatFs` / `File.getTotalSpace()` / `getFreeSpace()` / `getUsableSpace()`, THE Xposed_Module SHALL 返回 Profile 中的伪装存储信息
5. WHEN 目标应用读取 `/sys/class/thermal/thermal_zone*/temp`, THE Xposed_Module SHALL 返回合理的伪装温度（波动范围 25-45°C）

---

### Requirement 19: Camera / Bluetooth / NFC Spoofing

**User Story:** 作为安全研究员，我需要伪装摄像头、蓝牙、NFC 硬件信息，对抗基于硬件枚举的指纹识别。

#### Acceptance Criteria

1. WHEN 目标应用调用 `CameraManager.getCameraIdList()` / `getCameraCharacteristics(id)`, THE Xposed_Module SHALL 返回与伪装型号一致的摄像头列表与特性（传感器尺寸 / 焦距 / 光圈 / 最大分辨率）
2. WHEN 目标应用调用 `BluetoothAdapter.getBondedDevices()` / 启动 BLE 扫描 / 调用 `startLeScan` / `startScan`, THE Xposed_Module SHALL 返回伪造的蓝牙设备列表（合法 MAC / 合理 RSSI / 真实设备名称样本）
3. WHEN 目标应用调用 `BluetoothAdapter.getName()` / `getAddress()` / `getState()` / `isEnabled()`, THE Xposed_Module SHALL 返回 Profile 中的伪装值
4. WHEN 目标应用调用 `NfcAdapter.isEnabled()` / `isSecureNfcEnabled()` / `getDefaultAdapter()`, THE Xposed_Module SHALL 按 Profile 返回
5. WHEN 目标应用调用 `AudioManager.getProperty(PROPERTY_OUTPUT_SAMPLE_RATE)` 等音频硬件属性, THE Xposed_Module SHALL 返回与伪装型号一致的值

---

### Requirement 20: Biometric Bypass

**User Story:** 作为安全研究员，我需要在需要时让目标应用的生物识别调用直接成功，以测试在绕过指纹/面容验证后的业务逻辑。

#### Acceptance Criteria

1. WHEN 启用"生物识别自动通过"且目标应用调用 `BiometricPrompt.authenticate` / `FingerprintManager.authenticate`, THE Xposed_Module SHALL 直接触发 `onAuthenticationSucceeded` 回调
2. WHEN 启用"生物识别始终失败" 模式, THE Xposed_Module SHALL 触发 `onAuthenticationFailed` / `onAuthenticationError`
3. THE Biometric Bypass 功能 SHALL 仅在 per-app 规则中明确启用时生效（默认关闭），并记录审计日志
4. WHEN 目标应用查询 `BiometricManager.canAuthenticate()` / `FingerprintManager.hasEnrolledFingerprints()`, THE Xposed_Module SHALL 按 Profile 返回

---

### Requirement 21: Play Integrity / SafetyNet / Widevine L1 Integrity Bypass

**User Story:** 作为高级用户，我需要 Tiger 与 Play Integrity Fix (PIF) 工作流协同，在使用 Tiger 同时通过 Play Integrity / SafetyNet 校验并报告 Widevine L1。

#### Acceptance Criteria

1. THE Tiger_App SHALL 内置或对接 PIF 兼容配置（`pif.json`），提供自动定期更新机制
2. WHEN 用户启用"Play Integrity Fix", THE Tiger_App SHALL 将 PIF 配置写入对应路径（Magisk module format）并触发生效
3. WHEN 目标应用通过 Play Integrity API 请求证明, THE Xposed_Module SHALL 配合 PIF 使响应通过 MEETS_DEVICE_INTEGRITY / MEETS_STRONG_INTEGRITY
4. WHEN 用户配置 Widevine 等级, THE Xposed_Module SHALL Hook MediaDrm 使目标应用查询到对应等级（L1 / L2 / L3）
5. WHEN 用户启用 Verified Boot 伪装, THE Xposed_Module SHALL Hook `ro.boot.verifiedbootstate` / `ro.boot.veritymode` / `ro.boot.flash.locked` / `avb_version`
6. THE Tiger_App SHALL 提供一键诊断工具，指示当前设备在 Play Integrity / SafetyNet 下的通过状态

---

### Requirement 22: Boot Persistence Service (BootGuard)

**User Story:** 作为日常使用者，我需要 Tiger 在开机后自动启动、进程保活、响应系统事件，无需每次手动点击。

#### Acceptance Criteria

1. WHEN 设备完成开机 (BOOT_COMPLETED / LOCKED_BOOT_COMPLETED), THE BootGuard SHALL 在独立 `:boot` 进程中启动前台服务（Foreground Service with dataSync type）
2. WHEN 系统收到 USER_PRESENT / ACTION_POWER_CONNECTED / ACTION_POWER_DISCONNECTED / CONNECTIVITY_CHANGE / MY_PACKAGE_REPLACED 事件, THE BootGuard SHALL 检查 tigerd 状态，必要时重启
3. THE BootGuard 前台服务 SHALL 在通知栏显示 Tiger 当前激活 Profile 名称 + 状态摘要
4. WHEN tigerd 异常退出, THE BootGuard SHALL 在 30 秒内重新启动 tigerd
5. WHEN 用户从最近任务中清理 Tiger_App, THE `:boot` 进程 SHALL 继续运行（`android:stopWithTask="false"`）
6. THE BootGuard SHALL 记录事件日志到环形缓冲区（最多 1000 条），供 UI 查看

---

### Requirement 23: Certificate Installer (CertInstaller)

**User Story:** 作为安全研究员，我需要将用户 CA 证书迁移到系统证书目录，以便目标应用信任我的 MITM 证书进行流量分析。

#### Acceptance Criteria

1. WHEN 用户导入一个 CA 证书 (.crt/.cer/.pem), THE CertInstaller SHALL 计算证书 hash 并以 `[hash].0` 命名
2. WHEN 用户执行"安装到系统证书区", THE CertInstaller SHALL 通过 tigerd 的 Root 权限将证书复制到 `/system/etc/security/cacerts/` 或（Android 14+）`/apex/com.android.conscrypt/cacerts/`
3. WHEN 检测到 Magisk / KSU / APatch, THE CertInstaller SHALL 生成对应的 Root 框架模块（类似 MoveCertificate）以保证 OTA 不丢失
4. WHEN 用户卸载证书, THE CertInstaller SHALL 删除对应文件并可选重启生效
5. WHEN 检测到 Android 14+ 的 APEX cacerts, THE CertInstaller SHALL 使用 bind mount 方式（通过 Zygisk 或 Magisk 模块机制）

---

### Requirement 24: OneKey External API (Tasker Integration)

**User Story:** 作为自动化用户，我需要通过 ContentProvider API 从 Tasker / Automate / ADB shell 调用 Tiger 的核心功能，实现无 UI 自动化。

#### Acceptance Criteria

1. THE Tiger_App SHALL 暴露 ContentProvider (`content://com.tiger.mask.onekey`) 支持以下方法：`execute` / `backup` / `restore` / `s5_start` / `s5_stop` / `switch_profile` / `randomize_location` / `clean_mock` / `generate_mock`
2. WHEN 外部调用 OneKeyApi `call(method, arg, Bundle)`, THE OneKeyApi SHALL 在独立 FlutterEngine 中执行并在最长 10 分钟内返回结果
3. WHEN 执行调用, THE OneKeyApi SHALL 在通知栏显示调用进度与结果（含成功 / 失败）
4. WHEN 调用超时, THE OneKeyApi SHALL 返回超时 Bundle 并弹出 Toast
5. THE OneKeyApi SHALL 校验调用方是否在白名单（默认允许 Tasker / Automate / shell UID 2000）
6. THE Tiger_App SHALL 提供一个导出的 Tasker 插件 `.prj.xml`，预置所有 OneKey 操作

---

### Requirement 25: Cloud Profile Sync (E2E Encrypted)

**User Story:** 作为多设备用户，我需要将 Profile 加密同步到云端，并可在其他设备拉取，全过程端到端加密（服务端不可读）。

#### Acceptance Criteria

1. WHEN 用户启用"云同步", THE Tiger_App SHALL 要求用户设置强口令（>= 12 字符），并基于口令通过 Argon2id 派生 256-bit 主密钥
2. WHEN 上传 Profile, THE Tiger_App SHALL 使用主密钥派生的数据密钥对 Profile 进行 AES-256-GCM 加密后上传
3. THE CloudSync SHALL 仅上传加密后的 blob，服务器无法解密任何 Profile 内容
4. WHEN 用户在新设备登录, THE Tiger_App SHALL 通过口令验证后拉取加密 blob 并解密
5. WHEN 同一个 Profile 在多设备被修改, THE CloudSync SHALL 通过版本向量 (vector clock) 检测冲突并由用户决议
6. THE CloudSync SHALL 支持选择性同步（按 Profile 粒度）
7. THE Tiger_App SHALL 提供"本地优先"模式，默认全部数据仅存本地

---

### Requirement 26: Automation & Scheduling (ScheduleEngine)

**User Story:** 作为自动化使用者，我需要定时或按规则自动执行 Tiger 操作（如工作日 8AM 切换到"工作机"Profile，每小时随机化位置）。

#### Acceptance Criteria

1. THE Tiger_App SHALL 提供 cron-like 的调度语法（分 时 日 月 周），支持秒级精度
2. WHEN 定义的时间触发, THE ScheduleEngine SHALL 执行关联的操作（切换 Profile / 随机化位置 / 启停代理 / 清理数据 / 生成数据）
3. THE ScheduleEngine SHALL 支持基于事件的触发器（连接到特定 WiFi / 到达特定位置 / 充电开始 / 电量低于阈值）
4. WHEN 设备处于 Doze 模式, THE ScheduleEngine SHALL 使用 `AlarmManager.setExactAndAllowWhileIdle` 保证准时触发
5. THE ScheduleEngine SHALL 记录每次触发的结果（成功 / 失败 / 原因），UI 可查看历史
6. THE Tiger_App SHALL 允许用户"一键演练"规则，验证行为

---

### Requirement 27: Hook Call Tracer / Debugger (HookTracer)

**User Story:** 作为开发者与高级用户，我需要实时查看每一次 Hook 调用的详细信息（调用方堆栈 / 参数 / 返回值），用于调试和检测规避。

#### Acceptance Criteria

1. WHEN 用户在 Tiger_App 中启用 HookTracer, THE Xposed_Module SHALL 将每次 Hook 调用的 metadata（目标方法 / 调用方类与方法 / 参数摘要 / 返回值摘要 / 时间戳）写入环形缓冲区
2. THE Tiger_App SHALL 以实时流方式在 UI 中显示 trace 条目，支持按目标应用、Hook 点、调用方过滤
3. WHEN trace 条目超过 10,000 条, THE HookTracer SHALL 循环覆盖最旧条目
4. WHEN 用户选中一条 trace, THE Tiger_App SHALL 展示完整堆栈与参数 JSON
5. THE HookTracer SHALL 支持导出 trace 到文件（JSON 或 pretty-printed 文本）
6. WHEN HookTracer 禁用, THE Xposed_Module SHALL 零开销（编译期判断）
7. THE HookTracer SHALL 支持"条件断点"：满足条件时冻结目标调用等待用户在 UI 操作（放行 / 修改返回值 / 抛异常）

---

### Requirement 28: Real Device Database with Cloud Updates (DeviceDB)

**User Story:** 作为安全研究员，我需要一个庞大且持续更新的真机指纹数据库，作为生成 Profile 的素材池。

#### Acceptance Criteria

1. THE Tiger_App SHALL 内置至少 10,000 条真机指纹数据（品牌 / 型号 / 年份 / Build / 传感器清单 / 摄像头清单 / 显示参数 / GPU 信息 / 字体清单 / UA 模板）
2. WHEN DeviceDB 连接云端, THE DeviceDB SHALL 执行签名校验的差分更新，仅下载变更条目
3. WHEN 用户选择"按型号快速生成", THE DeviceDB SHALL 从指定型号条目一键创建 Profile
4. THE DeviceDB SHALL 支持全文搜索（按品牌 / 型号 / 年份 / 屏幕尺寸）
5. WHEN 云端更新推送新条目, THE Tiger_App SHALL 在通知栏提示并允许用户选择性更新
6. THE DeviceDB 更新源 SHALL 使用 Ed25519 签名，客户端校验签名后才信任

---

### Requirement 29: Network Traffic Record & Replay (Behavioral Defense)

**User Story:** 作为安全研究员，我需要录制真机上目标应用的网络请求模式，在伪装时重放这些模式以对抗行为指纹。

#### Acceptance Criteria

1. WHEN 用户在真机录制模式下启动目标应用, THE NetProxy SHALL 通过 MITM 透明代理录制该应用发出的 HTTP/HTTPS 请求（URL / 方法 / 请求头模板 / 请求体结构 / 响应头模板）到本地回放库
2. WHEN 回放模式启用, THE NetProxy SHALL 在相同 URL 命中时按录制模板返回响应（支持占位符替换：时间戳 / UUID / 认证 token）
3. THE Record 功能 SHALL 自动脱敏敏感字段（密码 / OTP / Session token 等），写入前替换为占位符
4. THE Tiger_App SHALL 允许用户浏览录制条目并手动编辑模板
5. THE Replay 功能 SHALL 仅对明确选择的 URL 生效，不影响其他请求

---

### Requirement 30: Hot-Patch Hook System (Plugin-Driven Hot Reload)

**User Story:** 作为高级用户，我需要在不重启目标应用的前提下更新 Hook 逻辑，以便快速响应新的检测手段。

#### Acceptance Criteria

1. WHEN 用户推送新的 WASM 插件 (containing Hook logic), THE PluginEngine SHALL 加载新插件并在 `XC_MethodHook` 层面原子地替换老 Hook
2. WHEN 替换进行中有并发调用到同一 Hook 点, THE PluginEngine SHALL 使用无锁 CAS 保证每个调用要么走老逻辑要么走新逻辑，不会混合
3. THE Hot-Patch 操作 SHALL 零停机完成（< 10 ms）
4. WHEN 新插件加载失败, THE PluginEngine SHALL 回滚到老插件并报告错误
5. THE Tiger_App SHALL 提供 Hook 补丁市场入口（后期），用户订阅即可接收社区补丁

---

### Requirement 31: Honey-Pot Fields (反追踪欺骗)

**User Story:** 作为隐私保护用户，我需要对常见追踪字段返回 per-Profile 的独特值而非真实值，让追踪者以为识别到了设备，实则是一个独立虚拟身份。

#### Acceptance Criteria

1. WHEN 目标应用查询 Google Advertising ID (AAID), THE Xposed_Module SHALL 返回 per-Profile 独立 UUID
2. WHEN 目标应用查询 Facebook Install Referrer / Install Token, THE Xposed_Module SHALL 返回 per-Profile 独立值
3. WHEN 目标应用通过 `InstallReferrerClient` 查询安装来源, THE Xposed_Module SHALL 返回 Profile 配置的安装来源模板（含时间戳 / 渠道 / UTM 参数）
4. THE Honey-Pot 字段列表 SHALL 至少覆盖：AAID / FB Referrer / Huawei OAID / Xiaomi GAID / vivo VAID / Samsung TIFA / Adjust / AppsFlyer / Branch / Kochava
5. WHEN 用户在同一 Profile 内切换不同"追踪身份", THE Xposed_Module SHALL 统一更新全部 Honey-Pot 字段

---

### Requirement 32: Multi-User / Work Profile Support

**User Story:** 作为企业用户，我需要在 Android 多用户 / 工作空间中独立管理 Tiger 配置。

#### Acceptance Criteria

1. WHEN 设备有多个 Android 用户 (主用户 + 访客 / 工作空间), THE Tiger_App SHALL 为每个用户 ID 独立存储配置
2. WHEN 在工作空间运行, THE Xposed_Module SHALL 仅对该用户空间下的目标应用生效
3. THE Tiger_App SHALL 在 UI 中清晰标识当前用户空间与激活 Profile

---

### Requirement 33: Dynamic Hook Class Generation

**User Story:** 作为插件开发者，我需要在运行时动态生成 Xposed Hook 类，支持插件自定义 Hook 目标而无需重编译。

#### Acceptance Criteria

1. WHEN WASM 插件声明一个新 Hook 点 (target class / method / params), THE PluginEngine SHALL 在运行时生成对应的 Kotlin Hook 类并注册到 LSPosed
2. THE 动态生成 SHALL 使用 ByteBuddy 或同等工具，生成的类驻留在独立 ClassLoader 以便卸载
3. WHEN 插件卸载, THE PluginEngine SHALL 卸载其动态生成的类并清理 LSPosed 注册
4. THE 动态生成过程 SHALL 对 Hook 调用的性能开销低于 10%（相比静态 Hook）

---

### Requirement 34: Tiger Developer SDK (tigerdk)

**User Story:** 作为第三方开发者，我需要一个文档齐全的 SDK 来编写 Tiger WASM 插件，降低开发门槛。

#### Acceptance Criteria

1. THE Tiger_App 项目 SHALL 发布 `tigerdk` Rust crate，包含 Profile 访问、Hook 注册、日志、受控 JNI 等 API
2. THE tigerdk SHALL 提供 `#[tiger_hook(class="android.os.Build", field="MODEL")]` 等声明式宏
3. THE tigerdk SHALL 附带示例插件（如 "替换 Build.MODEL 为自定义值"）
4. THE tigerdk 文档 SHALL 覆盖：入门、API 参考、沙箱限制、签名与发布流程、常见陷阱
5. THE Tiger 团队 SHALL 提供官方插件签名工具 `tiger-sign`

---

### Requirement 35: UI & Accessibility (Flutter)

**User Story:** 作为终端用户，我需要一个现代化、易用、支持暗色主题、无障碍的 UI，远好于熊猫玩机的基础界面。

#### Acceptance Criteria

1. THE Tiger_App UI SHALL 基于 Material 3 设计语言，支持动态色彩（Android 12+）
2. THE Tiger_App SHALL 支持浅色 / 深色 / 跟随系统 三种主题模式
3. THE Tiger_App SHALL 支持至少 `zh-CN` / `zh-TW` / `en` / `ja` / `ko` 五种界面语言
4. THE Tiger_App SHALL 满足 WCAG 2.1 Level AA 可访问性标准（对比度 / 触摸目标尺寸 / 屏幕阅读器兼容）
5. WHEN 用户启用"专业模式", THE Tiger_App SHALL 解锁全部高级选项（否则简化以避免新手误操作）
6. THE Tiger_App SHALL 提供交互式新手引导（首次启动）
7. THE Tiger_App SHALL 提供内置使用文档 / FAQ / 问题上报入口

---

### Requirement 36: Telemetry, Logging & Crash Reporting (Privacy-First)

**User Story:** 作为开发者，我需要收集错误报告与基础使用统计以改进产品，同时尊重用户隐私（默认完全关闭）。

#### Acceptance Criteria

1. WHEN 用户未显式同意, THE Tiger_App SHALL 不上报任何遥测数据或崩溃日志到外部服务器
2. THE Tiger_App SHALL 在本地保存完整的运行日志（环形缓冲区，可导出）
3. WHEN 用户同意遥测, THE Tiger_App SHALL 仅上传：应用版本 / Android 版本 / 崩溃堆栈 / 所用功能类别（布尔）；不上传 Profile 内容、目标应用列表、任何个人可识别信息
4. THE 遥测上报 SHALL 使用 TLS 1.3 + 证书固定
5. THE Tiger_App SHALL 在"隐私与日志" 页面明确列示收集的字段，供用户审计
