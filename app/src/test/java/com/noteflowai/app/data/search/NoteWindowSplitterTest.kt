package com.noteflowai.app.data.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteWindowSplitterTest {

    @Test
    fun `blank and short texts`() {
        assertTrue(splitNoteWindows("").isEmpty())
        assertTrue(splitNoteWindows("   ").isEmpty())
        val single = splitNoteWindows("short note")
        assertEquals(1, single.size)
        assertEquals("short note", single.first().text)
    }

    @Test
    fun `long text splits into bounded windows with overlap`() {
        // ~6000 chars of paragraph text with default 2400-char windows.
        val para = "Lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod. "
        val text = (para.repeat(20) + "\n\n").repeat(4).trim()
        val windows = splitNoteWindows(text)
        assertTrue("expected 3+ windows, got ${windows.size}", windows.size >= 3)
        windows.forEach { assertTrue("window over budget: ${it.text.length}", it.text.length <= 2400) }
        // Overlap: tail of window N recurs at the head of window N+1.
        val tail = windows[0].text.takeLast(320)
        assertTrue(windows[1].text.contains(tail.take(60)))
        // Order metadata consistent.
        windows.forEachIndexed { i, w ->
            assertEquals(i, w.index)
            assertEquals(windows.size, w.total)
        }
        // Full coverage: every long word of the source appears in some window.
        val vocab = text.split(Regex("\\s+")).filter { it.length > 8 }.toSet()
        val covered = windows.flatMap { it.text.split(Regex("\\s+")) }.toSet()
        assertTrue(covered.containsAll(vocab))
    }

    @Test
    fun `rankWindows orders by cosine and takes max over slices`() {
        val query = floatArrayOf(1f, 0f)
        val ranked = rankWindows(
            query,
            listOf(
                listOf(floatArrayOf(0f, 1f)), // orthogonal -> 0
                listOf(floatArrayOf(0f, 1f), floatArrayOf(1f, 0f)) // max -> 1
            )
        )
        assertEquals(listOf(1, 0), ranked)
    }

    @Test
    fun `rankWindows handles empty vectors`() {
        assertEquals(listOf(0), rankWindows(floatArrayOf(1f), listOf(emptyList())))
        assertEquals(emptyList<Int>(), rankWindows(floatArrayOf(1f), emptyList()))
    }

    @Test
    fun `heading aware splitting injects title and section breadcrumbs`() {
        val md = """
            # Family Info
            ## Birthdays
            Muhammad Hamizan Hakimi was born on 3 May 2008. ${"Details about celebration plans. ".repeat(15)}

            ## Travel Plans
            Flight to Kuching departs on 14 December 2026. ${"Itinerary and hotel details here. ".repeat(15)}
        """.trimIndent()

        val windows = splitNoteWindows(md, windowChars = 800, overlapChars = 100, noteTitle = "Personal Notes")
        assertEquals(2, windows.size)
        assertTrue(windows[0].text.startsWith("Title: Personal Notes | Section: Family Info > Birthdays"))
        assertTrue(windows[1].text.startsWith("Title: Personal Notes | Section: Family Info > Travel Plans"))
        windows.forEach { assertTrue(it.text.length <= 800) }
    }

    @Test
    fun `tiny markdown sections merge into adjacent windows`() {
        val md = """
            ## Short A
            Tiny line A.

            ## Short B
            Tiny line B.
        """.trimIndent()

        val windows = splitNoteWindows(md, windowChars = 1000, overlapChars = 100, minSectionChars = 350)
        assertEquals(1, windows.size)
        assertTrue(windows[0].text.contains("Tiny line A."))
        assertTrue(windows[0].text.contains("Tiny line B."))
    }

    @Test
    fun `splitIntoSentenceSubWindows bounds slices and preserves middle facts`() {
        val sentences = (1..12).map { i ->
            if (i == 6) "Critical middle fact: passport renewal appointment is on 19 May 2026."
            else "Filler sentence number $i with enough detail to exceed small budgets cleanly."
        }
        val parentWindow = sentences.joinToString(" ")
        val subs = splitIntoSentenceSubWindows(parentWindow, maxSubChars = 260, maxSubWindows = 6)

        assertTrue("Expected multiple sub-windows, got ${subs.size}", subs.size in 2..6)
        subs.forEach { assertTrue("Sub-window too long: ${it.length}", it.length <= 260) }
        assertTrue(
            "Middle sentence must be represented in sub-windows",
            subs.any { it.contains("19 May 2026") }
        )
    }
}
