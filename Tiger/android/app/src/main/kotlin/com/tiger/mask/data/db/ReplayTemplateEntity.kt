package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for network traffic replay templates.
 * Stores recorded HTTP request/response patterns for behavioral defense.
 *
 * Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
 */
@Entity(
    tableName = "replay_templates",
    indices = [
        Index(value = ["target_pkg"]),
        Index(value = ["enabled"]),
        Index(value = ["url_pattern", "method"])
    ]
)
data class ReplayTemplateEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "target_pkg")
    val targetPkg: String,

    @ColumnInfo(name = "url_pattern")
    val urlPattern: String,

    @ColumnInfo(name = "method")
    val method: String,

    @ColumnInfo(name = "request_headers_template")
    val requestHeadersTemplate: String? = null,

    @ColumnInfo(name = "request_body_template")
    val requestBodyTemplate: String? = null,

    @ColumnInfo(name = "response_status")
    val responseStatus: Int = 200,

    @ColumnInfo(name = "response_headers_template")
    val responseHeadersTemplate: String? = null,

    @ColumnInfo(name = "response_body_template")
    val responseBodyTemplate: String? = null,

    @ColumnInfo(name = "recorded_at")
    val recordedAt: Long,

    @ColumnInfo(name = "enabled")
    val enabled: Boolean = true,

    @ColumnInfo(name = "latency_ms")
    val latencyMs: Int = 0,

    @ColumnInfo(name = "content_type")
    val contentType: String? = null,

    @ColumnInfo(name = "notes")
    val notes: String? = null
)
