# Tiger 架构设计

## 整体架构图

```
┌─────────────────────────────────────────────────────────┐
│                    Flutter UI Layer                       │
│  ┌──────┐ ┌──────┐ ┌──────┐ ┌──────┐ ┌──────┐ ┌──────┐│
│  │Device│ │ SIM  │ │ Hide │ │ GPS  │ │Proxy │ │Plugin││
│  │ Mask │ │ Mask │ │ Apps │ │ Mock │ │ Net  │ │Engine││
│  └──┬───┘ └──┬───┘ └──┬───┘ └──┬───┘ └──┬───┘ └──┬───┘│
└─────┼────────┼────────┼────────┼────────┼────────┼─────┘
      │        │        │        │        │        │
      └────────┴────────┴───┬────┴────────┴────────┘
                            │ MethodChannel / EventChannel
┌───────────────────────────┼─────────────────────────────┐
│              Android Native Layer (Kotlin)                │
│                           │                              │
│  ┌────────────────────────┼────────────────────────┐    │
│  │         ConfigProvider (ContentProvider)          │    │
│  │  ┌─────────┐  ┌──────────┐  ┌───────────────┐  │    │
│  │  │Profiles │  │PerApp    │  │ Global Config │  │    │
│  │  │Manager  │  │Settings  │  │               │  │    │
│  │  └─────────┘  └──────────┘  └───────────────┘  │    │
│  └─────────────────────────────────────────────────┘    │
│                           │                              │
│  ┌────────────────────────┼────────────────────────┐    │
│  │              tigerd (守护进程)                     │    │
│  │  app_process → Root 权限执行                      │    │
│  │  ┌──────────┐  ┌──────────┐  ┌──────────────┐  │    │
│  │  │iptables  │  │ File Ops │  │ Process Mgmt │  │    │
│  │  └──────────┘  └──────────┘  └──────────────┘  │    │
│  └─────────────────────────────────────────────────┘    │
└─────────────────────────────────────────────────────────┘
                            │
                    reads config via
                    ContentProvider
                            │
┌───────────────────────────┼─────────────────────────────┐
│              Xposed Module Layer (Kotlin)                 │
│                           │                              │
│  ┌────────────────────────┼────────────────────────┐    │
│  │              MainHook (Entry Point)              │    │
│  │                        │                         │    │
│  │  handleLoadPackage() → route by packageName      │    │
│  └────────────────────────┼────────────────────────┘    │
│              ┌────────────┼────────────┐                 │
│              ▼            ▼            ▼                  │
│  ┌──────────────┐ ┌────────────┐ ┌──────────────┐      │
│  │  Framework   │ │  Target    │ │  SystemUI    │      │
│  │  Hooks       │ │  App Hooks │ │  Hooks       │      │
│  │             │ │            │ │              │      │
│  │ • Build.*   │ │ • Per-app  │ │ • Signal     │      │
│  │ • SysProp   │ │   device   │ │ • Carrier    │      │
│  │ • Settings  │ │   values   │ │ • Status     │      │
│  │ • Telephony │ │ • AppHide  │ │              │      │
│  │ • Location  │ │ • Location │ │              │      │
│  │ • PkgMgr    │ │            │ │              │      │
│  └──────────────┘ └────────────┘ └──────────────┘      │
└─────────────────────────────────────────────────────────┘
                            │
                      JNI calls
                            │
┌───────────────────────────┼─────────────────────────────┐
│              Rust Native Layer (libtiger_core.so)         │
│                           │                              │
│  ┌──────────────┐ ┌────────────┐ ┌──────────────┐      │
│  │ Fingerprint  │ │   Crypto   │ │ WASM Engine  │      │
│  │ Generator    │ │            │ │ (Wasmtime)   │      │
│  │              │ │ • AES-256  │ │              │      │
│  │ • 真实设备库 │ │ • Config   │ │ • Plugin API │      │
│  │ • 关联生成   │ │   encrypt  │ │ • Sandbox    │      │
│  │ • 一致性校验 │ │ • Integrity│ │ • Hot reload │      │
│  └──────────────┘ └────────────┘ └──────────────┘      │
└─────────────────────────────────────────────────────────┘
```

---

## 数据流

### 配置写入流程
```
Flutter UI → MethodChannel → Kotlin → SharedPreferences/DB
                                    → ContentProvider (跨进程共享)
```

### Hook 读取配置流程
```
Xposed Hook 触发 → 读取 ContentProvider → 获取目标 app 的伪装配置 → 返回假值
```

### Profile 方案系统
```
Profile = {
  name: "工作手机",
  device: { brand: "Samsung", model: "SM-G998B", ... },
  sim: { carrier: "中国移动", mcc: "460", mnc: "00", ... },
  location: { lat: 39.9042, lng: 116.4074, ... },
  hidden_apps: ["com.tiger.mask", "de.robv.android.xposed.installer"],
  per_app_rules: {
    "com.target.app": { apply_device: true, apply_sim: true, ... }
  }
}
```

---

## 关键设计决策

### 1. 为什么用 ContentProvider 做配置共享？
- Xposed 模块运行在目标 App 进程中
- 不能直接读取 Tiger 的 SharedPreferences（跨进程）
- ContentProvider 是 Android 标准的跨进程数据共享方案
- 支持实时更新，不需要重启

### 2. 为什么需要守护进程 (tigerd)？
- 某些操作需要 Root 权限（iptables、文件系统操作）
- Flutter/Xposed 进程不一定有 Root
- tigerd 通过 `su -c app_process` 启动，持有 Root 权限
- 提供命令接口，其他组件通过 socket/binder 调用

### 3. 为什么用 Rust 做指纹生成？
- 设备指纹需要**关联一致性**（同一 Profile 的 IMEI、Build.FINGERPRINT、序列号要逻辑自洽）
- Rust 性能好，适合密集计算
- 同时承担配置加密职责，防止被其他 App 读取配置
- WASM 引擎本身就是 Rust 生态 (Wasmtime)

### 4. Xposed 作用域设计
```
必须 Hook 的进程：
- android (system_server)     → 系统级属性、PackageManager、Telephony
- com.android.phone           → 电话/SIM 相关
- com.android.systemui        → 状态栏显示
- [目标应用]                   → 按需 Hook
```

### 5. 分应用配置
- 每个目标 App 可以有独立的伪装配置
- 支持"全局默认 + 单独覆盖"模式
- 某些 App 可以排除（白名单）

---

## 安全设计

### 配置保护
- 配置文件用 AES-256-GCM 加密存储
- 密钥由 Rust 层管理，绑定设备硬件信息
- ContentProvider 通过签名校验限制访问

### 完整性校验
- Rust 层校验 APK 签名
- 检测 Frida/调试器附加
- 检测配置文件篡改

### 反检测
- Hook 点覆盖常见检测手段
- 隐藏自身 Xposed 模块痕迹
- 隐藏 Magisk/KSU 痕迹（配合 Shamiko/Zygisk）
