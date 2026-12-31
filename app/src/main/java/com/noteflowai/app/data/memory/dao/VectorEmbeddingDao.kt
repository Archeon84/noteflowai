package com.noteflowai.app.data.memory.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.noteflowai.app.data.memory.model.VectorEmbeddingEntity

@Dao
interface VectorEmbeddingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<VectorEmbeddingEntity>)

    @Query("SELECT * FROM vector_embeddings WHERE ownerType = :ownerType")
    suspend fun getByType(ownerType: String): List<VectorEmbeddingEntity>

    @Query("SELECT * FROM vector_embeddings WHERE ownerType = :ownerType AND fingerprint = :fingerprint")
    suspend fun getByTypeAndFingerprint(ownerType: String, fingerprint: String): List<VectorEmbeddingEntity>

    @Query("DELETE FROM vector_embeddings WHERE ownerType = :ownerType AND sourceId = :sourceId")
    suspend fun deleteByTypeAndSource(ownerType: String, sourceId: String)

    @Query("DELETE FROM vector_embeddings WHERE sourceId = :sourceId")
    suspend fun deleteBySourceId(sourceId: String)

    @Query("UPDATE vector_embeddings SET sourceId = :newSourceId, ownerId = CASE WHEN ownerType = 'NOTE' THEN :newSourceId ELSE ownerId END WHERE sourceId = :oldSourceId")
    suspend fun renameSource(oldSourceId: String, newSourceId: String)

    @Query("DELETE FROM vector_embeddings WHERE ownerType = :ownerType")
    suspend fun deleteByType(ownerType: String)

    @Query("DELETE FROM vector_embeddings")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM vector_embeddings WHERE ownerType = :ownerType")
    suspend fun countByType(ownerType: String): Int
}
