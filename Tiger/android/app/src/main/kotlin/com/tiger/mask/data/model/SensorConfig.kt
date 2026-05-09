package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Sensor fingerprint spoofing configuration.
 * Stores sensor list and noise parameters for natural perturbation.
 */
@Serializable
data class SensorConfig(
    val sensorsJson: String = "[]",         // vendor/name/resolution/max_range per sensor type
    val noiseSeed: String = "",             // Base64 encoded 32 bytes for natural perturbation
)
