package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Advertising ID and attribution tracker spoofing configuration.
 * "Honey pot" values fed to tracking SDKs.
 */
@Serializable
data class HoneyPotConfig(
    val aaid: String = "",                  // Google Advertising ID
    val oaid: String = "",                  // Huawei OAID
    val vaid: String = "",                  // Vivo VAID
    val tifa: String = "",                  // Samsung TIFA
    val fbReferrer: String = "",
    val installReferrerJson: String = "",
    val adjustId: String = "",
    val appsflyerId: String = "",
    val branchId: String = "",
    val kochavaId: String = "",
)
