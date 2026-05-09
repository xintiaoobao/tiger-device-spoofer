package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Device hardware identifiers and Build.* field spoofing configuration.
 * Covers all fields that uniquely identify a physical device.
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
    val fingerprint: String = "",
    val serial: String = "",
    val host: String = "",
    val buildId: String = "",
    val tags: String = "release-keys",
    val type: String = "user",
    val time: Long = 0L,
    val bootloader: String = "",
    val radio: String = "",
    val user: String = "",
    val cpuAbi: String = "arm64-v8a",
    val cpuAbi2: String = "",
    val supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
    val supported32BitAbis: List<String> = listOf("armeabi-v7a", "armeabi"),
    val supported64BitAbis: List<String> = listOf("arm64-v8a"),

    // Build.VERSION fields
    val sdkInt: Int = 34,
    val versionRelease: String = "14",
    val securityPatch: String = "",
    val versionIncremental: String = "",
    val codename: String = "REL",
    val baseOs: String = "",

    // Unique identifiers
    val androidId: String = "",
    val imei: String = "",
    val imei2: String = "",
    val meid: String = "",
    val macWifi: String = "",
    val macBluetooth: String = "",
    val macEth: String = "",
    val widevineId: String = "",
    val gsfId: String = "",
)
