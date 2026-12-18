package com.noteflowai.app.data.search

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SelfImprovingRagTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ── RagQueryCache ───────────────────────────────────────────────

    @Test
    fun `cache supports exact hit, semantic hit, and corpus mutation invalidation`() {
        var now = 1_000L
        val file = File(tempFolder.root, "cache.json")
        val cache = RagQueryCache(storageFile = file, clock = { now })

        cache.put(
            query = "What is my NRIC?",
            modelId = "qwen35-0.8b",
            responseText = "Your NRIC is 080503-14-1589 [1].",
            sourceIds = listOf("Personal.txt"),
            queryEmbedding = floatArrayOf(1f, 0f, 0f)
        )

        // Exact hit (case/whitespace normalized)
        val exact = cache.get("  what is my   nric? ", "qwen35-0.8b")
        assertNotNull(exact)
        assertEquals(RagQueryCache.MatchType.EXACT, exact!!.matchType)
        assertEquals("Your NRIC is 080503-14-1589 [1].", exact.entry.responseText)

        // Semantic hit (cosine >= 0.96)
        val semantic = cache.get("my identity card number", "qwen35-0.8b", floatArrayOf(0.99f, 0.10f, 0f))
        assertNotNull(semantic)
        assertEquals(RagQueryCache.MatchType.SEMANTIC, semantic!!.matchType)

        // Different model misses
        assertNull(cache.get("What is my NRIC?", "gemma4-e2b"))

        // Reload from disk preserves entry
        val reloaded = RagQueryCache(storageFile = file, clock = { now })
        assertNotNull(reloaded.get("What is my NRIC?", "qwen35-0.8b"))

        // Note mutation invalidates cache
        reloaded.invalidateOnCorpusMutation()
        assertNull(reloaded.get("What is my NRIC?", "qwen35-0.8b"))
    }

    // ── RagTraceStore ───────────────────────────────────────────────

    @Test
    fun `trace store detects implicit rephrase and exports only failure traces`() {
        var now = 10_000L
        val traceFile = File(tempFolder.root, "traces.jsonl")
        val store = RagTraceStore(traceFile = traceFile, clock = { now })

        val failed = store.recordTrace(
            RagTraceStore.RagTurnTrace(
                timestampMs = now,
                rawQuery = "nric number",
                resultCount = 0,
                preCallDecision = "REFUSE_T2_BELOW_FLOOR"
            )
        )

        // User rephrases within 30s
        now += 8_000L
        val detected = store.detectImplicitRephrase("ic number")
        assertNotNull(detected)
        assertEquals(failed.traceId, detected!!.traceId)
        assertEquals(RagTraceStore.FeedbackSignal.NEGATIVE_REPHRASE, detected.feedback)

        // Add a clean succeeding trace
        store.recordTrace(
            RagTraceStore.RagTurnTrace(
                timestampMs = now,
                rawQuery = "ic number",
                resultCount = 2,
                preCallDecision = "PROCEED",
                groundingDisposition = "VERIFIED",
                feedback = RagTraceStore.FeedbackSignal.POSITIVE_CITATION_CLICK
            )
        )

        val exportFile = File(tempFolder.root, "failures.jsonl")
        val exportedCount = store.exportFailuresAsJsonl(exportFile)
        assertEquals(1, exportedCount)
        assertTrue(exportFile.readText().contains("nric number"))
        assertFalse(exportFile.readText().contains("VERIFIED"))
    }

    // ── AdaptiveRetrievalStore + QueryReformulator + Dismissal ──────

    @Test
    fun `adaptive store tunes per-intent weights within bounds and learns aliases`() {
        val file = File(tempFolder.root, "adaptive.json")
        val store = AdaptiveRetrievalStore(storageFile = file)
        val base = RetrievalConfig()

        // Repeated positive BM25 feedback for DECISION_LOOKUP boosts bm25Weight
        repeat(6) {
            store.recordChannelOutcome(
                intent = QueryIntent.DECISION_LOOKUP,
                contributingChannels = setOf(AdaptiveRetrievalStore.CHANNEL_BM25),
                positive = true,
                baseConfig = base
            )
        }
        val adapted = store.resolveConfig(QueryIntent.DECISION_LOOKUP, base)
        assertTrue("bm25Weight should increase: ${adapted.bm25Weight}", adapted.bm25Weight > base.bm25Weight)
        val sum = adapted.bm25Weight + adapted.vectorWeight + adapted.entityWeight + adapted.recencyWeight
        assertEquals(1.0f, sum, 0.001f)
        // Unrelated intent stays at base weights
        assertEquals(base.bm25Weight, store.resolveConfig(QueryIntent.GENERAL_RAG, base).bm25Weight, 0.001f)

        // Learn personal alias from rephrase and verify QueryReformulator uses it
        val learned = store.learnAliasFromRephrase("nric hamizan", "ic hamizan")
        assertTrue(learned > 0)
        assertEquals(listOf("ic"), store.getAliases("nric"))

        val reformulator = QueryReformulator(learnedAliasesProvider = store::getAliases)
        val reform = reformulator.reformulateIfNeeded("nric hamizan", topScore = 0.1f, resultCount = 0)
        assertNotNull(reform)
        assertTrue(reform!!.reformulatedQuery.contains("ic"))

        // Dismissal manager forwards hard-negative penalties
        val dismissalManager = SuggestionDismissalManager(adaptiveStore = store)
        dismissalManager.dismiss("NoisyNote.txt")
        dismissalManager.dismiss("NoisyNote.txt")
        val mult = store.penaltyMultiplierFor("NoisyNote.txt")
        assertTrue("expected penalty < 1.0, got $mult", mult < 1.0f && mult >= 0.55f)
        store.recordPositiveSource("NoisyNote.txt")
        assertTrue(store.penaltyMultiplierFor("NoisyNote.txt") > mult)
    }

    // ── AgenticRetrievalLoop ────────────────────────────────────────

    @Test
    fun `agentic loop rewrites on low grade and keeps best results`() = runBlocking {
        val store = AdaptiveRetrievalStore()
        store.learnAliasFromRephrase("mykad", "ic")
        val reformulator = QueryReformulator(learnedAliasesProvider = store::getAliases)
        val loop = AgenticRetrievalLoop(queryReformulator = reformulator, minPassingScore = 0.30f, maxAttempts = 2)

        val seenQueries = mutableListOf<String>()
        val outcome = loop.execute(
            initialQuery = "mykad",
            retrieveAndRank = { q ->
                seenQueries.add(q)
                if (q.contains("ic")) {
                    listOf(
                        RetrievalResult(
                            sourceSegmentId = "seg_1",
                            sourceId = "Family.txt",
                            text = "IC: 080503-14-1589",
                            score = 0.82f,
                            rank = 0
                        )
                    )
                } else {
                    emptyList()
                }
            }
        )

        assertEquals(2, outcome.attempts)
        assertTrue(outcome.passedGrade)
        assertEquals(1, outcome.results.size)
        assertEquals(0.82f, outcome.bestScore, 0.001f)
        assertNotNull(outcome.rewrittenQuery)
        assertTrue(seenQueries.size == 2)
    }
}
