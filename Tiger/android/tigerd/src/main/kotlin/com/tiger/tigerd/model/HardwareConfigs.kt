package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Memory spoofing configuration.
 */
@Serializable
data class MemoryConfig(
    val totalRamMb: Int = 8192,
    val availableRamMb: Int = 4096,
)

/**
 * Storage spoofing configuration.
 */
@Serializable
data class StorageConfig(
    val totalStorageGb: Int = 128,
    val freeStorageGb: Int = 64,
)

/**
 * Camera hardware spoofing configuration.
 */
@Serializable
data class CameraConfig(
    val cameraCount: Int = 3,
    val mainSensorSize: String = "1/1.56\"",
    val mainFocalLength: Float = 24f,
    val mainMaxResolution: String = "4000x3000",
)

/**
 * Bluetooth hardware spoofing configuration.
 */
@Serializable
data class BluetoothConfig(
    val adapterName: String = "",
    val adapterAddress: String = "",
    val bondedDevices: List<String> = emptyList(),
    val isEnabled: Boolean = true,
)

/**
 * Locale and timezone spoofing configuration.
 */
@Serializable
data class LocaleConfig(
    val language: String = "zh",
    val country: String = "CN",
    val timezone: String = "Asia/Shanghai",
)

/**
 * Sensor hardware spoofing configuration.
 */
@Serializable
data class SensorConfig(
    val accelerometerVendor: String = "",
    val gyroscopeVendor: String = "",
    val magnetometerVendor: String = "",
    val barometerPresent: Boolean = true,
)

/**
 * HoneyPot (AAID, OAID, install referrer) configuration.
 */
@Serializable
data class HoneyPotConfig(
    val aaid: String = "",
    val oaid: String = "",
    val installReferrer: String = "",
)

/**
 * Play Integrity and attestation bypass configuration.
 */
@Serializable
data class IntegrityConfig(
    val pifEnabled: Boolean = true,
    val widevineLevel: String = "L1",
    val verifiedBootState: String = "green",
)

