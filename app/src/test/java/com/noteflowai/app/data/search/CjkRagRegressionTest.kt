package com.noteflowai.app.data.search

import com.noteflowai.app.data.chat.GroundingSupport
import com.noteflowai.app.data.search.reranker.GteTokenizer
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CjkRagRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `UnicodeTokenizer emits CJK unigrams and bigrams alongside Latin words`() {
        val tokens = UnicodeTokenizer.tokenizeUnicodeAndCjk("季度预算Q3会议", minLatinLen = 2)
        assertTrue(tokens.contains("季"))
        assertTrue(tokens.contains("度"))
        assertTrue(tokens.contains("季度"))
        assertTrue(tokens.contains("预算"))
        assertTrue(tokens.contains("q3"))
    }

    @Test
    fun `HybridRetriever computeSegmentRelevance scores matching CJK segment above zero`() {
        val retriever = HybridRetriever(
            context = mockk(relaxed = true),
            noteSearchIndex = mockk(relaxed = true),
            embeddingIndex = mockk(relaxed = true),
            remoteEmbeddingClient = mockk(relaxed = true),
            onDeviceEmbedder = mockk(relaxed = true),
            sourceSegmentRepository = mockk(relaxed = true),
            decisionRepository = mockk(relaxed = true),
            commitmentRepository = mockk(relaxed = true),
            memoryRepository = mockk(relaxed = true),
            entityRepository = mockk(relaxed = true),
            segmentEmbeddingService = mockk(relaxed = true),
            timelineRepository = mockk(relaxed = true)
        )
        val score = retriever.computeSegmentRelevance("季度预算", "本月的季度预算已批准为十万元。")
        assertTrue("Expected positive CJK segment relevance, got $score", score > 0.5f)
    }

    @Test
    fun `SmartSnippetExtractor extracts matching CJK sentence without spaces`() {
        val extractor = SmartSnippetExtractor()
        val text = "今天天气很好。季度预算报告已经完成并提交。下午开会讨论产品。"
        val snippet = extractor.extract(text, listOf("季度", "预算"), maxSnippetLength = 40)
        assertTrue("Expected CJK snippet to include budget sentence, got: ${snippet.text}", snippet.text.contains("季度预算"))
    }

    @Test
    fun `NoteWindowSplitter splits spaceless CJK sentences into multiple sub-windows`() {
        val cjkText = (1..20).joinToString("") { "第${it}句是关于人工智能的测试句子。" }
        val subWindows = splitIntoSentenceSubWindows(cjkText, maxSubChars = 60, maxSubWindows = 6)
        assertTrue("Expected multiple CJK sub-windows, got ${subWindows.size}", subWindows.size > 1)
        assertTrue(subWindows.all { it.endsWith("。") })
    }

    @Test
    fun `GroundingSupport contentTokens and checkQuotePresence support CJK claims`() {
        val tokens = GroundingSupport.contentTokens("项目进度")
        assertTrue(tokens.contains("项"))
        assertTrue(tokens.contains("项目"))
        assertTrue(GroundingSupport.checkQuotePresence("本周项目进度顺利推进。", "项目进度顺利"))
    }

    @Test
    fun `GteTokenizer handles CJK paragraph containing unknown emoji without collapsing entire sequence`() {
        val tokFile = tempFolder.newFile("tokenizer.json")
        tokFile.writeText(
            """
            {
              "model": {
                "vocab": [
                  ["<s>", 0.0],
                  ["<pad>", 0.0],
                  ["</s>", 0.0],
                  ["<unk>", -10.0],
                  ["▁", -1.0],
                  ["项", -2.0],
                  ["目", -2.0],
                  ["进", -2.0],
                  ["度", -2.0],
                  ["项目", -1.5],
                  ["进度", -1.5]
                ]
              }
            }
            """.trimIndent()
        )
        val tokenizer = GteTokenizer(tokFile)
        val ids = tokenizer.encode("项目🚀进度")
        assertTrue("Expected non-empty tokens", ids.isNotEmpty())
        assertTrue("Expected matched piece '项目' (id=9) to survive unknown emoji", ids.contains(9L))
        assertTrue("Expected matched piece '进度' (id=10) to survive unknown emoji", ids.contains(10L))
        assertTrue("Expected unknown emoji to map to UNK_ID", ids.contains(GteTokenizer.UNK_ID))
        assertTrue("Expected '项目' before '进度'", ids.indexOf(9L) < ids.indexOf(10L))
        assertFalse(ids.all { it == GteTokenizer.UNK_ID })
    }
}
