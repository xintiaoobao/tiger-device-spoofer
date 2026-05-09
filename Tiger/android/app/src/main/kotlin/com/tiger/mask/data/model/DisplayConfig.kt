package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Display and screen spoofing configuration.
 * Covers resolution, density, and refresh rate.
 */
@Serializable
data class DisplayConfig(
    val widthPixels: Int = 0,
    val heightPixels: Int = 0,
    val density: Float = 0f,
    val densityDpi: Int = 0,
    val scaledDensity: Float = 0f,
    val xdpi: Float = 0f,
    val ydpi: Float = 0f,
    val refreshRate: Int = 60,              // 60|90|120|144
    val supportedRefreshRates: List<Int> = listOf(60),
    val physicalOverride: Boolean = false,   // Use wm commands via tigerd
)
