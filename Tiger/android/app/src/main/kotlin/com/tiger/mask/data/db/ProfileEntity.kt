package com.tiger.mask.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for storing encrypted device profiles.
 * The actual profile configuration is stored as an encrypted blob;
 * metadata fields are stored in plaintext for querying.
 */
@Entity(
    tableName = "profiles",
    indices = [
        Index(value = ["name"], unique = true),
        Index(value = ["is_active"])
    ]
)
data class ProfileEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "name")
    val name: String,

    @ColumnInfo(name = "encrypted_blob", typeAffinity = ColumnInfo.BLOB)
    val encryptedBlob: ByteArray,

    @ColumnInfo(name = "hmac", typeAffinity = ColumnInfo.BLOB)
    val hmac: ByteArray,

    @ColumnInfo(name = "created_at")
    val createdAt: Long,

    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,

    @ColumnInfo(name = "schema_version")
    val schemaVersion: Int = 1,

    @ColumnInfo(name = "is_active")
    val isActive: Boolean = false,

    @ColumnInfo(name = "natural_score")
    val naturalScore: Float = 0f,

    @ColumnInfo(name = "source_model")
    val sourceModel: String? = null,

    @ColumnInfo(name = "vector_clock")
    val vectorClock: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProfileEntity) return false
        return id == other.id &&
            name == other.name &&
            encryptedBlob.contentEquals(other.encryptedBlob) &&
            hmac.contentEquals(other.hmac) &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt &&
            schemaVersion == other.schemaVersion &&
            isActive == other.isActive &&
            naturalScore == other.naturalScore &&
            sourceModel == other.sourceModel &&
            vectorClock == other.vectorClock
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + encryptedBlob.contentHashCode()
        result = 31 * result + hmac.contentHashCode()
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        result = 31 * result + schemaVersion
        result = 31 * result + isActive.hashCode()
        result = 31 * result + naturalScore.hashCode()
        result = 31 * result + (sourceModel?.hashCode() ?: 0)
        result = 31 * result + (vectorClock?.hashCode() ?: 0)
        return result
    }
}
