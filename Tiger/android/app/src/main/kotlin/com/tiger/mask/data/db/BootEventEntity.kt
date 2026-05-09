package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for boot and system event logs.
 * Records BootGuard events in a ring-buffer style (capped at 1000 entries).
 */
@Entity(
    tableName = "boot_events",
    indices = [Index(value = ["timestamp"])]
)
data class BootEventEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long,

    @ColumnInfo(name = "event_type")
    val eventType: String,

    @ColumnInfo(name = "details")
    val details: String? = null,

    @ColumnInfo(name = "result")
    val result: String? = null
)
