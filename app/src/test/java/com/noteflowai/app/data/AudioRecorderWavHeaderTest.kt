package com.noteflowai.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioRecorderWavHeaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `repairWavHeaderIfNeeded fixes zeroed RIFF and data sizes`() {
        val wav = tempFolder.newFile("orphan.wav")
        val pcmLen = 32_000L // 1s at 16 kHz mono 16-bit
        RandomAccessFile(wav, "rw").use { raf ->
            AudioRecorderHelper.writeWavHeader(raf, 16000, 0L)
            raf.write(ByteArray(pcmLen.toInt()) { 0x11 })
        }

        assertTrue(AudioRecorderHelper.repairWavHeaderIfNeeded(wav))

        RandomAccessFile(wav, "r").use { raf ->
            val header = ByteArray(44)
            raf.readFully(header)
            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
            assertEquals((pcmLen + 36L).toInt(), bb.getInt(4))
            assertEquals(pcmLen.toInt(), bb.getInt(40))
        }
    }

    @Test
    fun `repairWavHeaderIfNeeded rejects tiny header-only files`() {
        val emptyWav = tempFolder.newFile("tiny.wav")
        RandomAccessFile(emptyWav, "rw").use { raf ->
            AudioRecorderHelper.writeWavHeader(raf, 16000, 0L)
        }
        assertFalse(AudioRecorderHelper.repairWavHeaderIfNeeded(emptyWav))
    }
}
