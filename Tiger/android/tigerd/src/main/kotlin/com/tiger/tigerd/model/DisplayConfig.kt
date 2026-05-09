package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Display and screen spoofing configuration.
 * Covers resolution, density, and refresh rate.
 */
@Serializable
data class DisplayConfig(
    val widthPixels: Int = 1080,
    val heightPixels: Int = 2400,
    val density: Float = 2.75f,
    val densityDpi: Int = 440,
    val scaledDensity: Float = 2.75f,
    val xdpi: Float = 440f,
    val ydpi: Float = 440f,
    val refreshRate: Int = 120,
    val supportedRefreshRates: List<Int> = listOf(60, 120),
    val physicalOverride: Boolean = false,
)
