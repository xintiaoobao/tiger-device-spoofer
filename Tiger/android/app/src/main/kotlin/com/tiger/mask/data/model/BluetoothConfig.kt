package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Bluetooth hardware spoofing configuration.
 */
@Serializable
data class BluetoothConfig(
    val btName: String = "",
    val btAddress: String = "",             // XX:XX:XX:XX:XX:XX
    val btEnabled: Boolean = true,
    val bondedDevicesJson: String = "[]",   // Array of bonded device entries
)
