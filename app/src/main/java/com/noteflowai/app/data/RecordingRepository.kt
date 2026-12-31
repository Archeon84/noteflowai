package com.noteflowai.app.data

import android.content.Context
import com.noteflowai.app.data.capture.CaptureJobScheduler
import com.noteflowai.app.data.capture.RawCaptureRepository
import com.noteflowai.app.data.memory.model.SourceType
import com.noteflowai.app.data.memory.repository.SourceSegmentManager
import com.noteflowai.app.data.settings.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class RecordingRepository(private val context: Context) {

    private val recordingsDir = File(context.filesDir, "recordings").also { it.mkdirs() }
    private val stagingDir = File(context.filesDir, "recordings_staging").also { it.mkdirs() }
    private val sidecarStore by lazy { TranscriptSidecarStore(context) }
    private val sourceSegmentManager by lazy { SourceSegmentManager.getInstance(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[/\\\\]"), "_")
                   .replace("..", "_")
                   .take(200)
    }

    private fun isWithinDirectory(file: File, dir: File): Boolean {
        val dirPath = dir.canonicalPath
        val filePath = file.canonicalPath
        return filePath == dirPath || filePath.startsWith(dirPath + File.separator)
    }

    private val _recordingsFlow = MutableStateFlow<List<AudioRecording>>(emptyList())
    val recordingsFlow: StateFlow<List<AudioRecording>> = _recordingsFlow.asStateFlow()

    init {
        recoverOrphanedRecordings()
        refresh()
    }

    /** Returns the durable staging directory for active live/scheduled recordings. */
    fun getStagingDir(): File = stagingDir.also { it.mkdirs() }

    /**
     * Scans durable staging (`filesDir/recordings_staging/`) and legacy
     * cache (`cacheDir/temp_*.wav`) for orphaned WAV recordings left by crashes or
     * process kills, repairs WAV headers, and moves usable clips into `recordings/`.
     */
    fun recoverOrphanedRecordings(): Int {
        var recovered = 0
        val candidates = buildList {
            stagingDir.listFiles()?.filter { it.isFile && it.extension.equals("wav", true) }?.let(::addAll)
            context.cacheDir.listFiles()?.filter {
                it.isFile && it.name.startsWith("temp_") && it.extension.equals("wav", true)
            }?.let(::addAll)
        }
        for (orphan in candidates) {
            if (orphan.length() <= 44L) {
                runCatching { orphan.delete() }
                continue
            }
            val repaired = AudioRecorderHelper.repairWavHeaderIfNeeded(orphan)
            if (!repaired) continue
            val baseName = sanitizeFileName(orphan.name.removePrefix("temp_"))
            var destName = if (baseName.startsWith("recovered_")) baseName else "recovered_$baseName"
            var dest = File(recordingsDir, destName)
            var counter = 1
            while (dest.exists()) {
                val stem = destName.removeSuffix(".wav")
                dest = File(recordingsDir, "${stem}_$counter.wav")
                counter++
            }
            if (!isWithinDirectory(dest, recordingsDir)) continue
            val moved = runCatching {
                if (orphan.renameTo(dest)) {
                    true
                } else {
                    orphan.copyTo(dest, overwrite = false)
                    orphan.delete()
                    true
                }
            }.getOrDefault(false)
            if (moved) {
                recovered++
            }
        }
        return recovered
    }

    fun refresh() {
        val files = recordingsDir.listFiles()?.filter { it.extension == "wav" }?.toTypedArray() ?: emptyArray()
        val dateFormat = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault())
        _recordingsFlow.value = files.sortedByDescending { it.lastModified() }.map { file ->
            val duration = calculateWavDuration(file)
            val epoch = file.lastModified()
            AudioRecording(
                fileName = file.name,
                filePath = file.absolutePath,
                lastModified = dateFormat.format(Date(epoch)),
                fileSize = file.length(),
                durationSeconds = duration,
                lastModifiedEpoch = epoch
            )
        }
    }

    private fun calculateWavDuration(file: File): Int {
        // Try MediaExtractor first (most reliable)
        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            if (extractor.trackCount > 0) {
                val format = extractor.getTrackFormat(0)
                if (format.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                    val durationUs = format.getLong(android.media.MediaFormat.KEY_DURATION)
                    if (durationUs > 0) return (durationUs / 1_000_000).toInt()
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }

        // Fallback: parse WAV header manually (RIFF/WAV chunk sizes are Little-Endian)
        return try {
            if (file.length() < 44) return 0
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(12)
                var byteRate = 0
                var dataSize = 0L
                var foundData = false
                val headerBuf = ByteArray(4)
                while (raf.filePointer + 8 <= raf.length()) {
                    raf.readFully(headerBuf)
                    val chunkId = String(headerBuf, Charsets.US_ASCII)
                    val chunkSize = Integer.reverseBytes(raf.readInt()).toLong() and 0xFFFFFFFFL
                    if (chunkId == "fmt ") {
                        if (chunkSize >= 16) {
                            val fmtBuf = ByteArray(16)
                            raf.readFully(fmtBuf)
                            byteRate = java.nio.ByteBuffer.wrap(fmtBuf, 8, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                            if (chunkSize > 16) raf.seek(raf.filePointer + (chunkSize - 16))
                        } else {
                            raf.seek(raf.filePointer + chunkSize)
                        }
                    } else if (chunkId == "data") {
                        val remaining = (raf.length() - raf.filePointer).coerceAtLeast(0L)
                        dataSize = minOf(chunkSize, remaining)
                        foundData = true
                        break
                    } else {
                        val skip = if (chunkSize % 2L == 1L) chunkSize + 1L else chunkSize
                        raf.seek(raf.filePointer + skip)
                    }
                }
                if (foundData && byteRate > 0) (dataSize.toDouble() / byteRate).toInt() else 0
            }
        } catch (e: Exception) {
            0
        }
    }

    /** Remove a single recording from the in-memory list. */
    private fun removeRecordingFromList(fileName: String) {
        _recordingsFlow.value = _recordingsFlow.value.filter { it.fileName != fileName }
    }

    /**
     * Add a recording to the in-memory list, replacing any existing entry with
     * the same fileName (saveRecording overwrites files in place — a plain
     * append would duplicate re-saved recordings and crash LazyColumn).
     */
    private fun addRecordingToList(recording: AudioRecording) {
        _recordingsFlow.value = listOf(recording) +
                _recordingsFlow.value.filter { it.fileName != recording.fileName }
    }

    suspend fun saveRecording(sourceFile: File, desiredFileName: String) {
        withContext(Dispatchers.IO) {
            val safeName = sanitizeFileName(desiredFileName)
            val dest = File(recordingsDir, safeName)
            if (!isWithinDirectory(dest, recordingsDir)) return@withContext
            sourceFile.copyTo(dest, overwrite = true)
            // Add to in-memory list instead of full disk re-read
            val dateFormat = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault())
            val epoch = dest.lastModified()
            addRecordingToList(AudioRecording(
                fileName = dest.name,
                filePath = dest.absolutePath,
                lastModified = dateFormat.format(Date(epoch)),
                fileSize = dest.length(),
                durationSeconds = calculateWavDuration(dest),
                lastModifiedEpoch = epoch
            ))

            // Phase 1: durable raw capture + WorkManager processing job (non-blocking).
            recordCaptureAndSchedule(dest)
        }
    }

    /**
     * Phase 1 durable capture: record the raw recording and enqueue the processing job behind the
     * source-segments feature flag. Fire-and-forget so control returns immediately after save.
     */
    private fun recordCaptureAndSchedule(dest: File) {
        val fileName = dest.name
        scope.launch {
            try {
                if (!SettingsManager.getInstance(context).enableSourceSegments.first()) return@launch
                val captureRepo = RawCaptureRepository.getInstance(context)
                captureRepo.recordCapture(
                    sourceId = fileName,
                    sourceType = SourceType.AUDIO,
                    title = fileName,
                    audioUri = dest.absolutePath
                )
                // Do NOT enqueue CaptureJobScheduler here — audio has no transcript segments yet.
                // SourceSegmentManager.onTranscriptionSaved() enqueues once segments exist.
            } catch (_: Exception) {
                // Capture recording is best-effort; a failure must not block saving the recording.
            } catch (_: UnsatisfiedLinkError) {
                // Native SQLCipher library is unavailable in JVM unit tests.
            }
        }
    }

    suspend fun deleteRecording(fileName: String) {
        withContext(Dispatchers.IO) {
            val safeName = sanitizeFileName(fileName)
            val file = File(recordingsDir, safeName)
            if (!isWithinDirectory(file, recordingsDir)) return@withContext
            file.delete()
            sidecarStore.delete(safeName)
            removeRecordingFromList(safeName)

            // Personal Memory Layer: cascade delete source segments (non-blocking, behind feature flag)
            sourceSegmentManager.onSourceDeleted(safeName)

            // Phase 1: cancel any pending processing job and drop the raw capture row.
            CaptureJobScheduler.cancel(context, safeName)
            scope.launch {
                runCatching { RawCaptureRepository.getInstance(context).deleteBySourceId(safeName) }
            }
        }
    }

    suspend fun renameRecording(oldName: String, newName: String): Boolean = withContext(Dispatchers.IO) {
        val safeOldName = sanitizeFileName(oldName)
        val trimmedNew = newName.trim()
        if (trimmedNew.isBlank()) return@withContext false
        val cleanNewName = if (trimmedNew.endsWith(".wav")) sanitizeFileName(trimmedNew) else "${sanitizeFileName(trimmedNew)}.wav"
        if (cleanNewName == safeOldName) return@withContext true
        val oldFile = File(recordingsDir, safeOldName)
        val newFile = File(recordingsDir, cleanNewName)
        if (!isWithinDirectory(oldFile, recordingsDir) || !isWithinDirectory(newFile, recordingsDir)) return@withContext false

        if (!oldFile.exists() || newFile.exists()) return@withContext false
        if (!oldFile.renameTo(newFile)) return@withContext false
        runCatching { sidecarStore.rename(safeOldName, cleanNewName) }

        removeRecordingFromList(safeOldName)
        val dateFormat = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault())
        val epoch = newFile.lastModified()
        addRecordingToList(AudioRecording(
            fileName = newFile.name,
            filePath = newFile.absolutePath,
            lastModified = dateFormat.format(Date(epoch)),
            fileSize = newFile.length(),
            durationSeconds = calculateWavDuration(newFile),
            lastModifiedEpoch = epoch
        ))

        CaptureJobScheduler.cancel(context, safeOldName)
        scope.launch {
            runCatching {
                com.noteflowai.app.data.memory.repository.MemoryRepository(context)
                    .renameSourceTx(safeOldName, cleanNewName)
                com.noteflowai.app.data.memory.pipeline.SegmentEmbeddingService
                    .getInstance(context).renameSource(safeOldName, cleanNewName)
            }
        }
        true
    }

    companion object {
        @Volatile
        private var INSTANCE: RecordingRepository? = null

        fun getInstance(context: Context): RecordingRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: RecordingRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}