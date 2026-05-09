package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Root profile entity representing a complete device spoofing configuration.
 * Contains all sub-configurations for device, SIM, location, display, etc.
 */
@Serializable
data class TigerProfile(
    val id: String,                          // UUID v4
    val name: String,                        // Unique display name
    val version: Int = 1,                    // Schema version
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val isActive: Boolean = false,
    val encryptionMode: EncryptionMode = EncryptionMode.AES256GCM,
    val device: DeviceConfig = DeviceConfig(),
    val display: DisplayConfig = DisplayConfig(),
    val simSlots: List<SimConfig> = emptyList(),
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
    SM4GCM
}
