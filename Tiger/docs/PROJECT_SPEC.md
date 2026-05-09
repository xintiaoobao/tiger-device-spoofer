# Tiger — 全功能改机工具箱

## 项目概览

| 项目 | 信息 |
|------|------|
| 名称 | Tiger |
| 包名 | `com.tiger.mask` |
| 目标 Android | 10 - 15 (API 29-35) |
| 架构 | arm64-v8a |
| Root 方案 | Magisk / KernelSU / APatch |
| Xposed 框架 | LSPosed / LSPosed_mod |
| UI | Flutter 3.x |
| 原生层 | Kotlin (Xposed + Android) |
| 底层引擎 | Rust (WASM 运行时 + 安全模块) |

---

## 核心模块

### 1. 设备信息伪装 (DeviceMask)
- IMEI / MEID
- Android ID
- 序列号 (Serial Number)
- MAC 地址 (WiFi / Bluetooth)
- OAID / AAID / VAID
- Build.* 系列属性 (MODEL, BRAND, MANUFACTURER, FINGERPRINT, PRODUCT, DEVICE)
- System Properties (ro.build.*, ro.product.*, persist.sys.*)
- DRM ID (Widevine Device ID)
- GSF ID (Google Services Framework)
- 传感器指纹

### 2. SIM 卡 / 运营商伪装 (SimMask)
- ICCID
- IMSI
- 运营商名称 (MCC/MNC)
- 电话号码
- SIM 卡状态
- 信号强度
- 网络类型 (4G/5G)
- 双卡支持

### 3. 应用隐藏 (AppHide)
- 对目标应用隐藏指定 App 列表
- Hook PackageManager 全系列方法
- Hook Intent 解析
- 文件系统级隐藏 (/data/app, /data/data)
- 进程列表隐藏

### 4. GPS 定位伪装 (LocationMask)
- 经纬度自定义
- 海拔 / 速度 / 方向
- 基站定位伪装 (Cell ID)
- WiFi 定位伪装 (BSSID/SSID)
- 路线模拟 (GPX 导入)
- 摇杆模式

### 5. 网络代理 (NetProxy)
- SOCKS5 代理 (ipt2socks)
- HTTP/HTTPS 代理
- 全局 / 分应用代理
- Legacy VPN (PPTP/L2TP)
- 代理链
- DNS 自定义

### 6. WASM 插件系统 (PluginEngine)
- Wasmtime 运行时
- 插件热加载 / 卸载
- 沙箱隔离
- 标准 API 接口
- 插件市场（后期）

---

## 项目结构

```
Tiger/
├── app/                          # Android 主工程 (Kotlin)
│   ├── src/main/
│   │   ├── java/com/tiger/mask/
│   │   │   ├── MainActivity.kt
│   │   │   ├── TigerApplication.kt
│   │   │   ├── daemon/           # 守护进程 (tigerd)
│   │   │   ├── provider/         # ContentProvider API
│   │   │   └── service/          # 前台服务
│   │   ├── AndroidManifest.xml
│   │   └── res/
│   └── build.gradle.kts
│
├── xposed/                       # Xposed 模块 (Kotlin)
│   ├── src/main/java/com/tiger/mask/xposed/
│   │   ├── MainHook.kt           # 入口
│   │   ├── core/
│   │   │   ├── DeviceMask.kt     # 设备伪装
│   │   │   ├── SimMask.kt        # SIM 伪装
│   │   │   ├── AppHide.kt        # 应用隐藏
│   │   │   ├── LocationMask.kt   # 定位伪装
│   │   │   └── NetProxy.kt       # 网络代理
│   │   ├── hooks/                # 具体 Hook 实现
│   │   │   ├── BuildHook.kt
│   │   │   ├── TelephonyHook.kt
│   │   │   ├── PackageManagerHook.kt
│   │   │   ├── LocationHook.kt
│   │   │   ├── SettingsHook.kt
│   │   │   ├── SystemPropertiesHook.kt
│   │   │   ├── WifiHook.kt
│   │   │   └── SensorHook.kt
│   │   ├── config/               # 配置读取
│   │   └── util/
│   └── build.gradle.kts
│
├── flutter_ui/                   # Flutter UI 模块
│   ├── lib/
│   │   ├── main.dart
│   │   ├── app/
│   │   │   ├── router.dart
│   │   │   └── theme.dart
│   │   ├── features/
│   │   │   ├── device/           # 设备伪装页面
│   │   │   ├── sim/              # SIM 伪装页面
│   │   │   ├── app_hide/         # 应用隐藏页面
│   │   │   ├── location/         # 定位伪装页面
│   │   │   ├── proxy/            # 代理页面
│   │   │   ├── plugin/           # 插件管理页面
│   │   │   └── profile/          # 配置方案管理
│   │   ├── services/             # 平台通道
│   │   └── widgets/              # 通用组件
│   └── pubspec.yaml
│
├── rust_core/                    # Rust 核心 (JNI)
│   ├── src/
│   │   ├── lib.rs
│   │   ├── wasm_engine.rs        # WASM 运行时
│   │   ├── crypto.rs             # 加密/配置保护
│   │   ├── fingerprint.rs        # 指纹生成算法
│   │   └── jni_bridge.rs         # JNI 接口
│   ├── Cargo.toml
│   └── build.rs
│
├── daemon/                       # 守护进程 (tigerd)
│   └── src/main/java/com/tiger/mask/daemon/
│       ├── Main.kt               # app_process 入口
│       ├── CommandServer.kt      # 命令服务
│       └── RootExecutor.kt       # Root 命令执行
│
├── docs/
│   ├── PROJECT_SPEC.md           # 本文件
│   ├── ARCHITECTURE.md           # 架构设计
│   └── HOOK_REFERENCE.md         # Hook 点参考
│
├── build.gradle.kts              # 根构建文件
├── settings.gradle.kts
└── gradle.properties
```

