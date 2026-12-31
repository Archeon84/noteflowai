package com.noteflowai.app.data.search

import com.noteflowai.app.data.memory.model.SourceType
import com.noteflowai.app.data.memory.repository.SourceSegmentRepository
import com.noteflowai.app.data.search.reranker.GteRerankerManager
import com.noteflowai.app.data.settings.SettingsManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResultMergerFastPathTest {

    private fun result(
        id: String,
        score: Float,
        bm25: Float? = null,
        vec: Float? = null,
        type: String = "segment"
    ) = RetrievalResult(
        sourceSegmentId = id,
        sourceId = "src_$id",
        text = "Sample text for $id",
        sourceType = SourceType.NOTE,
        score = score,
        bm25Score = bm25,
        vectorScore = vec,
        rank = 0,
        metadata = mapOf("type" to type)
    )

    @Test
    fun `shouldSkipReranker skips single candidate or unambiguous dual-channel top1`() {
        assertTrue(ResultMerger.shouldSkipReranker(listOf(result("a", 0.5f))))
        assertTrue(
            ResultMerger.shouldSkipReranker(
                listOf(
                    result("a", 0.90f, bm25 = 0.9f, vec = 0.9f),
                    result("b", 0.50f, bm25 = 0.5f, vec = 0.5f)
                )
            )
        )
        assertFalse(
            ResultMerger.shouldSkipReranker(
                listOf(
                    result("a", 0.72f, bm25 = 0.7f, vec = 0.7f),
                    result("b", 0.65f, bm25 = 0.6f, vec = 0.6f)
                )
            )
        )
    }

    @Test
    fun `expandAndRank preserves synthetic context entries outside cross-encoder scoring`() = runTest {
        val segRepo = mockk<SourceSegmentRepository>()
        coEvery { segRepo.getNeighbors(any(), any()) } returns emptyList()

        val settings = mockk<SettingsManager>()
        every { settings.rerankerEnabledBlocking } returns true

        val reranker = mockk<GteRerankerManager>()
        every { reranker.isModelReady } returns MutableStateFlow(true)

        val entityCtx = result("entity_1", 1.0f, type = "entity_context")
        val cand1 = result("s1", 0.70f, bm25 = 0.7f, vec = 0.7f)
        val cand2 = result("s2", 0.65f, bm25 = 0.6f, vec = 0.6f)

        coEvery { reranker.rerank(any(), any(), any(), any()) } answers {
            val passed = secondArg<List<RetrievalResult>>()
            assertTrue("Synthetic context must not enter reranker", passed.none { it.sourceSegmentId == "entity_1" })
            listOf(cand2, cand1)
        }

        val merger = ResultMerger(segRepo, reranker, settings)
        val plan = QueryPlan(intent = QueryIntent.GENERAL_RAG, queryText = "budget")
        val merged = merger.expandAndRank(
            results = listOf(entityCtx, cand1, cand2),
            plan = plan,
            rawQuery = "budget",
            maxResults = 5
        )

        assertEquals("entity_1", merged.first().sourceSegmentId)
        assertEquals(listOf("entity_1", "s2", "s1"), merged.map { it.sourceSegmentId })
        coVerify(exactly = 1) { reranker.rerank(any(), any(), any(), any()) }
    }

    @Test
    fun `computeRecencyBoost decays monotonically within safe bounds`() {
        val now = 1_767_225_600_000L
        val day = 86_400_000L
        val today = HybridRetriever.computeRecencyBoost(now, now)
        val weekAgo = HybridRetriever.computeRecencyBoost(now - 7 * day, now)
        val yearAgo = HybridRetriever.computeRecencyBoost(now - 365 * day, now)
        assertTrue(today > weekAgo)
        assertTrue(weekAgo > yearAgo)
        assertTrue(today in 0.99f..1.0f)
        assertTrue(yearAgo >= 0.15f)
    }
}
