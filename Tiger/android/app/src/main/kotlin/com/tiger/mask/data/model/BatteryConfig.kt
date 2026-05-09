package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Battery information spoofing configuration.
 */
@Serializable
data class BatteryConfig(
    val capacityPercent: Int = 75,
    val status: Int = 3,                    // BATTERY_STATUS_DISCHARGING=3
    val temperatureTenths: Int = 280,       // 28.0°C in tenths
    val voltageMv: Int = 4200,
    val technology: String = "Li-ion",
    val health: Int = 2,                    // BATTERY_HEALTH_GOOD=2
    val designCapacityMah: Int = 5000,
    val chargeCycles: Int = 150,
)
