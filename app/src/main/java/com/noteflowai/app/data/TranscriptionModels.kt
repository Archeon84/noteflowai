package com.noteflowai.app.data

/**
 * A timestamped (and optionally speaker-diarized) utterance emitted by Deepgram or Whisper.
 */
data class TranscriptionSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val speaker: String? = null,
    val confidence: Float? = null
)

/**
 * Full transcription output preserving both user-facing formatted text and
 * structured utterance segments for memory extraction and timestamped recall.
 */
data class TranscriptionResult(
    val formattedText: String,
    val segments: List<TranscriptionSegment> = emptyList(),
    val engine: String = "whisper_cpp",
    val language: String? = null
)
