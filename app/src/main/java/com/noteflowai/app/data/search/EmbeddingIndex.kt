package com.noteflowai.app.data.search

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.memory.db.MemoryDatabase
import com.noteflowai.app.data.memory.model.VectorEmbeddingEntity
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Stores per-note embedding vectors and provides cosine-similarity search.
 *
 * Embeddings are persisted to [Context.filesDir]/search_index/embeddings.json
 * so cold starts only re-embed notes that changed since last persist.
 *
 * Falls back to empty results when no embeddings are available (offline + no on-device model).
 */
class EmbeddingIndex {

    companion object {
        private const val TAG = "EmbeddingIndex"
        private const val DIR_NAME = "search_index"
        private const val FILE_NAME = "embeddings.json"
        // Relevance floor for cosine search, shared by note-level retrieval,
        // segment retrieval, and AutoLinker semantic linking. Raised back from
        // 0.20 to 0.25 to cut false-semantic edges in the knowledge graph: low
        // cosine matches (near-orthogonal vectors) were producing noisy links
        // between unrelated notes. The higher floor is the value originally
        // calibrated for the on-device embedding model and keeps only clearly
        // related matches.
        const val MIN_COSINE_SIMILARITY = 0.25f

        // Bump this when the embedding model or chunking strategy changes.
        const val MODEL_FINGERPRINT = "paraphrase-multilingual-MiniLM-L12-v2-qint8-v2"

        /** Fingerprint for vectors produced by a remote provider. Distinct per
         *  provider+model, so switching remote models invalidates persisted
         *  vectors (they live in a different vector space). */
        fun remoteFingerprint(provider: String, model: String?): String =
            "remote-${provider.lowercase(java.util.Locale.ROOT)}-${(model ?: "default").lowercase(java.util.Locale.ROOT)}"
    }

    /** Disk format header so a model change invalidates stale vectors. */
    private data class PersistedIndex(
        val fingerprint: String,
        val entries: Collection<EmbeddingEntry>
    )

