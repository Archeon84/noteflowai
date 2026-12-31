package com.noteflowai.app.data

import org.junit.Assert.assertEquals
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

    @Test
    fun buildListenUrl_gatesSlangAndOmitsWeightsOnNova3() {
        val repo = DeepgramRepository()

        val enUrl = repo.buildListenUrl(language = "en", streaming = false)
        assertEquals("nova-2", enUrl.queryParameter("model"))
        assertEquals("true", enUrl.queryParameter("diarize"))
        assertEquals("true", enUrl.queryParameter("utterances"))
        assertTrue(enUrl.queryParameterValues("keywords").isEmpty())
        assertTrue(enUrl.queryParameterValues("keyterm").isEmpty())

        val msUrl = repo.buildListenUrl(language = "ms", streaming = false)
        assertEquals("nova-2", msUrl.queryParameter("model"))
        assertTrue(msUrl.queryParameterValues("keywords").contains("lah:3"))

        val multiUrl = repo.buildListenUrl(language = "multi", streaming = false)
        assertEquals("nova-3", multiUrl.queryParameter("model"))
        assertTrue(multiUrl.queryParameterValues("keyterm").contains("lah"))
        assertTrue(multiUrl.queryParameterValues("keyterm").none { it?.contains(":") == true })
    }

    @Test
    fun parseDetailedResponse_formatsMultiSpeakerTurnsAndPreservesSegments() {
        val json = """
            {
              "results": {
                "channels": [{"alternatives": [{"transcript": "Hello everyone. Let us review Q4."}]}],
                "utterances": [
                  {"start": 0.5, "end": 2.0, "confidence": 0.95, "speaker": 0, "transcript": "Hello"},
                  {"start": 2.1, "end": 3.5, "confidence": 0.93, "speaker": 0, "transcript": "everyone."},
                  {"start": 4.0, "end": 6.2, "confidence": 0.91, "speaker": 1, "transcript": "Let us review Q4."}
                ]
              }
            }
        """.trimIndent()
        val parsed = DeepgramRepository().parseDetailedResponse(json, "en")
        assertEquals(3, parsed.segments.size)
        assertEquals("Speaker 1", parsed.segments[0].speaker)
        assertEquals(500L, parsed.segments[0].startMs)
        assertEquals("Speaker 2", parsed.segments[2].speaker)
        assertTrue(parsed.formattedText.contains("**Speaker 1** [00:00]\nHello everyone."))
        assertTrue(parsed.formattedText.contains("**Speaker 2** [00:04]\nLet us review Q4."))
    }

    @Test
    fun transcribeFileDetailed_keepsPreprocessedWavAcrossRetry() {
        var attempts = 0
        var secondAttemptHadBytes = false
        val interceptor = okhttp3.Interceptor { chain ->
            attempts++
            if (attempts == 2) {
                val buf = okio.Buffer()
                chain.request().body?.writeTo(buf)
                secondAttemptHadBytes = buf.size > 44L
            }
            if (attempts == 1) {
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body(okhttp3.ResponseBody.create(null, "err"))
                    .build()
            } else {
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(okhttp3.ResponseBody.create(null, """{"results":{"channels":[{"alternatives":[{"transcript":"Recovered ok"}]}]}}"""))
                    .build()
            }
        }
        val repo = DeepgramRepository()
        val clientField = DeepgramRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        clientField.set(repo, okhttp3.OkHttpClient.Builder().addInterceptor(interceptor).build())

        val totalSamples = 16000
        val pcm = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            pcm.putShort(if (i in 4000..8000) 6000 else 0)
        }
        val pcmBytes = pcm.array()
        val body = ByteArrayOutputStream().apply {
            write(buildFmtChunk())
            write("data".toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(pcmBytes.size).array())
            write(pcmBytes)
        }.toByteArray()
        val wav = tempFolder.newFile("retry.wav").apply { writeBytes(wrapRiff(body)) }

        val res = kotlinx.coroutines.runBlocking { repo.transcribeFileDetailed(wav, "test-key", "en") }
        assertEquals(2, attempts)
        assertTrue("Expected preprocessed WAV to still exist on retry", secondAttemptHadBytes)
        assertEquals("Recovered ok", res.formattedText)
        assertTrue(
            "Expected temp preprocessed file to be cleaned up after retries",
            !File(wav.parent, "preprocessed_${wav.name}").exists()
        )
    }
}
