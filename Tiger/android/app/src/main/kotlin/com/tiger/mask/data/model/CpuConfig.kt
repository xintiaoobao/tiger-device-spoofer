package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * CPU information spoofing configuration.
 */
@Serializable
data class CpuConfig(
    val cpuModel: String = "",
    val coreCount: Int = 8,
    val frequenciesMhz: List<Int> = emptyList(),
    val architecture: String = "arm64-v8a",
)
