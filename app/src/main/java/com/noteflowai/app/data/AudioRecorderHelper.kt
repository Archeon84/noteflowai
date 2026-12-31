package com.noteflowai.app.data

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Records audio from the microphone and writes a crash-safe valid WAV file.
 * Supports configurable sample rates, periodic header flushing, safe hardware
 * pause/resume, and real-time chunk streaming.
 */
class AudioRecorderHelper {

    companion object {
        private const val WAV_HEADER_SIZE = 44L
        private const val FLUSH_INTERVAL_BYTES = 160_000L // ~5s at 16 kHz mono 16-bit PCM

        fun buildWavHeaderBytes(sampleRate: Int, totalAudioLen: Long): ByteArray {
            val safeAudioLen = totalAudioLen.coerceIn(0L, 0xFFFFFFFFL - 36L)
            val totalDataLen = safeAudioLen + 36L
            val byteRate = sampleRate * 2L
            val channels = 1
            val bitsPerSample = 16

            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
            header.putInt(totalDataLen.toInt())
            header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
            header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
            header.putInt(16)
            header.putShort(1.toShort())
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate.toInt())
            header.putShort((channels * bitsPerSample / 8).toShort())
            header.putShort(bitsPerSample.toShort())
            header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
            header.putInt(safeAudioLen.toInt())
            return header.array()
        }

        fun writeWavHeader(raf: RandomAccessFile, sampleRate: Int, totalAudioLen: Long) {
            raf.seek(0L)
            raf.write(buildWavHeaderBytes(sampleRate, totalAudioLen))
        }

