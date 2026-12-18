package com.noteflowai.app.data.search

import com.google.gson.Gson
import com.noteflowai.app.data.AtomicJsonFile
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Local-only structured RAG trace and feedback store.
 *
 * Captures per-stage retrieval & grounding telemetry (guardrail, retrieve,
 * rerank/grade, rewrite, generate, claim validation) plus explicit and implicit
 * user feedback signals. Serves as the on-device observability layer (analogous
 * to Langfuse tracing) and the data foundation for Tier 2 adaptive retrieval
 * and Tier 3 offline DPO fine-tuning.
 */
class RagTraceStore(
    private val traceFile: File? = null,
    private val maxTraces: Int = DEFAULT_MAX_TRACES,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_MAX_TRACES = 500
        const val DEFAULT_REPHRASE_WINDOW_MS = 30_000L
    }

    enum class FeedbackSignal {
        NONE,
        POSITIVE_CITATION_CLICK,
        POSITIVE_THUMBS_UP,
        POSITIVE_COPY,
        NEGATIVE_THUMBS_DOWN,
        NEGATIVE_REPHRASE,
        NEGATIVE_DISMISSAL
    }

    data class RagTurnTrace(
        val traceId: String = UUID.randomUUID().toString(),
        val timestampMs: Long = System.currentTimeMillis(),
        val rawQuery: String,
        val rewrittenQuery: String? = null,
        val intent: String = QueryIntent.GENERAL_RAG.name,
        val cacheHit: Boolean = false,
        val retrievalAttempts: Int = 1,
        val bm25TopScore: Float = 0f,
        val vectorTopScore: Float = 0f,
        val rerankerTopScore: Float = 0f,
        val resultCount: Int = 0,
        val winningChannels: List<String> = emptyList(),
        val retrievedSourceIds: List<String> = emptyList(),
        val preCallDecision: String = "PROCEED",
        val groundingDisposition: String = "NONE",
        val groundingRetries: Int = 0,
        val latencyMs: Long = 0L,
        val responsePreview: String? = null,
        val feedback: FeedbackSignal = FeedbackSignal.NONE,
        val clickedSourceId: String? = null
    )

    private val gson = Gson()
    private val lock = Any()
    private val traces = ArrayDeque<RagTurnTrace>()

    init {
        loadFromDisk()
    }

    fun recordTrace(trace: RagTurnTrace): RagTurnTrace = synchronized(lock) {
        traces.addLast(trace)
        while (traces.size > maxTraces) {
            traces.removeFirst()
        }
        persistLocked()
        trace
    }

    /**
     * Attach explicit or implicit user feedback to an existing trace.
     */
    fun recordFeedback(
        traceId: String,
        signal: FeedbackSignal,
        clickedSourceId: String? = null
    ): RagTurnTrace? = synchronized(lock) {
        val idx = traces.indexOfLast { it.traceId == traceId }
        if (idx < 0) return null
        val list = traces.toMutableList()
        val updated = list[idx].copy(
            feedback = signal,
            clickedSourceId = clickedSourceId ?: list[idx].clickedSourceId
        )
        list[idx] = updated
        traces.clear()
        traces.addAll(list)
        persistLocked()
        updated
    }

    /**
     * Detect if the user immediately rephrased their previous query within [windowMs].
     * If detected, marks the prior trace as [FeedbackSignal.NEGATIVE_REPHRASE] and returns it
     * so callers can learn a query alias (`prior.rawQuery -> newQuery`).
     */
    fun detectImplicitRephrase(
        newQuery: String,
        windowMs: Long = DEFAULT_REPHRASE_WINDOW_MS
    ): RagTurnTrace? = synchronized(lock) {
        val last = traces.lastOrNull() ?: return null
        val now = clock()
        if (now - last.timestampMs > windowMs) return null
        if (last.feedback == FeedbackSignal.POSITIVE_CITATION_CLICK ||
            last.feedback == FeedbackSignal.POSITIVE_THUMBS_UP ||
            last.feedback == FeedbackSignal.POSITIVE_COPY
        ) {
            return null
        }

        val prevNorm = normalize(last.rawQuery)
        val currNorm = normalize(newQuery)
        if (prevNorm.isEmpty() || currNorm.isEmpty() || prevNorm == currNorm) return null

        val prevTokens = tokenize(prevNorm)
        val currTokens = tokenize(currNorm)
        if (prevTokens.isEmpty() || currTokens.isEmpty()) return null

        val overlap = prevTokens.intersect(currTokens).size
        val union = prevTokens.union(currTokens).size
        val jaccard = if (union > 0) overlap.toFloat() / union.toFloat() else 0f

        val priorFailed = last.resultCount == 0 ||
            last.preCallDecision.startsWith("REFUSE") ||
            last.groundingDisposition.startsWith("UNVERIFIED") ||
            last.groundingDisposition == "UNRESPONSIVE"

        // Either lexical overlap (>= 0.25) or a quick follow-up right after a failed retrieval
        if (jaccard >= 0.25f || priorFailed) {
            return recordFeedback(last.traceId, FeedbackSignal.NEGATIVE_REPHRASE)
        }
        return null
    }

    fun getRecentTraces(limit: Int = 100): List<RagTurnTrace> = synchronized(lock) {
        traces.toList().takeLast(limit.coerceAtLeast(0))
    }

    /**
     * Export failure traces (UNVERIFIED, RETRY, REFUSE, or NEGATIVE_* user feedback)
     * as JSONL for the Tier 3 offline DPO/SFT self-improvement flywheel.
     */
    fun exportFailuresAsJsonl(outputFile: File): Int = synchronized(lock) {
        val failures = traces.filter { isFailureTrace(it) }
        val payload = failures.joinToString("\n") { gson.toJson(it) }
        if (payload.isNotEmpty()) {
            AtomicJsonFile.write(outputFile, payload + "\n")
        } else {
            AtomicJsonFile.write(outputFile, "")
        }
        failures.size
    }

    fun isFailureTrace(trace: RagTurnTrace): Boolean =
        trace.feedback == FeedbackSignal.NEGATIVE_THUMBS_DOWN ||
            trace.feedback == FeedbackSignal.NEGATIVE_REPHRASE ||
            trace.feedback == FeedbackSignal.NEGATIVE_DISMISSAL ||
            trace.groundingDisposition.startsWith("UNVERIFIED") ||
            trace.groundingDisposition == "UNRESPONSIVE" ||
            trace.groundingRetries > 0 ||
            trace.preCallDecision.contains("T2_BELOW_FLOOR")

    fun clear() = synchronized(lock) {
        traces.clear()
        persistLocked()
    }

    private fun normalize(q: String): String =
        q.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun tokenize(norm: String): Set<String> =
        norm.split(" ").filter { it.length >= 2 }.toSet()

    private fun loadFromDisk() {
        val file = traceFile ?: return
        if (!file.exists()) return
        try {
            synchronized(lock) {
                traces.clear()
                com.noteflowai.app.security.EncryptedFileStore.readText(file).lineSequence().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        runCatching { gson.fromJson(trimmed, RagTurnTrace::class.java) }
                            .getOrNull()
                            ?.let { traces.addLast(it) }
                    }
                }
                while (traces.size > maxTraces) {
                    traces.removeFirst()
                }
            }
        } catch (_: Exception) {
            // Corrupt trace file is safe to ignore.
        }
    }

    private fun persistLocked() {
        val file = traceFile ?: return
        val content = if (traces.isEmpty()) "" else traces.joinToString("\n") { gson.toJson(it) } + "\n"
        com.noteflowai.app.security.EncryptedFileStore.writeText(file, content)
    }
}
