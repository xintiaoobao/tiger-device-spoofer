package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Configuration for hiding apps from detection.
 */
@Serializable
data class AppHideConfig(
    val hiddenPackages: List<String> = emptyList(),
    val hideRoot: Boolean = true,
    val hideXposed: Boolean = true,
    val hideFrida: Boolean = true,
)

/**
 * WebView fingerprint defense configuration.
 */
@Serializable
data class WebViewConfig(
    val userAgent: String = "",
    val platform: String = "",
    val hardwareConcurrency: Int = 8,
    val deviceMemory: Float = 8f,
    val languages: List<String> = listOf("zh-CN", "en-US"),
    val gpuVendor: String = "",
    val gpuRenderer: String = "",
    val canvasNoiseSeed: String = "",
    val audioNoiseSeed: String = "",
)

/**
 * Battery spoofing configuration.
 */
@Serializable
data class BatteryConfig(
    val capacityPercent: Int = 75,
    val status: Int = 3,
    val temperatureTenths: Int = 280,
    val voltageMv: Int = 4100,
    val technology: String = "Li-ion",
    val health: Int = 2,
)

/**
 * CPU spoofing configuration.
 */
@Serializable
data class CpuConfig(
    val cpuModel: String = "",
    val coreCount: Int = 8,
    val maxFreqMhz: Int = 2800,
    val architecture: String = "aarch64",
)

