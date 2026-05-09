package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Locale, timezone, and regional format spoofing configuration.
 */
@Serializable
data class LocaleConfig(
    val timezoneId: String = "Asia/Shanghai",
    val language: String = "zh",
    val country: String = "CN",
    val timeFormat: String = "24",           // "12" or "24"
)
