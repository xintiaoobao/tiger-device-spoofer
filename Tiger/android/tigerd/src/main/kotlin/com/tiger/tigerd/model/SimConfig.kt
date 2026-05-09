package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * SIM card and carrier spoofing configuration.
 * Supports dual-SIM with independent values per slot.
 */
@Serializable
data class SimConfig(
    val slot: Int = 0,
    val operatorCode: String = "",       // MCC+MNC (e.g., "46000")
    val operatorName: String = "",       // Carrier display name
    val countryIso: String = "",         // ISO country code (e.g., "cn")
    val simSerial: String = "",          // ICCID
    val subscriberId: String = "",       // IMSI
    val line1Number: String = "",        // Phone number
    val networkType: Int = 13,           // TelephonyManager.NETWORK_TYPE_LTE
    val dataNetworkType: Int = 13,
    val voiceNetworkType: Int = 13,
    val phoneType: Int = 1,             // GSM
    val simState: Int = 5,              // SIM_STATE_READY
    val groupIdLevel1: String = "",
    val eid: String = "",               // eSIM EID
    val esimProfileJson: String = "",   // eSIM profile data
)

/**
 * 5G NR specific parameters for advanced network spoofing.
 */
@Serializable
data class FiveGConfig(
    val nrBand: Int = 0,
    val ssbIndex: Int = 0,
    val gnbId: Long = 0L,
    val rsrpSs: Int = -80,
    val rsrqSs: Int = -10,
    val sinrSs: Int = 20,
)
