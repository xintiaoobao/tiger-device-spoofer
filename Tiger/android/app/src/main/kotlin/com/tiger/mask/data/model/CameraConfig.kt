package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Camera hardware spoofing configuration.
 * Stores camera list as JSON for flexibility across device models.
 */
@Serializable
data class CameraConfig(
    val camerasJson: String = "[]",         // id/facing/sensor_size/focal_length/aperture/max_resolution
)
