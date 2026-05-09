package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Play Integrity / SafetyNet / Widevine bypass configuration.
 */
@Serializable
data class IntegrityConfig(
    val pifJson: String = "",               // Play Integrity Fix config JSON
    val widevineLevel: Int = 1,             // 1|2|3
    val verifiedBootState: String = "green", // green|yellow|orange
    val verityMode: String = "enforcing",
    val flashLocked: Boolean = true,
)
