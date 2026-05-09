package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Room entity for schedule/automation rules.
 * Supports cron-like triggers and event-based triggers.
 */
@Entity(tableName = "schedule_rules")
data class ScheduleRuleEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "name")
    val name: String,

    @ColumnInfo(name = "trigger_type")
    val triggerType: String,

    @ColumnInfo(name = "trigger_config")
    val triggerConfig: String,

    @ColumnInfo(name = "action_type")
    val actionType: String,

    @ColumnInfo(name = "action_config")
    val actionConfig: String,

    @ColumnInfo(name = "enabled")
    val enabled: Boolean = true,

    @ColumnInfo(name = "last_fired_at")
    val lastFiredAt: Long? = null,

    @ColumnInfo(name = "last_result")
    val lastResult: String? = null
)
