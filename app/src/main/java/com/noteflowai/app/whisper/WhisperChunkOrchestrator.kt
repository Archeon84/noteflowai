package com.noteflowai.app.whisper

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.noteflowai.app.data.TranscriptionResult
import com.noteflowai.app.data.TranscriptionSegment

/**
 * Orchestrates windowed streaming transcription over long recordings using
 * 5-minute windows with 2-second overlap, tail prompt carry-over, overlap
 * deduplication, no-speech filtering, and progress reporting.
 */
object WhisperChunkOrchestrator {

    const val WINDOW_MS = 300_000L       // 5 minutes
    const val OVERLAP_MS = 2_000L        // 2 seconds
    const val NO_SPEECH_CUTOFF = 0.85f
    private const val TAIL_PROMPT_MAX_CHARS = 150
    private const val LONG_RECORDING_THRESHOLD_MS = 60_000L
    private const val ABORTED_MARKER = "[ABORTED]"

    private val gson = Gson()
    private val segmentListType = object : TypeToken<List<NativeSegment>>() {}.type

    private data class NativeSegment(
        val t0: Long = 0L,
        val t1: Long = 0L,
        val noSpeech: Float = 0f,
        val text: String = ""
    )

    data class WindowSpec(val offsetMs: Long, val durationMs: Long)

    fun computeWindows(
        totalDurationMs: Long,
        windowMs: Long = WINDOW_MS,
        overlapMs: Long = OVERLAP_MS
    ): List<WindowSpec> {
        if (totalDurationMs <= 0L) return emptyList()
        if (totalDurationMs <= windowMs) {
            return listOf(WindowSpec(0L, totalDurationMs))
        }
        val safeOverlap = overlapMs.coerceIn(0L, windowMs / 4L)
        val stride = (windowMs - safeOverlap).coerceAtLeast(1L)
        val windows = mutableListOf<WindowSpec>()
        var offset = 0L
        while (offset < totalDurationMs) {
            val dur = minOf(windowMs, totalDurationMs - offset)
            windows.add(WindowSpec(offset, dur))
            if (offset + dur >= totalDurationMs) break
            offset += stride
        }
        return windows
    }

    fun parseWindowJson(json: String): List<TranscriptionSegment> {
        if (json.isBlank() || !json.trimStart().startsWith("[")) return emptyList()
        val raw: List<NativeSegment> = runCatching {
            gson.fromJson<List<NativeSegment>>(json, segmentListType)
        }.getOrNull().orEmpty()
        return raw.mapNotNull { seg ->
            val text = seg.text.trim()
            if (text.isEmpty() || seg.noSpeech >= NO_SPEECH_CUTOFF) return@mapNotNull null
            val start = seg.t0.coerceAtLeast(0L)
            val end = seg.t1.coerceAtLeast(start)
            val confidence = (1f - seg.noSpeech).coerceIn(0f, 1f)
            TranscriptionSegment(text = text, startMs = start, endMs = end, confidence = confidence)
        }
    }

    fun mergeOverlappingSegments(
        existing: MutableList<TranscriptionSegment>,
        incoming: List<TranscriptionSegment>
    ) {
        for (seg in incoming) {
            val prev = existing.lastOrNull()
            if (prev != null && isDuplicateOverlap(prev, seg)) {
                continue
            }
            existing.add(seg)
        }
    }

