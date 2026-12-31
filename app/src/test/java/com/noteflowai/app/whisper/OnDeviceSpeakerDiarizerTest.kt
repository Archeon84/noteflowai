package com.noteflowai.app.whisper

import com.noteflowai.app.data.TranscriptionSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class OnDeviceSpeakerDiarizerTest {

    private fun synthesizeVoice(
        baseHz: Double,
        durationSec: Double,
        sampleRate: Int = 16_000,
        harmonicBoost: Double = 0.5
    ): ShortArray {
        val count = (durationSec * sampleRate).toInt()
        return ShortArray(count) { i ->
            val t = i.toDouble() / sampleRate
            // Rich harmonic voice-like signal with gentle amplitude modulation
            val env = 0.7 + 0.3 * sin(2.0 * PI * 3.0 * t)
            val s = (
                sin(2.0 * PI * baseHz * t) * 0.55 +
                    sin(2.0 * PI * baseHz * 2.0 * t) * 0.25 * harmonicBoost +
                    sin(2.0 * PI * baseHz * 3.0 * t) * 0.15 * harmonicBoost +
                    sin(2.0 * PI * baseHz * 5.0 * t) * 0.08 * (1.0 - harmonicBoost * 0.3)
                ) * env
            (s * 16_000).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun writeWavWithExtraChunk(file: File, pcm: ShortArray, sampleRate: Int = 16_000) {
        val junkPayload = ByteArray(18) { 0x5A } // Non-44-byte header test
        val dataBytes = ByteArray(pcm.size * 2)
        val dataBuf = ByteBuffer.wrap(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { dataBuf.putShort(it) }

        val riffSize = 4 + (8 + 16) + (8 + junkPayload.size) + (8 + dataBytes.size)
        val baos = ByteArrayOutputStream()
        fun writeAscii(s: String) = baos.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) = baos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun writeShortLE(v: Int) = baos.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())

        writeAscii("RIFF")
        writeIntLE(riffSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(16)
        writeShortLE(1) // PCM
        writeShortLE(1) // mono
        writeIntLE(sampleRate)
        writeIntLE(sampleRate * 2)
        writeShortLE(2)
        writeShortLE(16)
        writeAscii("JUNK")
        writeIntLE(junkPayload.size)
        baos.write(junkPayload)
        writeAscii("data")
        writeIntLE(dataBytes.size)
        baos.write(dataBytes)

        file.writeBytes(baos.toByteArray())
    }

    @Test
    fun diarizeWavFile_handlesExtraRiffChunkAndSeparatesTwoDistinctSpeakers() {
        val spkA1 = synthesizeVoice(115.0, 2.0, harmonicBoost = 0.2)
        val spkB1 = synthesizeVoice(245.0, 2.0, harmonicBoost = 0.9)
        val spkA2 = synthesizeVoice(118.0, 2.0, harmonicBoost = 0.22)
        val spkB2 = synthesizeVoice(240.0, 2.0, harmonicBoost = 0.88)

        val combined = ShortArray(spkA1.size + spkB1.size + spkA2.size + spkB2.size)
        var off = 0
        for (part in listOf(spkA1, spkB1, spkA2, spkB2)) {
            part.copyInto(combined, off)
            off += part.size
        }

        val wav = File.createTempFile("diarize_two_", ".wav")
        try {
            writeWavWithExtraChunk(wav, combined)
            val sliced = OnDeviceSpeakerDiarizer.readWavSegmentSamples(wav, 2000L, 4000L)
            assertNotNull("Expected streaming reader to skip JUNK chunk", sliced)
            assertEquals(16_000, sliced!!.second)

            val segments = listOf(
                TranscriptionSegment("Good morning everyone.", 0L, 2000L),
                TranscriptionSegment("Thanks, ready to review the numbers.", 2000L, 4000L),
                TranscriptionSegment("Let's start with revenue.", 4000L, 6000L),
                TranscriptionSegment("Revenue grew twenty percent.", 6000L, 8000L)
            )
            val diarized = OnDeviceSpeakerDiarizer.diarizeWavFile(wav, segments)
            assertEquals("Speaker 1", diarized[0].speaker)
            assertEquals("Speaker 2", diarized[1].speaker)
            assertEquals("Speaker 1", diarized[2].speaker)
            assertEquals("Speaker 2", diarized[3].speaker)

            val formatted = WhisperChunkOrchestrator.formatTimestampedText(diarized, 8000L)
            assertTrue(formatted.contains("**Speaker 1** [00:00]"))
            assertTrue(formatted.contains("**Speaker 2** [00:02]"))
        } finally {
            wav.delete()
        }
    }

    @Test
    fun diarizeWavFile_singleSpeakerStaysSingleSpeaker() {
        val spk1 = synthesizeVoice(135.0, 2.0, harmonicBoost = 0.4)
        val spk2 = synthesizeVoice(137.0, 2.0, harmonicBoost = 0.42)
        val combined = spk1 + spk2
        val wav = File.createTempFile("diarize_one_", ".wav")
        try {
            writeWavWithExtraChunk(wav, combined)
            val segments = listOf(
                TranscriptionSegment("Just a quick solo voice memo.", 0L, 2000L),
                TranscriptionSegment("Remember to send the contract tomorrow.", 2000L, 4000L)
            )
            val diarized = OnDeviceSpeakerDiarizer.diarizeWavFile(wav, segments)
            assertEquals(1, diarized.mapNotNull { it.speaker }.distinct().size)
            val formatted = WhisperChunkOrchestrator.formatTimestampedText(diarized, 4000L)
            assertTrue("Single-speaker output must omit **Speaker N** headers", !formatted.contains("**Speaker"))
        } finally {
            wav.delete()
        }
    }
}
