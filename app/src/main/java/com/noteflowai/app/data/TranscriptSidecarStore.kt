package com.noteflowai.app.data

import android.content.Context
import com.google.gson.Gson
import com.noteflowai.app.security.EncryptedFileStore
import java.io.File

data class TranscriptSidecar(
    val recordingFileName: String,
    val formattedText: String,
    val segments: List<TranscriptionSegment> = emptyList(),
    val engine: String = "whisper_cpp",
    val language: String? = null,
    val transcribedAtEpoch: Long = System.currentTimeMillis()
)

/**
 * Stores encrypted transcript sidecars alongside WAV recordings under
 * `filesDir/recordings/<base>.transcript.json`.
 */
class TranscriptSidecarStore(context: Context) {

    private val recordingsDir = File(context.applicationContext.filesDir, "recordings").also { it.mkdirs() }
    private val gson = Gson()

    private fun sanitizeBaseName(recordingFileName: String): String {
        val sanitized = recordingFileName
            .replace(Regex("[/\\\\]"), "_")
            .replace("..", "_")
            .take(200)
        return sanitized.removeSuffix(".wav")
    }

    private fun isWithinDirectory(file: File, dir: File): Boolean {
        val dirPath = dir.canonicalPath
        val filePath = file.canonicalPath
        return filePath == dirPath || filePath.startsWith(dirPath + File.separator)
    }

    private fun sidecarFile(recordingFileName: String): File? {
        val base = sanitizeBaseName(recordingFileName)
        if (base.isBlank()) return null
        val file = File(recordingsDir, "$base.transcript.json")
        return if (isWithinDirectory(file, recordingsDir)) file else null
    }

    fun save(sidecar: TranscriptSidecar): Boolean {
        val file = sidecarFile(sidecar.recordingFileName) ?: return false
        return runCatching {
            EncryptedFileStore.writeText(file, gson.toJson(sidecar))
        }.getOrDefault(false)
    }

    fun load(recordingFileName: String): TranscriptSidecar? {
        val file = sidecarFile(recordingFileName) ?: return null
        if (!file.exists()) return null
        return runCatching {
            val raw = EncryptedFileStore.readText(file)
            gson.fromJson(raw, TranscriptSidecar::class.java)
        }.getOrNull()
    }

    fun exists(recordingFileName: String): Boolean {
        val file = sidecarFile(recordingFileName) ?: return false
        return file.exists() && file.length() > 0L
    }

    fun delete(recordingFileName: String): Boolean {
        val file = sidecarFile(recordingFileName) ?: return false
        return if (file.exists()) file.delete() else false
    }

    fun rename(oldRecordingFileName: String, newRecordingFileName: String): Boolean {
        val oldFile = sidecarFile(oldRecordingFileName) ?: return false
        val newFile = sidecarFile(newRecordingFileName) ?: return false
        if (!oldFile.exists()) return false
        val existing = load(oldRecordingFileName) ?: return false
        val updated = existing.copy(recordingFileName = newRecordingFileName)
        val saved = save(updated)
        if (saved && oldFile.canonicalPath != newFile.canonicalPath) {
            oldFile.delete()
        }
        return saved
    }
}