    /** Serializable embedding entry (optional [chunkVectors] supports multi-chunk notes). */
    data class EmbeddingEntry(
        val fileName: String,
        val lastModifiedEpoch: Long,
        val vector: FloatArray,
        val dimensions: Int,
        val chunkVectors: List<FloatArray>? = null
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EmbeddingEntry) return false
            return fileName == other.fileName
        }
        override fun hashCode(): Int = fileName.hashCode()
    }

    /** Search result from embedding-based retrieval. */
    data class EmbeddingSearchResult(
        val fileName: String,
        val score: Float,       // cosine similarity [0, 1]
        val excerpt: String = ""
    )

    private data class QuantizedEntry(
        val fileName: String,
        val lastModifiedEpoch: Long,
        val primary: Int8VectorCodec.QuantizedVector,
        val chunks: List<Int8VectorCodec.QuantizedVector>? = null
    )

    private val gson: Gson = GsonBuilder().create()

    private val writeLock = Any()

    private val entries: ConcurrentHashMap<String, QuantizedEntry> = ConcurrentHashMap()

    @Volatile
    private var dimensions: Int = 0

    /**
     * Fingerprint of the backend that produced the loaded vectors (on-device
     * model id or remote provider+model). Null when empty/unknown. One index
     * holds exactly one vector space — mixing dimensions bricks search.
     */
    @Volatile
    private var activeFingerprint: String? = null

    // ── Persistence ───────────────────────────────────────────

    /**
     * Load persisted embeddings from disk.
     *
     * Accepts any known fingerprint (on-device model or any remote
     * provider+model) and records it as [activeFingerprint]; the caller
     * compares that against the current backend and clears on a switch.
     * Unknown/legacy formats are treated as stale (cleared, returns false).
     */
    fun loadFromDisk(context: Context): Boolean {
        // 1. Prefer Int8 BLOB vectors stored inside SQLCipher MemoryDatabase.
        val loadedFromDb = try {
            val rows = runBlocking {
                MemoryDatabase.getInstance(context).vectorEmbeddingDao().getByType("NOTE")
            }
            if (rows.isNotEmpty()) {
                val fp = rows.first().fingerprint
                if (!isKnownFingerprint(fp)) {
                    clear()
                    false
                } else {
                    val grouped = rows.filter { it.fingerprint == fp }.groupBy { it.ownerId }
                    synchronized(writeLock) {
                        entries.clear()
                        for ((fileName, noteRows) in grouped) {
                            val meanRow = noteRows.firstOrNull { it.chunkIndex == -1 } ?: noteRows.first()
                            val primary = Int8VectorCodec.QuantizedVector(
                                bytes = meanRow.quantizedVector,
                                scale = meanRow.scale,
                                norm = meanRow.norm,
                                dimensions = meanRow.dimensions
                            )
                            val chunkRows = noteRows
                                .filter { it.chunkIndex >= 0 }
                                .sortedBy { it.chunkIndex }
                                .map { r ->
                                    Int8VectorCodec.QuantizedVector(
                                        bytes = r.quantizedVector,
                                        scale = r.scale,
                                        norm = r.norm,
                                        dimensions = r.dimensions
                                    )
                                }
                            entries[fileName] = QuantizedEntry(
                                fileName = fileName,
                                lastModifiedEpoch = meanRow.lastModifiedEpoch,
                                primary = primary,
                                chunks = chunkRows.ifEmpty { null }
                            )
                        }
                        dimensions = entries.values.firstOrNull()?.primary?.dimensions ?: 0
                        activeFingerprint = fp
                    }
                    Log.i(TAG, "Loaded ${entries.size} Int8 embeddings from SQLCipher (${dimensions}d, $fp)")
                    true
                }
            } else {
                false
            }
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "SQLCipher vector load failed, trying legacy JSON: ${e.message}")
            false
        }
        if (loadedFromDb) return true

        // 2. Fallback / one-time migration from encrypted embeddings.json.
        val file = getFile(context)
        if (!file.exists()) return false

        return try {
            val raw = com.noteflowai.app.security.EncryptedFileStore.readText(file)
            val wrapped = gson.fromJson(raw, PersistedIndex::class.java)
            if (wrapped == null || !isKnownFingerprint(wrapped.fingerprint)) {
                Log.i(TAG, "Stale embeddings (unknown fingerprint) — will re-embed")
                clear()
                return false
            }
            synchronized(writeLock) {
                entries.clear()
                for (entry in wrapped.entries) {
                    val primary = Int8VectorCodec.quantize(entry.vector)
                    val chunks = entry.chunkVectors?.map { Int8VectorCodec.quantize(it) }
                    entries[entry.fileName] = QuantizedEntry(
                        fileName = entry.fileName,
                        lastModifiedEpoch = entry.lastModifiedEpoch,
                        primary = primary,
                        chunks = chunks
                    )
                }
                dimensions = entries.values.firstOrNull()?.primary?.dimensions ?: 0
                activeFingerprint = wrapped.fingerprint
            }
            // Best-effort migrate into SQLCipher vector_embeddings table.
            persistToSqlCipher(context, wrapped.fingerprint)
            Log.i(TAG, "Loaded ${entries.size} embeddings from disk (${dimensions}d, ${wrapped.fingerprint})")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load embeddings: ${e.message}")
            false
        }
    }

    private fun isKnownFingerprint(fingerprint: String): Boolean {
        if (fingerprint == MODEL_FINGERPRINT) return true
        // remote-<provider>-<model>, per remoteFingerprint().
        return fingerprint.startsWith("remote-")
    }

    private fun persistToSqlCipher(context: Context, fingerprint: String): Boolean {
        val snapshot = synchronized(writeLock) { entries.values.toList() }
        val rows = buildList {
            for (e in snapshot) {
                add(
                    VectorEmbeddingEntity(
                        id = "NOTE:${e.fileName}:-1",
                        ownerType = "NOTE",
                        ownerId = e.fileName,
                        sourceId = e.fileName,
                        chunkIndex = -1,
                        lastModifiedEpoch = e.lastModifiedEpoch,
                        fingerprint = fingerprint,
                        dimensions = e.primary.dimensions,
                        scale = e.primary.scale,
                        norm = e.primary.norm,
                        quantizedVector = e.primary.bytes
                    )
                )
                e.chunks?.forEachIndexed { idx, chunk ->
                    add(
                        VectorEmbeddingEntity(
                            id = "NOTE:${e.fileName}:$idx",
                            ownerType = "NOTE",
                            ownerId = e.fileName,
                            sourceId = e.fileName,
                            chunkIndex = idx,
                            lastModifiedEpoch = e.lastModifiedEpoch,
                            fingerprint = fingerprint,
                            dimensions = chunk.dimensions,
                            scale = chunk.scale,
                            norm = chunk.norm,
                            quantizedVector = chunk.bytes
                        )
                    )
                }
            }
        }
        return try {
            runBlocking {
                val dao = MemoryDatabase.getInstance(context).vectorEmbeddingDao()
                dao.deleteByType("NOTE")
                if (rows.isNotEmpty()) dao.upsertAll(rows)
            }
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (e: Exception) {
            Log.w(TAG, "SQLCipher vector persist failed: ${e.message}")
            false
        }
    }

    /**
     * Persist current embeddings to SQLCipher Int8 BLOB table (primary) or encrypted JSON
     * fallback (Robolectric/JVM environments without libsqlcipher.so).
     */
    fun persistToDisk(context: Context, fingerprint: String = MODEL_FINGERPRINT) {
        val savedToDb = persistToSqlCipher(context, fingerprint)
        if (savedToDb) {
            synchronized(writeLock) { activeFingerprint = fingerprint }
            Log.i(TAG, "Persisted ${entries.size} Int8 embeddings to SQLCipher")
            return
        }
        val file = getFile(context)
        val data = synchronized(writeLock) {
            val legacyEntries = entries.values.map { q ->
                EmbeddingEntry(
                    fileName = q.fileName,
                    lastModifiedEpoch = q.lastModifiedEpoch,
                    vector = Int8VectorCodec.dequantize(q.primary.bytes, q.primary.scale),
                    dimensions = q.primary.dimensions,
                    chunkVectors = q.chunks?.map { Int8VectorCodec.dequantize(it.bytes, it.scale) }
                )
            }
            PersistedIndex(fingerprint, legacyEntries)
        }
        if (com.noteflowai.app.security.EncryptedFileStore.writeText(file, gson.toJson(data))) {
            synchronized(writeLock) { activeFingerprint = fingerprint }
            Log.i(TAG, "Persisted ${entries.size} embeddings (${file.length()} bytes)")
        }
    }

    // ── Index management ──────────────────────────────────────

    /**
     * Get the set of note fileNames that need re-embedding.
     * A note needs re-embedding if it's new or its lastModifiedEpoch changed.
     */
    fun getStaleNotes(notes: List<NoteFile>): List<NoteFile> {
        return notes.filter { note ->
            val existing = entries[note.fileName]
            existing == null || existing.lastModifiedEpoch != note.lastModifiedEpoch
        }
    }

    /**
     * Store an embedding for a single note.
     *
     * Rejects vectors from a different vector space: the old max() merge let
     * a 384d on-device index absorb 1536d remote vectors (or vice versa),
     * after which search() returned empty for EVERYTHING. First family wins;
     * mismatches are logged and dropped.
     */
    fun putEmbedding(fileName: String, lastModifiedEpoch: Long, vector: FloatArray) {
        if (vector.isEmpty()) return
        synchronized(writeLock) {
            if (dimensions != 0 && vector.size != dimensions) {
                Log.w(TAG, "Rejecting ${vector.size}d vector for $fileName (index is ${dimensions}d) — mixed spaces brick search")
                return
            }
            entries[fileName] = QuantizedEntry(
                fileName = fileName,
                lastModifiedEpoch = lastModifiedEpoch,
                primary = Int8VectorCodec.quantize(vector)
            )
            dimensions = vector.size
        }
    }

    /**
     * Store multiple contextual chunk vectors for a note; stores their L2-normalized
     * mean in [QuantizedEntry.primary] so graph/AutoLinker callers remain compatible.
     */
    fun putEmbeddings(fileName: String, lastModifiedEpoch: Long, chunkVectors: List<FloatArray>) {
        val valid = chunkVectors.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return
        val dim = valid.first().size
        val sameDim = valid.filter { it.size == dim }
        if (sameDim.isEmpty()) return
        synchronized(writeLock) {
            if (dimensions != 0 && dim != dimensions) {
                Log.w(TAG, "Rejecting ${dim}d chunk vectors for $fileName (index is ${dimensions}d) — mixed spaces brick search")
                return
            }
            val mean = FloatArray(dim)
            for (v in sameDim) {
                for (i in 0 until dim) mean[i] += v[i]
            }
            val norm = sqrt(mean.sumOf { (it * it).toDouble() }).toFloat()
            if (norm > 0f) {
                for (i in 0 until dim) mean[i] /= norm
            }
            val quantizedChunks = if (sameDim.size > 1) sameDim.map { Int8VectorCodec.quantize(it) } else null
            entries[fileName] = QuantizedEntry(
                fileName = fileName,
                lastModifiedEpoch = lastModifiedEpoch,
                primary = Int8VectorCodec.quantize(mean),
                chunks = quantizedChunks
            )
            dimensions = dim
        }
    }

    /** Fingerprint of the loaded vectors' backend, or null when empty. */
    fun getActiveFingerprint(): String? = activeFingerprint

    /** Drop all vectors (backend switch) and reset the space. */
    fun clear() {
        synchronized(writeLock) {
            entries.clear()
            dimensions = 0
            activeFingerprint = null
        }
    }

    /** Drop all vectors and remove the persisted embeddings from SQLCipher and legacy disk file. */
    fun clear(context: Context) {
        clear()
        try {
            runBlocking {
                MemoryDatabase.getInstance(context).vectorEmbeddingDao().deleteByType("NOTE")
            }
        } catch (_: UnsatisfiedLinkError) {
        } catch (_: Exception) {
        }
        getFile(context).delete()
    }

    /**
     * Remove embeddings for notes that no longer exist.
     */
    fun prune(existingFileNames: Set<String>) {
        synchronized(writeLock) {
            val removed = entries.keys.filter { it !in existingFileNames }
            removed.forEach { entries.remove(it) }
            if (removed.isNotEmpty()) {
                Log.i(TAG, "Pruned ${removed.size} stale embeddings")
            }
        }
    }

    // ── Search ────────────────────────────────────────────────

    /**
     * Search for notes most similar to the query embedding.
     *
     * @param queryVector The query embedding vector
     * @param maxResults Maximum results to return
     * @param minScore Minimum cosine similarity threshold
     * @return Results sorted by descending similarity
     */
    fun search(
        queryVector: FloatArray,
        maxResults: Int = 5,
        minScore: Float = MIN_COSINE_SIMILARITY
    ): List<EmbeddingSearchResult> {
        if (entries.isEmpty() || queryVector.isEmpty()) return emptyList()

        // Dimension mismatch check
        if (dimensions > 0 && queryVector.size != dimensions) {
            Log.w(TAG, "Query dimension ${queryVector.size} != index dimension $dimensions")
            return emptyList()
        }

        val queryUnit = Int8VectorCodec.normalizeUnit(queryVector)
        return entries.values
            .map { entry ->
                val chunks = entry.chunks
                val score = if (!chunks.isNullOrEmpty()) {
                    chunks.maxOf { Int8VectorCodec.dotCosine(queryUnit, it.bytes, it.scale) }
                } else {
                    Int8VectorCodec.dotCosine(queryUnit, entry.primary.bytes, entry.primary.scale)
                }
                EmbeddingSearchResult(
                    fileName = entry.fileName,
                    score = score
                )
            }
            .filter { it.score >= minScore }
            .sortedByDescending { it.score }
            .take(maxResults)
    }

    /**
     * Get the embedding vector for a specific note (for graph operations).
     */
    fun getEmbedding(fileName: String): FloatArray? {
        val primary = entries[fileName]?.primary ?: return null
        return Int8VectorCodec.dequantize(primary.bytes, primary.scale)
    }

    // ── Utility ───────────────────────────────────────────────

    fun size(): Int = entries.size
    fun isEmpty(): Boolean = entries.isEmpty()
    fun getDimensions(): Int = dimensions

    private fun getFile(context: Context): File {
        return File(context.filesDir, "$DIR_NAME/$FILE_NAME")
    }

    /**
     * Compute cosine similarity between two vectors.
     */
    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f

        var dotProduct = 0f
        var normA = 0f
        var normB = 0f

        for (i in a.indices) {
            dotProduct += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }

        val denominator = sqrt(normA) * sqrt(normB)
        return if (denominator > 0f) dotProduct / denominator else 0f
    }
}
