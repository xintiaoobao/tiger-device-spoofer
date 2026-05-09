package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for exported hook trace entries.
 * Records each hook invocation for debugging and analysis.
 */
@Entity(
    tableName = "hook_traces_export",
    indices = [
        Index(value = ["session_id"]),
        Index(value = ["timestamp"])
    ]
)
data class HookTraceEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,

    @ColumnInfo(name = "session_id")
    val sessionId: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long,

    @ColumnInfo(name = "target_pkg")
    val targetPkg: String,

    @ColumnInfo(name = "target_class")
    val targetClass: String,

    @ColumnInfo(name = "target_method")
    val targetMethod: String,

    @ColumnInfo(name = "caller_class")
    val callerClass: String,

    @ColumnInfo(name = "params_json")
    val paramsJson: String? = null,

    @ColumnInfo(name = "return_json")
    val returnJson: String? = null,

    @ColumnInfo(name = "flags")
    val flags: Int = 0
)
