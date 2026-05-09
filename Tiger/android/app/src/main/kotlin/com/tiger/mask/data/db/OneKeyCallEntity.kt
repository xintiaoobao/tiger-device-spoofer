package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for OneKey external API call logs.
 * Records all calls made through the OneKeyProvider ContentProvider.
 */
@Entity(
    tableName = "onekey_calls",
    indices = [Index(value = ["timestamp"])]
)
data class OneKeyCallEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long,

    @ColumnInfo(name = "caller_uid")
    val callerUid: Int,

    @ColumnInfo(name = "method")
    val method: String,

    @ColumnInfo(name = "args")
    val args: String? = null,

    @ColumnInfo(name = "result")
    val result: String? = null,

    @ColumnInfo(name = "duration_ms")
    val durationMs: Long = 0
)
