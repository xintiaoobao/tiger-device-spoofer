package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Room entity for installed WASM plugins.
 * Stores plugin metadata, manifest, and signature for verification.
 */
@Entity(tableName = "plugins")
data class PluginEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "name")
    val name: String,

    @ColumnInfo(name = "version")
    val version: String,

    @ColumnInfo(name = "author")
    val author: String,

    @ColumnInfo(name = "wasm_path")
    val wasmPath: String,

    @ColumnInfo(name = "manifest_json")
    val manifestJson: String,

    @ColumnInfo(name = "signature")
    val signature: String,

    @ColumnInfo(name = "installed_at")
    val installedAt: Long,

    @ColumnInfo(name = "enabled")
    val enabled: Boolean = true
)
