package com.noteflowai.app.security

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.data.BackupManager
import com.noteflowai.app.data.DeepgramRepository
import com.noteflowai.app.data.NoteRepository
import com.noteflowai.app.data.chat.AiChatRepository
import com.noteflowai.app.data.chat.ChatMessage
import com.noteflowai.app.data.settings.SettingsManager
import com.noteflowai.app.data.youtube.YouTubeRepository
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditFixesVerificationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class InMemoryPreferencesDataStore(
        initial: Preferences = emptyPreferences()
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    @Test
    fun `isTestEnvironment requires robolectric build properties and is false on production Build fields`() {
        assertTrue(AppSignatureVerifier.isTestEnvironment())

        val origFingerprint = Build.FINGERPRINT
        val origHardware = Build.HARDWARE
        val origDevice = Build.DEVICE
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "FINGERPRINT", "google/panther/panther:14")
            ReflectionHelpers.setStaticField(Build::class.java, "HARDWARE", "panther")
            ReflectionHelpers.setStaticField(Build::class.java, "DEVICE", "panther")
            assertFalse(AppSignatureVerifier.isTestEnvironment())
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "FINGERPRINT", origFingerprint)
            ReflectionHelpers.setStaticField(Build::class.java, "HARDWARE", origHardware)
            ReflectionHelpers.setStaticField(Build::class.java, "DEVICE", origDevice)
        }
    }

    @Test
    fun `NoteRepository toJsonNoteFileName preserves dots and sanitizes path chars`() {
        assertEquals("my.txt.draft.json", NoteRepository.toJsonNoteFileName("my.txt.draft.txt"))
        assertEquals("a_b___c.json", NoteRepository.toJsonNoteFileName("a/b/../c.txt"))
        assertEquals("plain.json", NoteRepository.toJsonNoteFileName("plain"))
        assertEquals("already.json", NoteRepository.toJsonNoteFileName("already.json"))
    }

    @Test
    fun `AiChatRepository emits TRUNCATED marker on normal text stream without DONE`() = runBlocking {
        val ssePayload = """
            data: {"choices":[{"delta":{"content":"Hello"}}]}

            data: {"choices":[{"delta":{"content":" world"}}]}
        """.trimIndent() + "\n"

        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        val repo = AiChatRepository()
        val clientField = AiChatRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        clientField.set(repo, OkHttpClient.Builder().addInterceptor(interceptor).build())

        val chunks = repo.streamResponse(
            baseUrl = "https://api.openai.com/v1/",
            provider = "OpenAI",
            apiKey = "test-key",
            model = "gpt-4o",
            systemPrompt = "",
            messages = listOf(ChatMessage(role = "user", content = "hi"))
        ).toList()

        assertTrue("Expected content + [TRUNCATED] marker, got: $chunks", chunks.any { it.contains("[TRUNCATED:") })
    }

    @Test
    fun `AiChatRepository does not emit TRUNCATED when DONE marker is received`() = runBlocking {
        val ssePayload = """
            data: {"choices":[{"delta":{"content":"Hello"}}]}

            data: [DONE]
        """.trimIndent() + "\n"

        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }
        val repo = AiChatRepository()
        val clientField = AiChatRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        clientField.set(repo, OkHttpClient.Builder().addInterceptor(interceptor).build())

        val chunks = repo.streamResponse(
            baseUrl = "https://api.openai.com/v1/",
            provider = "OpenAI",
            apiKey = "test-key",
            model = "gpt-4o",
            systemPrompt = "",
            messages = listOf(ChatMessage(role = "user", content = "hi"))
        ).toList()

        assertFalse("Did not expect [TRUNCATED] when [DONE] present: $chunks", chunks.any { it.contains("[TRUNCATED:") })
    }

    @Test
    fun `DeepgramRepository closes response body even on HTTP error`() = runBlocking {
        val bodyClosed = AtomicBoolean(false)
        val interceptor = Interceptor { chain ->
            val trackBody = object : ResponseBody() {
                override fun contentType() = "application/json".toMediaType()
                override fun contentLength() = 14L
                override fun source(): BufferedSource = Buffer().writeUtf8("{\"err\":\"bad\"}")
                override fun close() {
                    bodyClosed.set(true)
                    super.close()
                }
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .body(trackBody)
                .build()
        }
        val repo = DeepgramRepository()
        val clientField = DeepgramRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        clientField.set(repo, OkHttpClient.Builder().addInterceptor(interceptor).build())

        val tempAudio = File.createTempFile("dg_test", ".mp3", context.cacheDir).apply {
            writeBytes(ByteArray(32) { 1 })
        }
        try {
            var threw = false
            try {
                repo.transcribeFile(tempAudio, "test-key", "en")
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
            assertTrue("Expected OkHttp ResponseBody to be closed", bodyClosed.get())
        } finally {
            tempAudio.delete()
        }
    }

    @Test
    fun `YouTubeRepository disables third-party fallback by default and fixes json3 query delimiter`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val url = chain.request().url.toString()
            requestedUrls += url
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("".toResponseBody("text/plain".toMediaType()))
                .build()
        }
        val repo = YouTubeRepository()
        val clientField = YouTubeRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        clientField.set(repo, OkHttpClient.Builder().addInterceptor(interceptor).build())

        val result = repo.fetchCaptions("dQw4w9WgXcQ")
        assertFalse(result.success)
        assertTrue(
            "Default fetchCaptions must not contact third-party transcript hosts: $requestedUrls",
            requestedUrls.none {
                it.contains("youtube-transcript.ai") ||
                    it.contains("inv.nadeko.net") ||
                    it.contains("invidious.fdn.fr") ||
                    it.contains("yewtu.be")
            }
        )

        // Verify extractAndFetchCaptions picks ? when baseUrl lacks a query string
        requestedUrls.clear()
        val extractMethod = YouTubeRepository::class.java.getDeclaredMethod(
            "extractAndFetchCaptions",
            String::class.java,
            String::class.java
        ).apply { isAccessible = true }
        val playerJson = """
            {"captions":{"playerCaptionsTracklistRenderer":{"captionTracks":[
              {"baseUrl":"https://www.youtube.com/api/timedtext","languageCode":"en"}
            ]}}}
        """.trimIndent()
        extractMethod.invoke(repo, playerJson, "dQw4w9WgXcQ")
        assertTrue(
            "Expected ?fmt=json3 when baseUrl has no query params: $requestedUrls",
            requestedUrls.any { it == "https://www.youtube.com/api/timedtext?fmt=json3" }
        )
    }

    @Test
    fun `BackupManager overwrite restore removes orphan files and rolls back cleanly on mid-archive error`() = runBlocking {
        val notesDir = File(context.filesDir, "notes").apply { mkdirs() }
        val chatsDir = File(context.filesDir, "chats").apply { mkdirs() }
        val sm = SettingsManager(context, InMemoryPreferencesDataStore())
        val zipOk = File(context.cacheDir, "ok_restore.zip")
        val zipFail = File(context.cacheDir, "fail_restore.zip")
        try {
            notesDir.listFiles()?.forEach { it.deleteRecursively() }
            chatsDir.listFiles()?.forEach { it.deleteRecursively() }
            File(notesDir, "orphan.json").writeText("{}")
            File(chatsDir, "orphan_chat.json").writeText("{}")

            ZipOutputStream(FileOutputStream(zipOk)).use { zos ->
                zos.putNextEntry(ZipEntry("notes/restored.json"))
                zos.write("{\"content\":\"hi\"}".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("chats/restored_chat.json"))
                zos.write("{}".toByteArray())
                zos.closeEntry()
            }

            val okRes = BackupManager(context).restoreBackupBounded(
                backupFile = zipOk,
                settingsManager = sm,
                noteRepository = mockk(relaxed = true),
                recordingRepository = mockk(relaxed = true),
                chatRepository = mockk(relaxed = true),
                overwrite = true
            )
            assertTrue(okRes.message, okRes.success)
            assertFalse("Orphan note must be removed on overwrite restore", File(notesDir, "orphan.json").exists())
            assertFalse("Orphan chat must be removed on overwrite restore", File(chatsDir, "orphan_chat.json").exists())
            assertTrue(File(notesDir, "restored.json").exists())
            assertTrue(File(chatsDir, "restored_chat.json").exists())

            // Now build an archive that exceeds maxEntryBytes on the 2nd entry and verify restored.json stays intact
            ZipOutputStream(FileOutputStream(zipFail)).use { zos ->
                zos.putNextEntry(ZipEntry("notes/new_small.json"))
                zos.write("{}".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("notes/too_big.json"))
                zos.write(ByteArray(2048) { 'x'.code.toByte() })
                zos.closeEntry()
            }
            val failRes = BackupManager(context).restoreBackupBounded(
                backupFile = zipFail,
                settingsManager = sm,
                noteRepository = mockk(relaxed = true),
                recordingRepository = mockk(relaxed = true),
                chatRepository = mockk(relaxed = true),
                overwrite = true,
                maxEntryBytes = 512L
            )
            assertFalse(failRes.success)
            assertTrue("Existing note must be preserved on failed restore", File(notesDir, "restored.json").exists())
            assertFalse("Uncommitted staged note must not be moved", File(notesDir, "new_small.json").exists())
        } finally {
            zipOk.delete()
            zipFail.delete()
            notesDir.listFiles()?.forEach { it.deleteRecursively() }
            chatsDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}
