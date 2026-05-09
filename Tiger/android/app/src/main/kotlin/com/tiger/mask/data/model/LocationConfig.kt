package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * GPS / NMEA / Cell / WiFi location spoofing configuration.
 * All four location sources are kept consistent within 50m.
 */
@Serializable
data class LocationConfig(
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitude: Double = 0.0,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val accuracy: Float = 10f,
    val verticalAccuracy: Float = 5f,
    val satelliteCount: Int = 12,
    val cellInfoJson: String = "",          // CellIdentity + CellSignalStrength JSON
    val wifiScanJson: String = "",          // BSSID/RSSI/SSID list JSON
    val joystickEnabled: Boolean = false,
    val gpxRouteId: String = "",
    val routeSpeedMultiplier: Float = 1.0f,
)
