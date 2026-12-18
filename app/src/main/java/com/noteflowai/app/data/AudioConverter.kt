package com.noteflowai.app.data

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Converts MP3/OGG/AAC/FLAC audio files to 16kHz mono 16-bit PCM WAV
 * using Android's built-in MediaCodec (no FFmpeg needed).
 */
object AudioConverter {

    /**
     * Convert any audio file to 16kHz mono WAV suitable for whisper.cpp,
     * streaming decoded PCM chunks directly to disk with bounded heap usage.
     */
    fun toWav(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        val targetRate = 16000
        val targetChannels = 1
        var totalWrittenBytes = 0L

        try {
            extractor.setDataSource(inputFile.absolutePath)
            if (extractor.trackCount == 0) return false

            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = trackFormat
                    break
                }
            }

            if (audioTrackIndex < 0 || format == null) return false
            extractor.selectTrack(audioTrackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var postEosTimeouts = 0
            var srcPhase = 0.0
            var rawChunk = ByteArray(0)
            var monoSamples = ShortArray(0)
            var outBytes = ByteArray(0)

            FileOutputStream(outputFile).use { fos ->
                fos.write(ByteArray(44)) // WAV header placeholder

                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)!!
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outputIndex >= 0 -> {
                            postEosTimeouts = 0
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }

                            if (bufferInfo.size > 0 && channels > 0 && sampleRate > 0) {
                                val outputBuffer = codec.getOutputBuffer(outputIndex)!!
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                if (rawChunk.size < bufferInfo.size) {
                                    rawChunk = ByteArray(bufferInfo.size)
                                }
                                outputBuffer.get(rawChunk, 0, bufferInfo.size)

                                val frameBytes = channels * 2
                                val frames = bufferInfo.size / frameBytes
                                if (frames > 0) {
                                    if (monoSamples.size < frames) {
                                        monoSamples = ShortArray(frames)
                                    }
                                    val inBuf = ByteBuffer.wrap(rawChunk, 0, frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
                                    for (f in 0 until frames) {
                                        if (channels == 1) {
                                            monoSamples[f] = inBuf.getShort(f * 2)
                                        } else {
                                            var sum = 0
                                            val baseByte = f * frameBytes
                                            for (c in 0 until channels) {
                                                sum += inBuf.getShort(baseByte + c * 2).toInt()
                                            }
                                            monoSamples[f] = (sum / channels)
                                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                                .toShort()
                                        }
                                    }

                                    if (sampleRate == targetRate) {
                                        val neededBytes = frames * 2
                                        if (outBytes.size < neededBytes) outBytes = ByteArray(neededBytes)
                                        for (f in 0 until frames) {
                                            val s = monoSamples[f].toInt()
                                            outBytes[f * 2] = (s and 0xFF).toByte()
                                            outBytes[f * 2 + 1] = (s shr 8).toByte()
                                        }
                                        fos.write(outBytes, 0, neededBytes)
                                        totalWrittenBytes += neededBytes
                                    } else {
                                        val step = sampleRate.toDouble() / targetRate
                                        var outCount = 0
                                        var phase = srcPhase
                                        val maxOut = kotlin.math.ceil(frames / step).toInt() + 2
                                        val neededCap = maxOut * 2
                                        if (outBytes.size < neededCap) outBytes = ByteArray(neededCap)
                                        while (phase < frames) {
                                            val idx = phase.toInt().coerceIn(0, frames - 1)
                                            val s = monoSamples[idx].toInt()
                                            outBytes[outCount * 2] = (s and 0xFF).toByte()
                                            outBytes[outCount * 2 + 1] = (s shr 8).toByte()
                                            outCount++
                                            phase += step
                                        }
                                        srcPhase = phase - frames
                                        if (outCount > 0) {
                                            val bytesWritten = outCount * 2
                                            fos.write(outBytes, 0, bytesWritten)
                                            totalWrittenBytes += bytesWritten
                                        }
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                            postEosTimeouts++
                            if (postEosTimeouts > 200) {
                                outputDone = true
                            }
                        }
                    }
                }
            }

            if (totalWrittenBytes <= 0L || channels <= 0 || sampleRate <= 0) {
                outputFile.delete()
                return false
            }

            writeWavHeader(outputFile, totalWrittenBytes, targetRate, targetChannels)
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            outputFile.delete()
            return false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun writeWavHeader(file: File, totalDataLen: Long, sampleRate: Int, channels: Int) {
        val clampedDataLen = totalDataLen.coerceAtMost(Int.MAX_VALUE.toLong() - 36L).toInt()
        val byteRate = sampleRate * channels * 2
        val bitsPerSample = 16

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        header.putInt(clampedDataLen + 36)
        header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * bitsPerSample / 8).toShort())
        header.putShort(bitsPerSample.toShort())
        header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        header.putInt(clampedDataLen)

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header.array())
        }
    }
}
