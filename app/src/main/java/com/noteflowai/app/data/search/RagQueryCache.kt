package com.noteflowai.app.data.search

import com.google.gson.Gson
import com.noteflowai.app.data.AtomicJsonFile
import java.io.File
import java.util.Locale

/**
 * On-device exact + semantic LRU cache for RAG query responses.
 *
 * Adapted from the production RAG caching pattern for offline mobile use:
 * - Keyed on `(normalizedQuery, modelId, corpusVersion)` for O(1) exact hits.
 * - Falls back to cosine similarity >= [semanticThreshold] over cached query
 *   embeddings within the same `modelId` and `corpusVersion`.
 * - Automatically invalidates when [invalidateOnCorpusMutation] bumps
 *   [corpusVersion] (on note create/edit/delete).
 */
class RagQueryCache(
    private val storageFile: File? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val semanticThreshold: Float = DEFAULT_SEMANTIC_THRESHOLD,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 100
        const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1000L // 24 hours
        const val DEFAULT_SEMANTIC_THRESHOLD = 0.96f
    }

    data class CacheEntry(
        val normalizedQuery: String,
        val rawQuery: String,
        val modelId: String,
        val corpusVersion: Long,
        val responseText: String,
        val sourceIds: List<String> = emptyList(),
        val queryEmbedding: List<Float>? = null,
        val createdAtMs: Long,
        val ttlMs: Long = DEFAULT_TTL_MS,
        val attachmentSha256: String? = null,
        val cachedSources: List<com.noteflowai.app.data.chat.RagSource> = emptyList()
    )

    data class CacheHit(
        val entry: CacheEntry,
        val matchType: MatchType,
        val similarity: Float
    )

    enum class MatchType { EXACT, SEMANTIC }

    private data class PersistedState(
        val corpusVersion: Long = 1L,
        val entries: List<CacheEntry> = emptyList()
    )

    private val gson = Gson()
    private val lock = Any()
    private val lru = LinkedHashMap<String, CacheEntry>(maxEntries, 0.75f, true)

    @Volatile
    private var corpusVersion: Long = 1L

    init {
        loadFromDisk()
    }

    fun currentCorpusVersion(): Long = corpusVersion

    /**
     * Bump corpus version and drop stale entries whenever notes are created, edited, or deleted.
     */
    fun invalidateOnCorpusMutation(): Long = synchronized(lock) {
        corpusVersion += 1L
        lru.clear()
        persistLocked()
        corpusVersion
    }

    /**
     * Look up an exact or high-cosine semantic cache hit for the active corpus version
     * and optional [attachmentSha256] (multimodal media fingerprint).
     */
    fun get(
        query: String,
        modelId: String,
        queryEmbedding: FloatArray? = null,
        attachmentSha256: String? = null
    ): CacheHit? = synchronized(lock) {
        val now = clock()
        val norm = normalizeQuery(query)
        if (norm.isEmpty()) return null
        val normMedia = attachmentSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        val key = exactKey(norm, modelId, corpusVersion, normMedia)
        val exact = lru[key]
        if (exact != null) {
            if (isExpired(exact, now)) {
                lru.remove(key)
                persistLocked()
            } else {
                return CacheHit(exact, MatchType.EXACT, 1.0f)
            }
        }

        if (queryEmbedding == null || queryEmbedding.isEmpty()) return null

        var bestEntry: CacheEntry? = null
        var bestKey: String? = null
        var bestSim = semanticThreshold
        val expiredKeys = mutableListOf<String>()

        for ((k, entry) in lru) {
            if (isExpired(entry, now)) {
                expiredKeys.add(k)
                continue
            }
            if (entry.modelId != modelId ||
                entry.corpusVersion != corpusVersion ||
                entry.attachmentSha256 != normMedia
            ) continue
            val emb = entry.queryEmbedding ?: continue
            if (emb.size != queryEmbedding.size) continue
            val sim = cosineSimilarityVec(queryEmbedding, emb.toFloatArray())
            if (sim >= bestSim) {
                bestSim = sim
                bestEntry = entry
                bestKey = k
            }
        }

        if (expiredKeys.isNotEmpty()) {
            expiredKeys.forEach { lru.remove(it) }
            persistLocked()
        }

        if (bestEntry != null && bestKey != null) {
            // Touch LRU order
            lru[bestKey]
            return CacheHit(bestEntry, MatchType.SEMANTIC, bestSim)
        }
        return null
    }

    /**
     * Store a grounded response in the cache for the current corpus version
     * and optional [attachmentSha256].
     */
    fun put(
        query: String,
        modelId: String,
        responseText: String,
        sourceIds: List<String> = emptyList(),
        queryEmbedding: FloatArray? = null,
        ttlMs: Long = defaultTtlMs,
        attachmentSha256: String? = null,
        cachedSources: List<com.noteflowai.app.data.chat.RagSource> = emptyList()
    ) {
        synchronized(lock) {
            val norm = normalizeQuery(query)
            if (norm.isEmpty() || responseText.isBlank()) return
            val normMedia = attachmentSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

            val key = exactKey(norm, modelId, corpusVersion, normMedia)
            lru[key] = CacheEntry(
                normalizedQuery = norm,
                rawQuery = query.trim(),
                modelId = modelId,
                corpusVersion = corpusVersion,
                responseText = responseText,
                sourceIds = sourceIds,
                queryEmbedding = queryEmbedding?.toList(),
                createdAtMs = clock(),
                ttlMs = ttlMs,
                attachmentSha256 = normMedia,
                cachedSources = cachedSources
            )

            while (lru.size > maxEntries) {
                val eldest = lru.keys.firstOrNull() ?: break
                lru.remove(eldest)
            }
            persistLocked()
        }
    }

    fun size(): Int = synchronized(lock) { lru.size }

    fun clear() = synchronized(lock) {
        lru.clear()
        persistLocked()
    }

    private fun isExpired(entry: CacheEntry, nowMs: Long): Boolean =
        nowMs - entry.createdAtMs > entry.ttlMs

    private fun normalizeQuery(query: String): String =
        query.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun exactKey(
        normalizedQuery: String,
        modelId: String,
        version: Long,
        mediaSha256: String? = null
    ): String = "$version|$modelId|${mediaSha256.orEmpty()}|$normalizedQuery"

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val state = gson.fromJson(
                com.noteflowai.app.security.EncryptedFileStore.readText(file),
                PersistedState::class.java
            ) ?: return
            synchronized(lock) {
                corpusVersion = state.corpusVersion.coerceAtLeast(1L)
                val now = clock()
                lru.clear()
                for (entry in state.entries) {
                    if (entry.corpusVersion == corpusVersion && !isExpired(entry, now)) {
                        lru[exactKey(entry.normalizedQuery, entry.modelId, entry.corpusVersion, entry.attachmentSha256)] = entry
                    }
                }
            }
        } catch (_: Exception) {
            // Corrupt cache file is safe to ignore; starts fresh.
        }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        val state = PersistedState(
            corpusVersion = corpusVersion,
            entries = lru.values.toList()
        )
        com.noteflowai.app.security.EncryptedFileStore.writeText(file, gson.toJson(state))
    }
}
