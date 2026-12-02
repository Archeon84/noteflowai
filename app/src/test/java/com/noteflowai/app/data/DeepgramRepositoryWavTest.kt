package com.noteflowai.app.data

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeepgramRepositoryWavTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildFmtChunk(sampleRate: Int = 16000, channels: Short = 1, bitsPerSample: Short = 16): ByteArray {
        val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(channels)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * (bitsPerSample / 8))
        buf.putShort((channels * (bitsPerSample / 8)).toShort())
        buf.putShort(bitsPerSample)
        return buf.array()
    }

    private fun wrapRiff(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + body.size).array())
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write(body)
        return out.toByteArray()
    }

    @Test(timeout = 2000)
    fun preprocessWav_negativeChunkSizeDoesNotInfiniteLoop() {
        val body = ByteArrayOutputStream().apply {
            write(buildFmtChunk())
            write("JUNK".toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(-8).array())
        }.toByteArray()

        val wav = tempFolder.newFile("loop.wav").apply { writeBytes(wrapRiff(body)) }
        val result = DeepgramRepository().preprocessWav(wav)
        assertNull(result)
    }

    @Test
    fun preprocessWav_oversizedDataChunkClampsSafelyWithoutOom() {
        val body = ByteArrayOutputStream().apply {
            write(buildFmtChunk())
            write("data".toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0x70000000).array())
            write(byteArrayOf(0, 0, 0, 0))
        }.toByteArray()

        val wav = tempFolder.newFile("oom.wav").apply { writeBytes(wrapRiff(body)) }
        val result = DeepgramRepository().preprocessWav(wav)
        assertNull(result)
    }

    @Test
    fun preprocessWav_oddDataSizeDoesNotThrow() {
        val body = ByteArrayOutputStream().apply {
            write(buildFmtChunk())
            write("data".toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(5).array())
            write(byteArrayOf(0x00, 0x10, 0x00, 0x20, 0x01))
        }.toByteArray()

        val wav = tempFolder.newFile("odd.wav").apply { writeBytes(wrapRiff(body)) }
        val result = DeepgramRepository().preprocessWav(wav)
        result?.delete()
        // Completing without IndexOutOfBoundsException is the invariant
        assertTrue(true)
    }

    @Test
    fun preprocessWav_validAudioTrimsLeadingAndTrailingSilence() {
        val totalSamples = 16000 // 1 second at 16kHz
        val pcm = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val sample: Short = if (i in 4000..8000) 5000 else 0
            pcm.putShort(sample)
        }
        val pcmBytes = pcm.array()
        val body = ByteArrayOutputStream().apply {
            write(buildFmtChunk())
            write("data".toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pcmBytes.size).array())
            write(pcmBytes)
        }.toByteArray()

        val wav = tempFolder.newFile("valid.wav").apply { writeBytes(wrapRiff(body)) }
        val out: File? = DeepgramRepository().preprocessWav(wav)
        assertNotNull(out)
        assertTrue(out!!.exists() && out.length() < wav.length())
        out.delete()
    }
}
