package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Memory information spoofing configuration.
 */
@Serializable
data class MemoryConfig(
    val totalRamBytes: Long = 8L * 1024 * 1024 * 1024,      // 8 GB default
    val availableRamBytes: Long = 4L * 1024 * 1024 * 1024,   // 4 GB default
)
