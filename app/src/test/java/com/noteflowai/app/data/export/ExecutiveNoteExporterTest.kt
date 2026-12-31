package com.noteflowai.app.data.export

import com.noteflowai.app.data.TranscriptionSegment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExecutiveNoteExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `buildStyledDocx creates valid OOXML docx with headings bold runs and tables`() {
        val out = tempFolder.newFile("minutes.docx")
        val md = """
            # Board Meeting
            - **Key Decision:** Approved Q4 hiring budget
            
            | Action | Owner | Due |
            | :--- | :--- | :--- |
            | Send revised deck | Sarah | Friday |
        """.trimIndent()

        ExecutiveNoteExporter.buildStyledDocx("Q4 Board Review", md, out)
        assertTrue(out.exists() && out.length() > 100L)

        FileInputStream(out).use { fis ->
            XWPFDocument(fis).use { doc ->
                val allText = doc.paragraphs.joinToString("\n") { it.text }
                assertTrue("Expected title", allText.contains("Q4 Board Review"))
                assertTrue("Expected heading text without #", allText.contains("Board Meeting"))
                assertTrue("Expected bullet text without **", allText.contains("Key Decision: Approved Q4 hiring budget"))
                assertTrue("Expected bold run", doc.paragraphs.any { p -> p.runs.any { it.isBold } })
                assertEquals(1, doc.tables.size)
                assertEquals("Action", doc.tables[0].getRow(0).getCell(0).text)
                assertEquals("Sarah", doc.tables[0].getRow(1).getCell(1).text)
            }
        }
    }

    @Test
    fun `parseBlocks handles CJK headings bullets bold text tables and long URLs cleanly`() {
        val md = "# 季度会议\n\n- **决议:** 批准第三季度预算。\n- URL: https://example.com/very/long/path/without/spaces/for/wrapping/test\n| 事项 | 负责人 |\n| :--- | :--- |\n| 发布 | Alex |"
        val blocks = ExecutiveNoteExporter.parseBlocks(md)
        assertEquals(ExecutiveNoteExporter.ExportBlock.Heading(1, "季度会议"), blocks[0])
        assertEquals(ExecutiveNoteExporter.ExportBlock.Bullet("**决议:** 批准第三季度预算。"), blocks[1])
        assertEquals(
            ExecutiveNoteExporter.ExportBlock.Bullet("URL: https://example.com/very/long/path/without/spaces/for/wrapping/test"),
            blocks[2]
        )
        assertEquals(ExecutiveNoteExporter.ExportBlock.TableRow(listOf("事项", "负责人")), blocks[3])
        assertEquals(ExecutiveNoteExporter.ExportBlock.Divider, blocks[4])
        assertEquals(ExecutiveNoteExporter.ExportBlock.TableRow(listOf("发布", "Alex")), blocks[5])
    }

    @Test
    fun `formatMeetingMinutes includes participants action table and timestamped transcript`() {
        val segments = listOf(
            TranscriptionSegment("Welcome everyone.", 0L, 2500L, speaker = "Speaker 1"),
            TranscriptionSegment("Budget is approved.", 65_000L, 70_000L, speaker = "Speaker 2")
        )
        val minutes = ExecutiveNoteExporter.formatMeetingMinutes(
            recordingFileName = "board_sync.wav",
            transcriptText = "Welcome everyone. Budget is approved.",
            segments = segments,
            generatedDate = "December 31, 2026"
        )
        assertTrue(minutes.contains("# Meeting Minutes — board_sync"))
        assertTrue(minutes.contains("Speaker 1, Speaker 2"))
        assertTrue(minutes.contains("| Action | Owner | Due |"))
        assertTrue(minutes.contains("**Speaker 2** [01:05] Budget is approved."))
    }
}
