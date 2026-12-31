package com.noteflowai.app.data.sync

import com.noteflowai.app.data.NoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownFrontmatterCodecTest {

    @Test
    fun encodeAndDecode_roundTripsMetadataAndMultilineBody() {
        val note = NoteFile(
            fileName = "Q3_Strategy_Notes.json",
            lastModified = "Dec 30, 2026 14:20",
            preview = "Executive summary",
            content = "# Executive Summary\n\n- Item A: ship v3\n- Item B: 会議メモ\n\n```kotlin\nprintln(\"ok\")\n```",
            category = "Work: Strategy",
            pinned = true,
            tags = listOf("strategy", "q3:launch", "exec-brief"),
            createdAt = "Dec 29, 2026 09:00"
        )

        val md = MarkdownFrontmatterCodec.encode(note)
        assertTrue(md.startsWith("---\n"))
        assertTrue(md.contains("source: noteflowai"))

        val decoded = MarkdownFrontmatterCodec.decode(md, "Q3_Strategy_Notes.md")
        assertTrue(decoded.hasFrontmatter)
        assertEquals("Q3 Strategy Notes", decoded.title)
        assertEquals("Work: Strategy", decoded.category)
        assertEquals(listOf("strategy", "q3:launch", "exec-brief"), decoded.tags)
        assertTrue(decoded.pinned)
        assertEquals("Dec 29, 2026 09:00", decoded.createdAt)
        assertEquals("Dec 30, 2026 14:20", decoded.updatedAt)
        assertEquals(note.content, decoded.body)
    }

    @Test
    fun decode_plainMarkdownWithoutFrontmatter_usesFallbackTitle() {
        val plain = "# Quick Idea\n\nWritten directly in Obsidian."
        val decoded = MarkdownFrontmatterCodec.decode(plain, "Quick_Idea.md")

        assertFalse(decoded.hasFrontmatter)
        assertEquals("Quick Idea", decoded.title)
        assertEquals("Uncategorized", decoded.category)
        assertTrue(decoded.tags.isEmpty())
        assertFalse(decoded.pinned)
        assertEquals(plain, decoded.body)
    }

    @Test
    fun decode_supportsMultilineYamlTagList() {
        val md = """
            ---
            title: "Meeting Notes"
            category: "Projects"
            tags:
              - alpha
              - beta:two
            pinned: false
            ---

            Body line 1
            Body line 2
        """.trimIndent()

        val decoded = MarkdownFrontmatterCodec.decode(md, "Meeting_Notes.md")
        assertTrue(decoded.hasFrontmatter)
        assertEquals(listOf("alpha", "beta:two"), decoded.tags)
        assertEquals("Projects", decoded.category)
        assertEquals("Body line 1\nBody line 2", decoded.body)
    }

    @Test
    fun fileNameConversions_sanitizeInvalidChars() {
        assertEquals("Plan_A_B.md", MarkdownFrontmatterCodec.toMarkdownFileName("Plan:A/B.json"))
        assertEquals("Plan_A_B.json", MarkdownFrontmatterCodec.toNoteFileName("Plan:A/B.md"))
    }
}
