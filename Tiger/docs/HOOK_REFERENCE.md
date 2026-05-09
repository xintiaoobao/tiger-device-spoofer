# Tiger Hook 点参考手册

## 1. 设备信息伪装 Hook 点

### Build 类字段
| Hook 目标 | 类型 | 说明 |
|-----------|------|------|
| `android.os.Build.BRAND` | Field | 品牌 |
| `android.os.Build.MODEL` | Field | 型号 |
| `android.os.Build.MANUFACTURER` | Field | 制造商 |
| `android.os.Build.PRODUCT` | Field | 产品名 |
| `android.os.Build.DEVICE` | Field | 设备名 |
| `android.os.Build.HARDWARE` | Field | 硬件名 |
| `android.os.Build.BOARD` | Field | 主板名 |
| `android.os.Build.DISPLAY` | Field | 显示版本 |
| `android.os.Build.FINGERPRINT` | Field | 完整指纹 |
| `android.os.Build.SERIAL` | Field | 序列号 (deprecated) |
| `android.os.Build.HOST` | Field | 构建主机 |
| `android.os.Build.ID` | Field | 构建 ID |
| `android.os.Build.TAGS` | Field | 构建标签 |
| `android.os.Build.TYPE` | Field | 构建类型 |
| `android.os.Build.TIME` | Field | 构建时间 |
| `android.os.Build.VERSION.SDK_INT` | Field | SDK 版本 |
| `android.os.Build.VERSION.RELEASE` | Field | 版本号 |
| `android.os.Build.VERSION.SECURITY_PATCH` | Field | 安全补丁 |
| `android.os.Build.VERSION.INCREMENTAL` | Field | 增量版本 |

### SystemProperties
| Hook 目标 | 说明 |
|-----------|------|
| `android.os.SystemProperties.get(String)` | 读取系统属性 |
| `android.os.SystemProperties.get(String, String)` | 带默认值 |
| 需要拦截的 key 前缀: `ro.build.*`, `ro.product.*`, `ro.hardware.*`, `persist.sys.*`, `gsm.*` | |

### Settings
| Hook 目标 | 说明 |
|-----------|------|
| `Settings.Secure.getString(cr, "android_id")` | Android ID |
| `Settings.Global.getString(cr, "device_name")` | 设备名称 |
| `Settings.System.getString(cr, "bluetooth_name")` | 蓝牙名称 |

### 序列号 / 硬件标识
| Hook 目标 | 说明 |
|-----------|------|
| `android.os.Build.getSerial()` | API 26+ 序列号 |
| `android.os.SystemProperties.get("ro.serialno")` | 序列号 (底层) |
| `android.provider.Settings.Secure.getString(cr, "android_id")` | Android ID |

### MAC 地址
| Hook 目标 | 说明 |
|-----------|------|
| `java.net.NetworkInterface.getHardwareAddress()` | 网卡 MAC |
| `android.net.wifi.WifiInfo.getMacAddress()` | WiFi MAC |
| `android.bluetooth.BluetoothAdapter.getAddress()` | 蓝牙 MAC |
| 文件: `/sys/class/net/wlan0/address` | WiFi MAC 文件 |
| 文件: `/sys/class/net/eth0/address` | 以太网 MAC 文件 |

### IMEI / MEID
| Hook 目标 | 说明 |
|-----------|------|
| `TelephonyManager.getDeviceId()` | IMEI (deprecated) |
| `TelephonyManager.getDeviceId(int)` | 指定卡槽 IMEI |
| `TelephonyManager.getImei()` | IMEI (API 26+) |
| `TelephonyManager.getImei(int)` | 指定卡槽 |
| `TelephonyManager.getMeid()` | MEID |
| `TelephonyManager.getMeid(int)` | 指定卡槽 |

### DRM / 广告 ID
| Hook 目标 | 说明 |
|-----------|------|
| `android.media.MediaDrm` → `getPropertyByteArray("deviceUniqueId")` | Widevine ID |
| `com.google.android.gms.ads.identifier.AdvertisingIdClient` | Google 广告 ID |
| GSF ID: `content://com.google.android.gsf.gservices` | Google Services Framework ID |

---

## 2. SIM 卡伪装 Hook 点

### TelephonyManager
| Hook 目标 | 说明 |
|-----------|------|
| `getSimOperator()` | MCC+MNC |
| `getSimOperatorName()` | 运营商名称 |
| `getSimCountryIso()` | SIM 国家 |
| `getSimSerialNumber()` | ICCID |
| `getSubscriberId()` | IMSI |
| `getLine1Number()` | 电话号码 |
| `getNetworkOperator()` | 网络运营商 |
| `getNetworkOperatorName()` | 网络运营商名称 |
| `getNetworkCountryIso()` | 网络国家 |
| `getNetworkType()` | 网络类型 |
| `getDataNetworkType()` | 数据网络类型 |
| `getPhoneType()` | 手机类型 |
| `getSimState()` | SIM 状态 |
| `getSignalStrength()` | 信号强度 |
| `getCellLocation()` | 基站位置 |
| `getAllCellInfo()` | 所有基站信息 |

