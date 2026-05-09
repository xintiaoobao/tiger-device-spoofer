package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Application hiding configuration.
 * Controls which packages are hidden from target apps.
 */
@Serializable
data class AppHideConfig(
    val hiddenPackages: List<String> = emptyList(),
    val hideTigerSelf: Boolean = true,
    val hideLsposed: Boolean = true,
    val hideMagisk: Boolean = true,
    val hideKernelsu: Boolean = true,
    val hideApatch: Boolean = true,
)
