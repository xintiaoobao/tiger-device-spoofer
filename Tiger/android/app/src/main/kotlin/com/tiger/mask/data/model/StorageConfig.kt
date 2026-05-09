package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Storage information spoofing configuration.
 */
@Serializable
data class StorageConfig(
    val totalInternalBytes: Long = 128L * 1024 * 1024 * 1024,   // 128 GB
    val freeInternalBytes: Long = 64L * 1024 * 1024 * 1024,     // 64 GB
    val totalExternalBytes: Long = 0L,
    val freeExternalBytes: Long = 0L,
)