### SubscriptionManager (API 22+)
| Hook 目标 | 说明 |
|-----------|------|
| `getActiveSubscriptionInfoList()` | 活跃 SIM 列表 |
| `getActiveSubscriptionInfo(int)` | 指定 SIM 信息 |
| `getActiveSubscriptionInfoCount()` | SIM 数量 |

### TelephonyRegistry (system_server)
| Hook 目标 | 说明 |
|-----------|------|
| `notifySignalStrengthChanged` | 信号变化通知 |
| `notifyServiceState` | 服务状态通知 |
| `notifyCellInfo` | 基站信息通知 |

---

## 3. 应用隐藏 Hook 点

### PackageManager
| Hook 目标 | 说明 |
|-----------|------|
| `getInstalledPackages(int)` | 已安装包列表 |
| `getInstalledApplications(int)` | 已安装应用列表 |
| `getPackageInfo(String, int)` | 包信息 |
| `getApplicationInfo(String, int)` | 应用信息 |
| `resolveActivity(Intent, int)` | Intent 解析 |
| `queryIntentActivities(Intent, int)` | 查询 Activity |
| `queryIntentServices(Intent, int)` | 查询 Service |
| `queryIntentReceivers(Intent, int)` | 查询 Receiver |
| `queryContentProviders(String, int, int)` | 查询 Provider |
| `getPackageUid(String, int)` | 包 UID |
| `getPackagesForUid(int)` | UID 对应的包 |
| `checkSignatures(String, String)` | 签名检查 |

### PackageManagerService (system_server)
| Hook 目标 | 说明 |
|-----------|------|
| `filterAppAccess` | 应用访问过滤 |
| `shouldFilterApplication` | 应用过滤判断 |

### 文件系统
| 需要隐藏的路径 | 说明 |
|----------------|------|
| `/data/app/[package]` | APK 安装目录 |
| `/data/data/[package]` | 应用数据目录 |
| `/data/user/0/[package]` | 用户数据 |
| `/proc/[pid]` | 进程目录 |

---

## 4. GPS 定位伪装 Hook 点

### LocationManager
| Hook 目标 | 说明 |
|-----------|------|
| `getLastKnownLocation(String)` | 最后已知位置 |
| `requestLocationUpdates(...)` | 位置更新回调 |
| `requestSingleUpdate(...)` | 单次定位 |
| `getProviders(boolean)` | 可用 Provider |
| `isProviderEnabled(String)` | Provider 是否启用 |

### LocationListener 回调
| Hook 目标 | 说明 |
|-----------|------|
| `onLocationChanged(Location)` | 位置变化回调 |

### GnssStatus (API 24+)
| Hook 目标 | 说明 |
|-----------|------|
| `GnssStatus.Callback.onSatelliteStatusChanged` | 卫星状态 |
| `GnssStatus.getSvCount()` | 卫星数量 |
| `GnssStatus.getAzimuthDegrees(int)` | 方位角 |
| `GnssStatus.getElevationDegrees(int)` | 仰角 |
| `GnssStatus.getCn0DbHz(int)` | 信噪比 |

### 基站定位
| Hook 目标 | 说明 |
|-----------|------|
| `TelephonyManager.getCellLocation()` | 基站位置 |
| `TelephonyManager.getAllCellInfo()` | 所有基站 |
| `TelephonyManager.getNeighboringCellInfo()` | 邻近基站 |

### WiFi 定位
| Hook 目标 | 说明 |
|-----------|------|
| `WifiManager.getScanResults()` | WiFi 扫描结果 |
| `WifiInfo.getBSSID()` | 当前连接 BSSID |
| `WifiInfo.getSSID()` | 当前连接 SSID |

---

## 5. 传感器伪装 Hook 点 (高级)

| Hook 目标 | 说明 |
|-----------|------|
| `SensorManager.registerListener(...)` | 传感器注册 |
| `SensorEventListener.onSensorChanged(SensorEvent)` | 传感器数据回调 |
| 需要伪装的传感器: 加速度计、陀螺仪、磁力计、气压计 | 用于反作弊检测 |

---

## 6. 其他检测对抗 Hook 点

### Root 检测对抗
| 检测方式 | Hook 方案 |
|----------|-----------|
| `Runtime.exec("su")` | 返回失败 |
| 检查 `/system/app/Superuser.apk` | 文件不存在 |
| 检查 `su` 二进制 | 文件不存在 |
| `Build.TAGS` 含 "test-keys" | 返回 "release-keys" |

### Xposed 检测对抗
| 检测方式 | Hook 方案 |
|----------|-----------|
| 检查 `de.robv.android.xposed` 包 | AppHide 隐藏 |
| 检查 `/proc/self/maps` 中的 xposed | 过滤输出 |
| 堆栈检测 | 清理堆栈帧 |
| 异常检测 | Hook Throwable |

### 模拟器检测对抗
| 检测方式 | Hook 方案 |
|----------|-----------|
| 检查 Build 字段 | DeviceMask 覆盖 |
| 检查传感器 | SensorHook 覆盖 |
| 检查电池 | Hook BatteryManager |
| 检查蓝牙 | Hook BluetoothAdapter |
