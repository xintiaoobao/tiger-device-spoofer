package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Top-level profile containing all spoofing configuration.
 * A named, self-contained identity that can be activated, exported, or synced.
 */
@Serializable
data class TigerProfile(
    val id: String,
    val name: String,
    val version: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val isActive: Boolean = false,
    val encryptionMode: EncryptionMode = EncryptionMode.AES256GCM,
    val device: DeviceConfig = DeviceConfig(),
    val display: DisplayConfig = DisplayConfig(),
    val sim: List<SimConfig> = emptyList(),
    val fiveG: FiveGConfig? = null,
    val location: LocationConfig = LocationConfig(),
    val appHide: AppHideConfig = AppHideConfig(),
    val webview: WebViewConfig = WebViewConfig(),
    val battery: BatteryConfig = BatteryConfig(),
    val cpu: CpuConfig = CpuConfig(),
    val memory: MemoryConfig = MemoryConfig(),
    val storage: StorageConfig = StorageConfig(),
    val camera: CameraConfig = CameraConfig(),
    val bluetooth: BluetoothConfig = BluetoothConfig(),
    val locale: LocaleConfig = LocaleConfig(),
    val sensor: SensorConfig = SensorConfig(),
    val perAppRules: List<PerAppRule> = emptyList(),
    val honeyPot: HoneyPotConfig = HoneyPotConfig(),
    val integrity: IntegrityConfig? = null,
)

@Serializable
enum class EncryptionMode {
    AES256GCM,
    SM4GCM,
}
