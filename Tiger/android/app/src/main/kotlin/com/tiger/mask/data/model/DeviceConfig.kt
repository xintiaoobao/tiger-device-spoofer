package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Device hardware identifiers and Build.* field spoofing configuration.
 * Maps to all fields that DeviceMaskHook intercepts.
 */
@Serializable
data class DeviceConfig(
    // Build.* fields
    val brand: String = "",
    val model: String = "",
    val manufacturer: String = "",
    val product: String = "",
    val device: String = "",
    val hardware: String = "",
    val board: String = "",
    val display: String = "",
    val fingerprint: String = "",       // brand/product/device:ver/id/inc:type/tags
    val serial: String = "",
    val host: String = "",
    val buildId: String = "",
    val tags: String = "",
    val type: String = "",
    val time: Long = 0L,
    val bootloader: String = "",
    val radio: String = "",
    val user: String = "",
    val cpuAbi: String = "",
    val cpuAbi2: String = "",
    val supportedAbis: List<String> = emptyList(),
    val supported32BitAbis: List<String> = emptyList(),
    val supported64BitAbis: List<String> = emptyList(),

    // Build.VERSION fields
    val sdkInt: Int = 0,
    val versionRelease: String = "",
    val securityPatch: String = "",
    val versionIncremental: String = "",
    val codename: String = "",
    val baseOs: String = "",

    // Unique identifiers
    val androidId: String = "",         // 16-char hex
    val imei: String = "",              // 15-digit Luhn-valid
    val imei2: String = "",
    val meid: String = "",
    val macWifi: String = "",           // XX:XX:XX:XX:XX:XX
    val macBluetooth: String = "",
    val macEth: String = "",
    val widevineId: String = "",        // Base64 encoded
    val gsfId: String = "",
)