    private fun isDuplicateOverlap(prev: TranscriptionSegment, next: TranscriptionSegment): Boolean {
        val overlapTime = next.startMs <= prev.endMs + 500L
        if (!overlapTime) return false
        val a = normalize(prev.text)
        val b = normalize(next.text)
        if (a.isEmpty() || b.isEmpty()) return false
        return a == b || (b.length >= 8 && a.endsWith(b)) || (a.length >= 8 && b.startsWith(a) && next.endMs <= prev.endMs + 1000L)
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    fun buildTailPrompt(basePrompt: String, segments: List<TranscriptionSegment>): String {
        val recent = segments.takeLast(3).joinToString(" ") { it.text }.trim()
        if (recent.isEmpty()) return basePrompt
        val tail = if (recent.length > TAIL_PROMPT_MAX_CHARS) {
            val cut = recent.length - TAIL_PROMPT_MAX_CHARS
            val space = recent.indexOf(' ', cut)
            if (space in cut until recent.length) recent.substring(space + 1) else recent.substring(cut)
        } else {
            recent
        }
        return if (basePrompt.isBlank()) tail else "$basePrompt $tail".takeLast(300)
    }

    fun formatTimestampedText(
        segments: List<TranscriptionSegment>,
        totalDurationMs: Long
    ): String {
        if (segments.isEmpty()) return ""
        val distinctSpeakers = segments.mapNotNull { it.speaker?.takeIf(String::isNotBlank) }.distinct()
        if (distinctSpeakers.size > 1) {
            val turns = mutableListOf<String>()
            var currentSpeaker = segments.first().speaker ?: "Speaker 1"
            var turnStartMs = segments.first().startMs
            val buf = StringBuilder()

            fun flushTurn() {
                val text = buf.toString().trim()
                if (text.isNotEmpty()) {
                    val totalSec = turnStartMs / 1000L
                    val mm = totalSec / 60L
                    val ss = totalSec % 60L
                    turns.add("**$currentSpeaker** [${"%02d:%02d".format(mm, ss)}]\n$text")
                }
                buf.clear()
            }

            for (seg in segments) {
                val spk = seg.speaker?.takeIf(String::isNotBlank) ?: currentSpeaker
                if (spk != currentSpeaker && buf.isNotEmpty()) {
                    flushTurn()
                    currentSpeaker = spk
                    turnStartMs = seg.startMs
                } else if (buf.isEmpty()) {
                    currentSpeaker = spk
                    turnStartMs = seg.startMs
                }
                val chunk = seg.text.trim()
                if (chunk.isNotEmpty()) {
                    if (buf.isNotEmpty()) buf.append(' ')
                    buf.append(chunk)
                }
            }
            flushTurn()
            return turns.joinToString("\n\n")
        }

        if (totalDurationMs <= LONG_RECORDING_THRESHOLD_MS) {
            return segments.joinToString(" ") { it.text.trim() }.trim()
        }
        return segments.joinToString("\n") { seg ->
            val totalSec = seg.startMs / 1000L
            val mm = totalSec / 60L
            val ss = totalSec % 60L
            "[${"%02d:%02d".format(mm, ss)}] ${seg.text.trim()}"
        }
    }

    /**
     * Transcribe a WAV file in streaming windows. Accepts a `transcribeWindow` lambda
     * so unit tests can run without native JNI.
     */
    fun transcribeWindowed(
        totalDurationMs: Long,
        basePrompt: String,
        language: String?,
        engine: String = "whisper_cpp",
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        transcribeWindow: (offsetMs: Long, durationMs: Long, prompt: String) -> String
    ): TranscriptionResult {
        val windows = computeWindows(totalDurationMs)
        if (windows.isEmpty()) {
            onProgress(1f)
            return TranscriptionResult("", emptyList(), engine, language)
        }

        val merged = mutableListOf<TranscriptionSegment>()
        var currentPrompt = basePrompt
        for ((idx, win) in windows.withIndex()) {
            if (isCancelled()) {
                return TranscriptionResult("[Transcription stopped]", merged, engine, language)
            }
            val raw = transcribeWindow(win.offsetMs, win.durationMs, currentPrompt)
            if (raw == ABORTED_MARKER || isCancelled()) {
                return TranscriptionResult("[Transcription stopped]", merged, engine, language)
            }
            if (raw.startsWith("[Error:")) {
                return TranscriptionResult(raw, merged, engine, language)
            }
            val parsed = parseWindowJson(raw)
            mergeOverlappingSegments(merged, parsed)
            if (merged.isNotEmpty()) {
                currentPrompt = buildTailPrompt(basePrompt, merged)
            }
            onProgress((idx + 1).toFloat() / windows.size.toFloat())
        }

        val formatted = formatTimestampedText(merged, totalDurationMs)
        return TranscriptionResult(formatted, merged, engine, language)
    }

    fun transcribeWithBridge(
        bridge: WhisperBridge,
        audioFilePath: String,
        language: String,
        transcribe: Boolean,
        initialPrompt: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {}
    ): TranscriptionResult {
        val totalDurationMs = bridge.getWavDurationMs(audioFilePath)
        if (totalDurationMs <= 0L) {
            val fallback = bridge.transcribe(audioFilePath, language, transcribe, initialPrompt)
            onProgress(1f)
            return TranscriptionResult(fallback, emptyList(), "whisper_cpp", language.ifBlank { null })
        }
        return transcribeWindowed(
            totalDurationMs = totalDurationMs,
            basePrompt = initialPrompt,
            language = language.ifBlank { null },
            engine = "whisper_cpp",
            isCancelled = isCancelled,
            onProgress = onProgress
        ) { offsetMs, durationMs, prompt ->
            bridge.transcribeWindowWithTimestamps(
                audioFilePath = audioFilePath,
                language = language,
                transcribe = transcribe,
                initialPrompt = prompt,
                offsetMs = offsetMs,
                durationMs = durationMs
            )
        }
    }
}
