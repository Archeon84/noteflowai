package com.noteflowai.app.data.memory.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Int8-quantized embedding vector stored inside the SQLCipher-encrypted MemoryDatabase.
 *
 * Replaces monolithic encrypted JSON vector files (`embeddings.json` / `segment_embeddings.json`)
 * with ~4x smaller binary BLOB storage and indexed per-source updates/deletes/renames.
 */
@Entity(
    tableName = "vector_embeddings",
    indices = [
        Index(value = ["ownerType", "fingerprint"]),
        Index(value = ["ownerType", "sourceId"]),
        Index(value = ["ownerType", "ownerId"])
    ]
)
data class VectorEmbeddingEntity(
    @PrimaryKey val id: String,
    val ownerType: String,
    val ownerId: String,
    val sourceId: String,
    val chunkIndex: Int,
    val lastModifiedEpoch: Long,
    val fingerprint: String,
    val dimensions: Int,
    val scale: Float,
    val norm: Float,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB)
    val quantizedVector: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VectorEmbeddingEntity) return false
        return id == other.id &&
            ownerType == other.ownerType &&
            ownerId == other.ownerId &&
            sourceId == other.sourceId &&
            chunkIndex == other.chunkIndex &&
            lastModifiedEpoch == other.lastModifiedEpoch &&
            fingerprint == other.fingerprint &&
            dimensions == other.dimensions &&
            scale == other.scale &&
            norm == other.norm &&
            quantizedVector.contentEquals(other.quantizedVector)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + ownerType.hashCode()
        result = 31 * result + ownerId.hashCode()
        result = 31 * result + sourceId.hashCode()
        result = 31 * result + chunkIndex
        result = 31 * result + lastModifiedEpoch.hashCode()
        result = 31 * result + fingerprint.hashCode()
        result = 31 * result + dimensions
        result = 31 * result + scale.hashCode()
        result = 31 * result + norm.hashCode()
        result = 31 * result + quantizedVector.contentHashCode()
        return result
    }
}
