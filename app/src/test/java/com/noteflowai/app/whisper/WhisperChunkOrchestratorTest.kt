package com.noteflowai.app.whisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhisperChunkOrchestratorTest {

    @Test
    fun `computeWindows splits long audio into 5-min overlapping windows`() {
        val windows = WhisperChunkOrchestrator.computeWindows(totalDurationMs = 700_000L)
        assertEquals(3, windows.size)
        assertEquals(0L, windows[0].offsetMs)
        assertEquals(300_000L, windows[0].durationMs)
        assertEquals(298_000L, windows[1].offsetMs)
        assertEquals(300_000L, windows[1].durationMs)
        assertEquals(596_000L, windows[2].offsetMs)
        assertEquals(104_000L, windows[2].durationMs)
    }

    @Test
    fun `parseWindowJson filters high noSpeech segments`() {
        val json = """
            [
              {"t0":0,"t1":2500,"noSpeech":0.12,"text":"We ship on Friday."},
              {"t0":2500,"t1":4000,"noSpeech":0.92,"text":"[Music]"}
            ]
        """.trimIndent()
        val segments = WhisperChunkOrchestrator.parseWindowJson(json)
        assertEquals(1, segments.size)
        assertEquals("We ship on Friday.", segments[0].text)
        assertEquals(0L, segments[0].startMs)
        assertEquals(2500L, segments[0].endMs)
    }

    @Test
    fun `transcribeWindowed deduplicates overlap carries prompt and reports progress`() {
        val prompts = mutableListOf<String>()
        val progress = mutableListOf<Float>()
        val result = WhisperChunkOrchestrator.transcribeWindowed(
            totalDurationMs = 310_000L,
            basePrompt = "Meeting transcript.",
            language = "en",
            onProgress = { progress.add(it) }
        ) { offsetMs, _, prompt ->
            prompts.add(prompt)
            if (offsetMs == 0L) {
                """[{"t0":298000,"t1":300000,"noSpeech":0.1,"text":"Budget is approved for Q4."}]"""
            } else {
                """[
                    {"t0":298100,"t1":300100,"noSpeech":0.1,"text":"Budget is approved for Q4."},
                    {"t0":300200,"t1":305000,"noSpeech":0.1,"text":"Next item is hiring."}
                ]"""
            }
        }

        assertEquals(2, prompts.size)
        assertTrue("Second window prompt should carry tail text", prompts[1].contains("Budget is approved"))
        assertEquals(2, result.segments.size)
        assertTrue(result.formattedText.contains("[04:58] Budget is approved for Q4."))
        assertTrue(result.formattedText.contains("[05:00] Next item is hiring."))
        assertEquals(listOf(0.5f, 1.0f), progress)
    }

    @Test
    fun `transcribeWindowed stops cleanly on ABORTED marker`() {
        val result = WhisperChunkOrchestrator.transcribeWindowed(
            totalDurationMs = 600_000L,
            basePrompt = "",
            language = "en"
        ) { _, _, _ -> "[ABORTED]" }
        assertEquals("[Transcription stopped]", result.formattedText)
    }
}
