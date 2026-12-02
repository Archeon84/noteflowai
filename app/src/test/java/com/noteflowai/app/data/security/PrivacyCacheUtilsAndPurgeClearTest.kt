package com.noteflowai.app.data.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.data.concept.ConceptExtractor
import com.noteflowai.app.data.concept.ConceptGraphRepository
import com.noteflowai.app.data.memory.model.SourceSegment
import com.noteflowai.app.data.memory.model.SourceType
import com.noteflowai.app.data.memory.pipeline.SegmentEmbeddingService
import com.noteflowai.app.data.memory.pipeline.SegmentIndexService
import com.noteflowai.app.data.memory.repository.SourceSegmentRepository
import com.noteflowai.app.data.search.EmbeddingIndex
import com.noteflowai.app.data.search.NoteSearchIndex
import com.noteflowai.app.util.PrivacyCacheUtils
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyCacheUtilsAndPurgeClearTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "search_index").deleteRecursively()
        File(context.filesDir, "graph").deleteRecursively()
        context.filesDir.listFiles()?.filter { it.name.startsWith("undo_") }?.forEach { it.delete() }
    }

    @Test
    fun `clearTempFiles removes orphaned undo recording backups from filesDir`() {
        val undoBackup = File(context.filesDir, "undo_secret_recording.m4a").apply {
            writeBytes(ByteArray(256) { 0x42 })
        }
        val unrelatedNote = File(context.filesDir, "keep_me.txt").apply {
            writeText("keep")
        }
        try {
            assertTrue(PrivacyCacheUtils.getTempFilesSize(context) >= 256L)
            val cleared = PrivacyCacheUtils.clearTempFiles(context)
            assertTrue(cleared >= 256L)
            assertFalse(undoBackup.exists())
            assertTrue(unrelatedNote.exists())
        } finally {
            undoBackup.delete()
            unrelatedNote.delete()
        }
    }

    @Test
    fun `purge helpers clear derived index, embedding, and concept graph files on disk`() = runTest {
        val segRepo = mockk<SourceSegmentRepository>()
        coEvery { segRepo.getBySourceId("s1") } returns listOf(
            SourceSegment(
                id = "seg_1",
                sourceId = "s1",
                sourceType = SourceType.NOTE,
                text = "confidential launch plan roadmap",
                normalizedText = "confidential launch plan roadmap"
            )
        )
        val indexService = SegmentIndexService(context, segRepo)
        indexService.indexSource("s1")
        val bm25File = File(context.filesDir, "search_index/segment_bm25.json")
        assertTrue(bm25File.exists())

        indexService.clearAll()
        assertFalse(bm25File.exists())

        val embeddingService = SegmentEmbeddingService(
            context = context,
            sourceSegmentRepository = segRepo,
            onDeviceEmbedder = mockk(relaxed = true),
            remoteEmbeddingClient = mockk(relaxed = true),
            settingsManager = mockk(relaxed = true),
            connectivityChecker = mockk(relaxed = true)
        )
        val segEmbFile = File(context.filesDir, "search_index/segment_embeddings.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }
        assertTrue(segEmbFile.exists())
        embeddingService.clearAll()
        assertFalse(segEmbFile.exists())

        val embIndex = EmbeddingIndex()
        embIndex.putEmbedding("note1.txt", 1000L, floatArrayOf(0.5f, 0.5f))
        embIndex.persistToDisk(context)
        val embFile = File(context.filesDir, "search_index/embeddings.json")
        assertTrue(embFile.exists())
        embIndex.clear(context)
        assertTrue(embIndex.isEmpty())
        assertFalse(embFile.exists())

        val graphRepo = ConceptGraphRepository(ConceptExtractor(NoteSearchIndex()))
        val graphFile = File(context.filesDir, "graph/concept_graph.json").apply {
            parentFile?.mkdirs()
            writeText("""{"nodes":{},"edges":{}}""")
        }
        assertTrue(graphFile.exists())
        graphRepo.clear(context)
        assertEquals(0, graphRepo.nodeCount())
        assertFalse(graphFile.exists())
    }
}
