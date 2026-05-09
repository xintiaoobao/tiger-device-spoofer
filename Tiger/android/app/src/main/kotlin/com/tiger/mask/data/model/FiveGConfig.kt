package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * 5G NR specific network parameters for advanced carrier spoofing.
 */
@Serializable
data class FiveGConfig(
    val nrBand: Int = 0,
    val ssbIndex: Int = 0,
    val gnbId: Long = 0L,
    val rsrpSs: Int = -80,                 // Reference Signal Received Power
    val rsrqSs: Int = -10,                 // Reference Signal Received Quality
    val sinrSs: Int = 20,                  // Signal-to-Interference-plus-Noise Ratio
)