---

## 对比熊猫玩机的改进点

| 维度 | 熊猫玩机 | Tiger |
|------|----------|-------|
| 代码质量 | 重度混淆，单 DEX | 模块化，清晰分层 |
| 配置管理 | 不明确 | Profile 方案系统，一键切换 |
| Hook 覆盖 | 基础设备信息 + SIM | 全量覆盖含传感器/DRM/GSF |
| 定位伪装 | 未见 | 完整 GPS + 基站 + WiFi |
| 插件系统 | WASM 但接口不明 | 标准化 API + 文档 + 市场 |
| 应用隐藏 | 集成 HideMyAppList | 自研，更深度集成 |
| 安全性 | libz9_sec 单点 | Rust 全链路加密 + 完整性校验 |
| 多方案支持 | Magisk/KSU/APatch | 同上 + 自动检测 |
| 守护进程 | z9d 基础实现 | tigerd 完整命令系统 |
| UI/UX | Flutter 基础 | Material 3 + 动效 + 暗色 |

---

## 开发路线图

### Phase 1 — 基础骨架 (Week 1-2)
- [ ] 项目初始化 (Gradle multi-module)
- [ ] Flutter UI 骨架 + 路由
- [ ] Xposed 模块骨架 + LSPosed 注册
- [ ] Flutter ↔ Kotlin 平台通道
- [ ] 配置存储 (SharedPreferences + ContentProvider)

### Phase 2 — 设备伪装核心 (Week 3-4)
- [ ] Build.* Hook
- [ ] Settings.Secure / Settings.Global Hook
- [ ] SystemProperties Hook
- [ ] Android ID / Serial Hook
- [ ] MAC 地址 Hook
- [ ] 指纹生成算法 (Rust)
- [ ] Profile 方案管理 UI

### Phase 3 — SIM + 应用隐藏 (Week 5-6)
- [ ] TelephonyManager Hook
- [ ] SubscriptionManager Hook
- [ ] PackageManager Hook (全方法)
- [ ] 文件系统隐藏
- [ ] 进程隐藏

### Phase 4 — 定位 + 代理 (Week 7-8)
- [ ] LocationManager Hook
- [ ] GnssStatus Hook
- [ ] Cell Info Hook
- [ ] WiFi Scan Hook
- [ ] ipt2socks 集成
- [ ] VPN 连接管理

### Phase 5 — 插件系统 + 守护进程 (Week 9-10)
- [ ] Rust WASM 引擎
- [ ] 插件 API 设计
- [ ] tigerd 守护进程
- [ ] 开机自启

### Phase 6 — 打磨 + 安全 (Week 11-12)
- [ ] 完整性校验
- [ ] 配置加密
- [ ] UI 打磨
- [ ] 测试 + 兼容性
