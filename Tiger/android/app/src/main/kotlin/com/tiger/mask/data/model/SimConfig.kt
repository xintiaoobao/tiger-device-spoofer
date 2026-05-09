package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * SIM card, carrier, and eSIM spoofing configuration.
 * Supports dual-SIM with independent values per slot.
 */
@Serializable
data class SimConfig(
    val slot: Int = 0,                      // 0 or 1
    val operatorCode: String = "",          // MCC+MNC (e.g., "46001")
    val operatorName: String = "",
    val countryIso: String = "",
    val simSerial: String = "",             // ICCID
    val subscriberId: String = "",          // IMSI
    val line1Number: String = "",           // Phone number
    val networkType: Int = 0,              // TelephonyManager.NETWORK_TYPE_*
    val dataNetworkType: Int = 0,
    val voiceNetworkType: Int = 0,
    val phoneType: Int = 0,                // GSM=1, CDMA=2
    val simState: Int = 0,                 // SIM_STATE_READY=5
    val groupIdLevel1: String = "",
    val eid: String = "",                   // eSIM EID
    val esimProfileJson: String = "",       // eSIM profile list as JSON
    val signalStrengthDbm: Int = -70,       // Signal strength in dBm
)