        /**
         * Validates and repairs RIFF/WAVE header chunk sizes on an orphaned or
         * crash-interrupted recording file so it matches `file.length() - 44L`.
         * Returns true if the file is a usable WAV (> 44 bytes).
         */
        fun repairWavHeaderIfNeeded(file: File, defaultSampleRate: Int = 16000): Boolean {
            if (!file.exists() || file.length() <= WAV_HEADER_SIZE) return false
            return runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    val actualLen = raf.length()
                    val expectedDataLen = (actualLen - WAV_HEADER_SIZE).coerceAtLeast(0L)
                    if (expectedDataLen <= 0L) return@use false

                    val sig = ByteArray(12)
                    raf.seek(0L)
                    val read = raf.read(sig)
                    val isRiffWave = read == 12 &&
                        String(sig, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                        String(sig, 8, 4, Charsets.US_ASCII) == "WAVE"

                    if (!isRiffWave) {
                        writeWavHeader(raf, defaultSampleRate, expectedDataLen)
                        raf.channel.force(false)
                        return@use true
                    }

                    val riffSize = readLeUInt(raf, 4L)
                    val dataIdBuf = ByteArray(4)
                    raf.seek(36L)
                    val dataIdRead = raf.read(dataIdBuf)
                    val isStandardDataOffset = dataIdRead == 4 &&
                        String(dataIdBuf, Charsets.US_ASCII) == "data"
                    val dataSize = if (isStandardDataOffset) readLeUInt(raf, 40L) else expectedDataLen

                    val expectedRiffSize = expectedDataLen + 36L
                    if (riffSize != expectedRiffSize || (isStandardDataOffset && dataSize != expectedDataLen)) {
                        val channel = raf.channel
                        patchHeaderSizes(channel, expectedDataLen)
                        channel.force(false)
                    }
                    true
                }
            }.getOrDefault(false)
        }

        private fun readLeUInt(raf: RandomAccessFile, pos: Long): Long {
            val buf = ByteArray(4)
            raf.seek(pos)
            if (raf.read(buf) != 4) return -1L
            return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        }

        private fun patchHeaderSizes(channel: FileChannel, totalAudioLen: Long) {
            val safeAudioLen = totalAudioLen.coerceIn(0L, 0xFFFFFFFFL - 36L)
            val totalDataLen = safeAudioLen + 36L
            val riffBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(totalDataLen.toInt())
            riffBuf.flip()
            channel.write(riffBuf, 4L)
            val dataBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(safeAudioLen.toInt())
            dataBuf.flip()
            channel.write(dataBuf, 40L)
        }
    }

    private var audioRecord: AudioRecord? = null
    @Volatile private var isRecording = false
    @Volatile private var isPaused = false

    /**
     * How long (ms) to keep draining the microphone after [stopRecording] is
     * requested. A fresh AudioRecord fills its buffer with warm-up zeros that
     * the first blocking read returns immediately; if the stop races with the
     * start (as it can for push-to-talk, where finger-down and finger-up are
     * close together), the loop can exit after that single zero buffer and
     * capture none of the user's actual speech. Draining for this grace period
     * after stop guarantees the blocking reads pull real audio from the end of
     * the hold before the WAV is finalized.
     */
    private var stopGraceMs = 400L

    /** Whether the current session should keep draining after stop. */
    @Volatile private var drainAfterStop = false
    
    private var currentSampleRate = 16000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    fun setQuality(qualityIndex: Int) {
        currentSampleRate = when(qualityIndex) {
            0 -> 8000
            1 -> 16000
            2 -> 44100
            else -> 16000
        }
    }

    suspend fun startRecording(outputFile: File, onChunkRead: ((ByteArray) -> Unit)? = null) {
        withContext(Dispatchers.IO) {
            drainAfterStop = false // reset each session
            val minBufferSize = AudioRecord.getMinBufferSize(currentSampleRate, channelConfig, audioFormat)
            if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
                throw IllegalStateException("Invalid buffer size")
            }
            
            val bufferSize = minBufferSize * 2

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                currentSampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = null
                throw IllegalStateException("AudioRecord failed to initialize")
            }

            audioRecord?.startRecording()
            isRecording = true
            isPaused = false
            var pausedHardware = false
            var totalAudioLen = 0L
            var bytesSinceFlush = 0L
            outputFile.parentFile?.mkdirs()

            try {
                RandomAccessFile(outputFile, "rw").use { raf ->
                    val channel = raf.channel
                    raf.setLength(0L)
                    writeWavHeader(raf, currentSampleRate, 0L)
                    channel.force(false)

                    val buffer = ByteArray(minBufferSize)
                    var drainDeadline = 0L
                    var drainStarted = false

                    try {
                        while (true) {
                            if (isPaused) {
                                if (!pausedHardware) {
                                    runCatching {
                                        if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                            audioRecord?.stop()
                                        }
                                    }
                                    patchHeaderSizes(channel, totalAudioLen)
                                    channel.force(false)
                                    pausedHardware = true
                                }
                                delay(100)
                            } else {
                                if (pausedHardware && isRecording) {
                                    runCatching { audioRecord?.startRecording() }
                                    pausedHardware = false
                                }
                                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                                if (read > 0) {
                                    val chunk = buffer.copyOf(read)
                                    raf.write(chunk)
                                    onChunkRead?.invoke(chunk)
                                    totalAudioLen += read
                                    bytesSinceFlush += read
                                    if (bytesSinceFlush >= FLUSH_INTERVAL_BYTES) {
                                        patchHeaderSizes(channel, totalAudioLen)
                                        channel.force(false)
                                        bytesSinceFlush = 0L
                                    }
                                } else if (read < 0) {
                                    break
                                }
                            }

                            // Once stop is requested, keep draining for a fixed grace
                            // window so the blocking reads pull the last stretch of
                            // real audio (fresh mic buffers start with zeros and the
                            // first read can race ahead of actual speech).
                            if (!isRecording && !drainStarted) {
                                drainStarted = true
                                drainDeadline = System.currentTimeMillis() + stopGraceMs
                            }
                            if (!isRecording) {
                                if (!drainAfterStop || pausedHardware || System.currentTimeMillis() >= drainDeadline) {
                                    break
                                }
                            }
                        }
                    } finally {
                        // Always leave a valid header and flushed metadata even on cancellation or crash.
                        runCatching {
                            patchHeaderSizes(channel, totalAudioLen)
                            channel.force(false)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                throw e
            } finally {
                cleanup()
            }
        }
    }

    /**
     * Enable draining the mic for [stopGraceMs] after [stopRecording] before the
     * WAV is finalized. Use for short push-to-talk clips where the start/stop
     * race can otherwise capture only the mic's initial zero-filled buffer.
     */
    fun setDrainAfterStop(enabled: Boolean) { drainAfterStop = enabled }

    fun pauseRecording() { isPaused = true }
    fun resumeRecording() { isPaused = false }
    fun stopRecording() { isRecording = false }

    private fun cleanup() {
        try {
            if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                audioRecord?.stop()
            }
            audioRecord?.release()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        audioRecord = null
    }
}
