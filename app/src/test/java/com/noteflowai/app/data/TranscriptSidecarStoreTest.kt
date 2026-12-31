package com.noteflowai.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.security.EncryptedFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranscriptSidecarStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun testKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `encrypted save load rename delete round-trip`() {
        val store = TranscriptSidecarStore(context)
        val key = testKey()
        EncryptedFileStore.testKeyOverride = key
        val recordingsDir = File(context.filesDir, "recordings")
        try {
            val sidecar = TranscriptSidecar(
                recordingFileName = "board_meeting.wav",
                formattedText = "**Speaker 1** [00:00]\nApproved Q4 budget.",
                segments = listOf(
                    TranscriptionSegment(
                        text = "Approved Q4 budget.",
                        startMs = 0L,
                        endMs = 3200L,
                        speaker = "Speaker 1",
                        confidence = 0.96f
                    )
                ),
                engine = "deepgram",
                language = "en"
            )
            assertTrue(store.save(sidecar))
            assertTrue(store.exists("board_meeting.wav"))

            val diskFile = File(recordingsDir, "board_meeting.transcript.json")
            assertTrue(diskFile.exists())
            assertTrue(
                "Expected encrypted NFSE01 envelope on disk",
                diskFile.readText(Charsets.UTF_8).startsWith(EncryptedFileStore.ENVELOPE_PREFIX)
            )

            val loaded = store.load("board_meeting.wav")
            assertNotNull(loaded)
            assertEquals("deepgram", loaded!!.engine)
            assertEquals(1, loaded.segments.size)
            assertEquals("Speaker 1", loaded.segments[0].speaker)
            assertEquals(3200L, loaded.segments[0].endMs)

            assertTrue(store.rename("board_meeting.wav", "q4_budget_final.wav"))
            assertFalse(store.exists("board_meeting.wav"))
            assertTrue(store.exists("q4_budget_final.wav"))
            assertEquals("q4_budget_final.wav", store.load("q4_budget_final.wav")?.recordingFileName)

            assertTrue(store.delete("q4_budget_final.wav"))
            assertFalse(store.exists("q4_budget_final.wav"))
            assertNull(store.load("q4_budget_final.wav"))
        } finally {
            EncryptedFileStore.testKeyOverride = null
            File(recordingsDir, "board_meeting.transcript.json").delete()
            File(recordingsDir, "q4_budget_final.transcript.json").delete()
        }
    }

    @Test
    fun `path traversal names are sanitized inside recordings dir`() {
        val store = TranscriptSidecarStore(context)
        val escapedName = "../../evil.wav"
        assertTrue(store.save(TranscriptSidecar(escapedName, "hello")))
        val outside = File(context.filesDir, "evil.transcript.json")
        assertFalse("Sidecar must never escape recordings/", outside.exists())
        store.delete(escapedName)
    }
}
