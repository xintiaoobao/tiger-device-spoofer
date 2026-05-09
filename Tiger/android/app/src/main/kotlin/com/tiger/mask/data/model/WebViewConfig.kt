package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * WebView deep fingerprint defense configuration.
 * Covers Canvas, WebGL, Audio, Font, and UA spoofing.
 */
@Serializable
data class WebViewConfig(
    val userAgent: String = "",
    val secChUa: String = "",
    val platform: String = "",
    val hardwareConcurrency: Int = 8,
    val deviceMemory: Float = 8f,
    val languages: List<String> = listOf("zh-CN", "en-US"),
    val gpuVendor: String = "",
    val gpuRenderer: String = "",
    val glVersion: String = "",
    val glExtensions: List<String> = emptyList(),
    val fontList: List<String> = emptyList(),
    val canvasNoiseSeed: String = "",       // Base64 encoded 32 bytes
    val audioNoiseSeed: String = "",        // Base64 encoded 32 bytes
    val webglNoiseSeed: String = "",        // Base64 encoded 32 bytes
)
