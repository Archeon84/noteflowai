package com.noteflowai.app.data.search

import com.google.gson.Gson
import com.noteflowai.app.data.AtomicJsonFile
import java.io.File
import java.util.Locale

/**
 * Tier 2 On-Device Self-Improving Retrieval Store.
 *
 * Continuously adapts non-neural retrieval parameters from local user feedback
 * (citation clicks, thumbs up/down, rephrases, dismissals, grounding outcomes)
 * without requiring on-device model backprop:
 *
 * 1. **Per-[QueryIntent] adaptive fusion weights** (bounded EMA/bandit; weights
 *    always clamped to safe intervals and re-normalized to sum to 1.0).
 * 2. **Self-growing personal alias / synonym map** learned when a user rephrases
 *    a failed query and succeeds on the follow-up.
 * 3. **Hard-negative / dismissal score penalties** that softly demote notes or
 *    chunks repeatedly dismissed or implicated in UNVERIFIED answers.
 */
class AdaptiveRetrievalStore(
    private val storageFile: File? = null,
    private val learningRate: Float = DEFAULT_LEARNING_RATE
) {
    companion object {
        const val DEFAULT_LEARNING_RATE = 0.05f
        const val CHANNEL_BM25 = "bm25"
        const val CHANNEL_VECTOR = "vector"
        const val CHANNEL_ENTITY = "entity"
        const val CHANNEL_RECENCY = "recency"

        private const val MIN_PRIMARY_WEIGHT = 0.15f
        private const val MAX_PRIMARY_WEIGHT = 0.65f
        private const val MIN_AUX_WEIGHT = 0.04f
        private const val MAX_AUX_WEIGHT = 0.30f

        private const val MAX_ALIASES = 200
        private const val MAX_PENALTY_COUNT = 5
        private const val PENALTY_STEP = 0.09f
        private const val MIN_PENALTY_MULTIPLIER = 0.55f

        private val ALIAS_STOP_WORDS = setOf(
            "the", "and", "for", "with", "from", "that", "this", "what", "when", "where",
            "who", "how", "why", "are", "was", "were", "have", "has", "had", "my", "your",
            "about", "into", "note", "notes", "find", "show", "tell", "give", "did", "does"
        )
    }

    data class IntentWeights(
        val bm25Weight: Float = 0.40f,
        val vectorWeight: Float = 0.40f,
        val entityWeight: Float = 0.12f,
        val recencyWeight: Float = 0.08f,
        val updates: Int = 0
    )

    private data class PersistedState(
        val intentWeights: MutableMap<String, IntentWeights> = mutableMapOf(),
        val learnedAliases: MutableMap<String, MutableMap<String, Int>> = mutableMapOf(),
        val negativeSourceCounts: MutableMap<String, Int> = mutableMapOf()
    )

    private val gson = Gson()
    private val lock = Any()
    private var state = PersistedState()

    init {
        loadFromDisk()
    }

    /**
     * Resolve the effective [RetrievalConfig] for [intent], blending any learned
     * per-intent weights into [baseConfig] while preserving topK / thresholds.
     */
    fun resolveConfig(intent: QueryIntent, baseConfig: RetrievalConfig): RetrievalConfig =
        synchronized(lock) {
            val learned = state.intentWeights[intent.name] ?: return baseConfig
            if (learned.updates <= 0) return baseConfig
            baseConfig.copy(
                bm25Weight = learned.bm25Weight,
                vectorWeight = learned.vectorWeight,
                entityWeight = learned.entityWeight,
                recencyWeight = learned.recencyWeight
            )
        }

    /**
     * Update per-intent channel weights using bounded EMA feedback.
     *
     * @param intent Query intent bucket to adapt
     * @param contributingChannels Subset of {bm25, vector, entity, recency} present on the top result(s)
     * @param positive True on citation click / thumbs up / verified answer; false on rephrase / thumbs down / unverified
     */
    fun recordChannelOutcome(
        intent: QueryIntent,
        contributingChannels: Set<String>,
        positive: Boolean,
        baseConfig: RetrievalConfig = RetrievalConfig()
    ): IntentWeights = synchronized(lock) {
        val current = state.intentWeights[intent.name] ?: IntentWeights(
            bm25Weight = baseConfig.bm25Weight,
            vectorWeight = baseConfig.vectorWeight,
            entityWeight = baseConfig.entityWeight,
            recencyWeight = baseConfig.recencyWeight,
            updates = 0
        )
        if (contributingChannels.isEmpty()) return current

        val delta = if (positive) learningRate else -learningRate
        var bm25 = current.bm25Weight + if (CHANNEL_BM25 in contributingChannels) delta else 0f
        var vec = current.vectorWeight + if (CHANNEL_VECTOR in contributingChannels) delta else 0f
        var ent = current.entityWeight + if (CHANNEL_ENTITY in contributingChannels) delta * 0.5f else 0f
        var rec = current.recencyWeight + if (CHANNEL_RECENCY in contributingChannels) delta * 0.5f else 0f

        bm25 = bm25.coerceIn(MIN_PRIMARY_WEIGHT, MAX_PRIMARY_WEIGHT)
        vec = vec.coerceIn(MIN_PRIMARY_WEIGHT, MAX_PRIMARY_WEIGHT)
        ent = ent.coerceIn(MIN_AUX_WEIGHT, MAX_AUX_WEIGHT)
        rec = rec.coerceIn(MIN_AUX_WEIGHT, MAX_AUX_WEIGHT)

        val sum = bm25 + vec + ent + rec
        val normalized = if (sum > 0f) {
            IntentWeights(
                bm25Weight = bm25 / sum,
                vectorWeight = vec / sum,
                entityWeight = ent / sum,
                recencyWeight = rec / sum,
                updates = current.updates + 1
            )
        } else {
            current
        }

        state.intentWeights[intent.name] = normalized
        persistLocked()
        normalized
    }

    /**
     * Learn personal query aliases when [failedQuery] is immediately followed by
     * [successfulQuery] (e.g., user rephrases "nric" -> "ic number" or "mom" -> "ibu").
     */
    fun learnAliasFromRephrase(failedQuery: String, successfulQuery: String): Int = synchronized(lock) {
        val failedTokens = extractContentTokens(failedQuery)
        val successTokens = extractContentTokens(successfulQuery)
        if (failedTokens.isEmpty() || successTokens.isEmpty()) return 0

        val onlyFailed = failedTokens - successTokens
        val onlySuccess = successTokens - failedTokens
        if (onlyFailed.isEmpty() || onlySuccess.isEmpty()) return 0

        // Pair at most 2 distinct terms per side to prevent noisy cross-product explosion
        val srcTerms = onlyFailed.take(2)
        val dstTerms = onlySuccess.take(2)
        var added = 0

        for (src in srcTerms) {
            val map = state.learnedAliases.getOrPut(src) { mutableMapOf() }
            for (dst in dstTerms) {
                if (src != dst) {
                    map[dst] = (map[dst] ?: 0) + 1
                    added++
                }
            }
        }

        // Enforce cap by pruning oldest keys if needed
        while (state.learnedAliases.size > MAX_ALIASES) {
            val firstKey = state.learnedAliases.keys.firstOrNull() ?: break
            state.learnedAliases.remove(firstKey)
        }

        if (added > 0) persistLocked()
        added
    }

    /**
     * Return learned aliases for [token] ordered by descending observation count.
     */
    fun getAliases(token: String): List<String> = synchronized(lock) {
        val key = token.trim().lowercase(Locale.ROOT)
        val map = state.learnedAliases[key] ?: return emptyList()
        map.entries.sortedByDescending { it.value }.map { it.key }
    }

    /**
     * Record a dismissal or hard-negative signal for [sourceId].
     */
    fun recordNegativeSource(sourceId: String): Int = synchronized(lock) {
        if (sourceId.isBlank()) return 0
        val next = ((state.negativeSourceCounts[sourceId] ?: 0) + 1).coerceAtMost(MAX_PENALTY_COUNT)
        state.negativeSourceCounts[sourceId] = next
        persistLocked()
        next
    }

    /**
     * Decay/clear a source's negative penalty when the user positively engages with it.
     */
    fun recordPositiveSource(sourceId: String): Int = synchronized(lock) {
        if (sourceId.isBlank()) return 0
        val prev = state.negativeSourceCounts[sourceId] ?: return 0
        val next = (prev - 1).coerceAtLeast(0)
        if (next == 0) {
            state.negativeSourceCounts.remove(sourceId)
        } else {
            state.negativeSourceCounts[sourceId] = next
        }
        persistLocked()
        next
    }

    /**
     * Score multiplier in `[0.55f, 1.0f]` applied during hybrid fusion to softly demote
     * repeatedly dismissed or unverified sources.
     */
    fun penaltyMultiplierFor(sourceId: String): Float = synchronized(lock) {
        val count = state.negativeSourceCounts[sourceId] ?: 0
        if (count <= 0) return 1.0f
        (1.0f - PENALTY_STEP * count).coerceAtLeast(MIN_PENALTY_MULTIPLIER)
    }

    fun getIntentWeights(intent: QueryIntent): IntentWeights? = synchronized(lock) {
        state.intentWeights[intent.name]
    }

    fun reset() = synchronized(lock) {
        state = PersistedState()
        persistLocked()
    }

    private fun extractContentTokens(query: String): Set<String> =
        query.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in ALIAS_STOP_WORDS }
            .toSet()

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val loaded = gson.fromJson(
                com.noteflowai.app.security.EncryptedFileStore.readText(file),
                PersistedState::class.java
            ) ?: return
            synchronized(lock) {
                state = PersistedState(
                    intentWeights = HashMap(loaded.intentWeights),
                    learnedAliases = HashMap(loaded.learnedAliases),
                    negativeSourceCounts = HashMap(loaded.negativeSourceCounts)
                )
            }
        } catch (_: Exception) {
            // Corrupt file is safe to ignore; starts fresh.
        }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        com.noteflowai.app.security.EncryptedFileStore.writeText(file, gson.toJson(state))
    }
}
