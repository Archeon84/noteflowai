package com.noteflowai.app.data.search

import com.noteflowai.app.data.importer.ImageOcrImporter
import com.noteflowai.app.data.importer.ImportResult
import com.noteflowai.app.data.importer.MediaParseCache
import com.noteflowai.app.data.memory.adapter.DocumentChunkAdapter
import com.noteflowai.app.data.memory.adapter.OcrBlockAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RagAnythingPatternsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `TableBudgetUtils formats markdown tables and truncates by whole rows keeping headers`() {
        val rows = listOf(
            listOf("Date", "Merchant", "Amount"),
            listOf("2026-12-01", "Grocery Mart", "RM 120.50"),
            listOf("2026-12-02", "Bookshop", "RM 45.00"),
            listOf("2026-12-03", "Pharmacy", "RM 38.90"),
            listOf("2026-12-04", "Cafe", "RM 18.00"),
            listOf("2026-12-05", "Utility Co", "RM 210.00")
        )
        val md = TableBudgetUtils.formatMarkdownTable(rows)
        assertTrue(TableBudgetUtils.containsMarkdownTable(md))
        assertTrue(md.contains("| Date | Merchant | Amount |"))
        assertTrue(md.contains("| --- | --- | --- |"))

        val truncated = TableBudgetUtils.truncatePreservingTables(md, maxChars = 210)
        assertTrue("Header must survive truncation", truncated.contains("| Date | Merchant | Amount |"))
        assertTrue("Separator must survive truncation", truncated.contains("| --- | --- | --- |"))
        assertTrue("Omission marker must be present", truncated.contains("rows omitted for context budget; total rows: 5"))
        assertTrue("Truncated table must fit budget", truncated.length <= 210)
    }

    @Test
    fun `PromptAssembler preserves table headers when snippet exceeds tight budget`() {
        val rows = (1..12).map { i -> listOf("Item $i", "Status $i", "RM ${i * 10}.00") }
        val table = TableBudgetUtils.formatMarkdownTable(listOf(listOf("Item", "Status", "Cost")) + rows)
        val assembler = PromptAssembler()
        val extractor = SmartSnippetExtractor()
        val tokenize: (String) -> List<String> = { it.lowercase().split(Regex("\\s+")).filter(String::isNotBlank) }

        val (fragment, _) = assembler.assemble(
            results = listOf(
                RetrievalResult(
                    sourceSegmentId = "seg_tbl",
                    sourceId = "Expenses.json",
                    text = table,
                    score = 0.95f,
                    rank = 0
                )
            ),
            plan = QueryPlan(intent = QueryIntent.NOTE_SEARCH, queryText = "Item Cost"),
            smartSnippetExtractor = extractor,
            tokenize = tokenize,
            maxContextChars = 800
        )

        assertTrue(fragment.contains("| Item | Status | Cost |"))
        assertTrue(fragment.contains("rows omitted"))
    }

    @Test
    fun `ImageOcrImporter enriches OCR text with visual caption and surrounding context`() {
        val enriched = ImageOcrImporter.buildEnrichedOcrText(
            ocrText = "Q3 Revenue: RM 42,000\nQ4 Target: RM 55,000",
            surroundingContext = "Board Review Meeting - Financial Slides",
            visualCaption = "Bar chart comparing quarterly revenue growth from Q1 to Q4."
        )
        assertTrue(enriched.contains("Visual Summary: Bar chart comparing quarterly revenue growth"))
        assertTrue(enriched.contains("Context: Board Review Meeting"))
        assertTrue(enriched.contains("Q3 Revenue: RM 42,000"))
    }

    @Test
    fun `MediaParseCache computes SHA-256 and persists parsed results`() {
        val binary = File(tempFolder.root, "sample.pdf").apply {
            writeBytes("fake-pdf-bytes-v1".toByteArray())
        }
        val sha = MediaParseCache.computeSha256(binary)!!
        assertEquals(64, sha.length)

        val cacheFile = File(tempFolder.root, "media_cache.json")
        val cache = MediaParseCache(storageFile = cacheFile)
        cache.put(
            sha256 = sha,
            importerTag = "pdf",
            result = ImportResult.Success(
                text = "--- Page 1 ---\nHello PDF",
                title = "sample.pdf",
                format = "PDF",
                wordCount = 5,
                charCount = 24
            )
        )

        val reloaded = MediaParseCache(storageFile = cacheFile)
        val hit = reloaded.get(sha, "pdf")
        assertNotNull(hit)
        assertEquals("--- Page 1 ---\nHello PDF", hit!!.text)
        assertNull(reloaded.get(sha, "ocr"))
    }

    @Test
    fun `RagQueryCache isolates hits by attachmentSha256`() {
        val cache = RagQueryCache()
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)

        cache.put(
            query = "Summarize this document",
            modelId = "qwen35-0.8b",
            responseText = "Summary of Doc A [1].",
            queryEmbedding = floatArrayOf(1f, 0f),
            attachmentSha256 = shaA
        )

        // Matching media hash hits (exact + semantic)
        assertEquals("Summary of Doc A [1].", cache.get("Summarize this document", "qwen35-0.8b", attachmentSha256 = shaA)?.entry?.responseText)
        assertNotNull(cache.get("Please summarize the file", "qwen35-0.8b", floatArrayOf(0.99f, 0.1f), attachmentSha256 = shaA))

        // Different or missing media hash misses
        assertNull(cache.get("Summarize this document", "qwen35-0.8b", attachmentSha256 = shaB))
        assertNull(cache.get("Summarize this document", "qwen35-0.8b", attachmentSha256 = null))
    }

    @Test
    fun `DocumentChunkAdapter and OcrBlockAdapter produce scoped deterministic IDs and modality tags`() {
        val mdTable = TableBudgetUtils.formatMarkdownTable(
            listOf(listOf("ColA", "ColB"), listOf("1", "2"))
        )

        val doc1ChunksA = DocumentChunkAdapter.adapt("docA.docx", mdTable, "docx")
        val doc1ChunksB = DocumentChunkAdapter.adapt("docA.docx", mdTable, "docx")
        val doc2Chunks = DocumentChunkAdapter.adapt("docB.docx", mdTable, "docx")

        assertEquals(1, doc1ChunksA.size)
        // Re-import is deterministic/idempotent
        assertEquals(doc1ChunksA[0].id, doc1ChunksB[0].id)
        // Identical table in another doc has a distinct doc-scoped ID
        assertNotEquals(doc1ChunksA[0].id, doc2Chunks[0].id)
        // Modality metadata marks tables explicitly
        assertTrue(doc1ChunksA[0].metadataJson?.contains("\"modality\":\"table\"") == true)

        val ocr1 = OcrBlockAdapter.adapt("img1.png", "Receipt Total RM 50.00")!!
        val ocr2 = OcrBlockAdapter.adapt("img1.png", "Receipt Total RM 50.00")!!
        val ocrOther = OcrBlockAdapter.adapt("img2.png", "Receipt Total RM 50.00")!!
        assertEquals(ocr1.id, ocr2.id)
        assertNotEquals(ocr1.id, ocrOther.id)
        assertTrue(ocr1.metadataJson?.contains("\"modality\":\"ocr_image\"") == true)
    }
}
