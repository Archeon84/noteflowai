package com.noteflowai.app.security

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.data.GoogleDriveManager
import com.noteflowai.app.data.NetworkModule
import com.noteflowai.app.data.settings.SettingsManager
import com.noteflowai.app.data.tts.DeepgramTtsManager
import com.noteflowai.app.viewmodel.DocumentUiState
import com.noteflowai.app.viewmodel.DocumentViewModel
import com.noteflowai.app.viewmodel.SlideViewModel
import com.noteflowai.app.viewmodel.YouTubeUiState
import com.noteflowai.app.viewmodel.YouTubeViewModel
import com.noteflowai.app.viewmodel.computePcm16Rms
import com.noteflowai.app.viewmodel.resolveRecordingStart
import com.noteflowai.app.viewmodel.shouldUseDeepgramTts
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MiscBugAndSecurityFixesTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        runBlocking {
            NetworkModule.setLocalOnlyChecker { false }
            val sm = SettingsManager.getInstance(app)
            sm.setLocalOnlyMode(false)
            sm.setOnlineMode(false)
            sm.setDeepgramApiKey("")
            File(app.filesDir, "llm_models").deleteRecursively()
        }
    }

    @Test
    fun `NetworkModule isLocalProviderConfig identifies local provider and baseUrl`() {
        assertTrue(NetworkModule.isLocalProviderConfig("Local", "https://api.openai.com/v1/"))
        assertTrue(NetworkModule.isLocalProviderConfig("Local (On-Device)", ""))
        assertTrue(NetworkModule.isLocalProviderConfig("Custom", "local"))
        assertFalse(NetworkModule.isLocalProviderConfig("OpenAI", "https://api.openai.com/v1/"))
    }

    @Test
    fun `DeepgramTtsManager encodes model query parameter safely`() {
        runBlocking {
            val reqSlot = slot<Request>()
            val call = mockk<Call>(relaxed = true)
            every { call.execute() } throws IOException("stop_after_build")
            val client = mockk<OkHttpClient>(relaxed = true)
            every { client.newCall(capture(reqSlot)) } returns call

            val tts = DeepgramTtsManager(
                context = app,
                client = client,
                focus = null,
                keyProvider = { "dg-test-key" },
                modelProvider = { "aura-2-thalia-en&evil=1#frag" }
            )

            tts.play("id1", "Hello world.")
            val deadline = System.currentTimeMillis() + 5000
            while (!reqSlot.isCaptured && System.currentTimeMillis() < deadline) {
                delay(20)
            }

            assertTrue(reqSlot.isCaptured)
            val url = reqSlot.captured.url
            assertEquals(listOf("model"), url.queryParameterNames.toList())
            assertEquals("aura-2-thalia-en", url.queryParameter("model"))
            assertNull(url.queryParameter("evil"))
            assertNull(url.fragment)
        }
    }

    @Test
    fun `GoogleDriveManager signOut clears persisted token fallback and auth flags`() {
        val drivePrefs = app.getSharedPreferences("google_drive_prefs", Context.MODE_PRIVATE)
        val tokenPrefs = app.getSharedPreferences("google_drive_secure_prefs_fallback", Context.MODE_PRIVATE)
        drivePrefs.edit()
            .putBoolean("drive_authorized", true)
            .putString("account_email", "user@example.com")
            .apply()
        tokenPrefs.edit().putString("last_access_token", "ya29.secret-token").apply()

        val manager = GoogleDriveManager(app)
        assertTrue(manager.isSignedIn())

        manager.signOut()

        assertFalse(manager.isSignedIn())
        assertNull(manager.getSignedInEmail())
        assertNull(tokenPrefs.getString("last_access_token", null))
    }

    @Test
    fun `DocumentViewModel and YouTubeViewModel fail cleanly when Local AI model is missing`() {
        runBlocking {
            val sm = SettingsManager.getInstance(app)
            sm.switchToLocalAiConfig()

            // Ensure no local model files exist
            File(app.filesDir, "llm_models").deleteRecursively()

            val docVm = DocumentViewModel(app)
            @Suppress("UNCHECKED_CAST")
            val docStateField = DocumentViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val docStateFlow = docStateField.get(docVm) as MutableStateFlow<DocumentUiState>
            docStateFlow.value = DocumentUiState(extractedText = "Sample extracted document text", hasText = true)

            docVm.summarizeDocument()
            val docDeadline = System.currentTimeMillis() + 5000
            while (docVm.uiState.value.summaryError.isBlank() && System.currentTimeMillis() < docDeadline) {
                delay(25)
            }
            assertFalse(docVm.uiState.value.isSummarizing)
            assertTrue(
                "Unexpected error: ${docVm.uiState.value.summaryError}",
                docVm.uiState.value.summaryError.contains("Offline AI model not downloaded")
            )

            val ytVm = YouTubeViewModel(app)
            val ytStateField = YouTubeViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val ytStateFlow = ytStateField.get(ytVm) as MutableStateFlow<YouTubeUiState>
            ytStateFlow.value = YouTubeUiState(
                videoTitle = "Demo",
                transcript = "Sample transcript text",
                hasTranscript = true,
                summaryError = "Stale error"
            )

            ytVm.summarizeTranscript()
            val ytDeadline = System.currentTimeMillis() + 5000
            while ((ytVm.uiState.value.isSummarizing || ytVm.uiState.value.summaryError == "Stale error") &&
                System.currentTimeMillis() < ytDeadline
            ) {
                delay(25)
            }
            assertFalse(ytVm.uiState.value.isSummarizing)
            assertTrue(
                "Unexpected error: ${ytVm.uiState.value.summaryError}",
                ytVm.uiState.value.summaryError.contains("Offline AI model not downloaded")
            )
        }
    }

    @Test
    fun `SlideViewModel blocks remote fallback when Local AI provider has no model`() {
        runBlocking {
            val sm = SettingsManager.getInstance(app)
            sm.switchToLocalAiConfig()
            File(app.filesDir, "llm_models").deleteRecursively()

            val slideVm = SlideViewModel(app)
            slideVm.showSlideGenerateDialogFromText("Some slide source notes", "Test Deck")
            slideVm.generateSlides("Create slides", "summary")

            val deadline = System.currentTimeMillis() + 5000
            while (slideVm.errorMessage.value.isBlank() && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(25)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(slideVm.isProcessing.value)
            assertTrue(
                "Unexpected error: ${slideVm.errorMessage.value}",
                slideVm.errorMessage.value.contains("Offline AI model is unavailable")
            )
        }
    }

    @Test
    fun `recording start, odd-chunk RMS, and TTS backend selection respect Local-Only and key guards`() {
        val missingKey = resolveRecordingStart(isOnlineMode = true, isLocalOnlyMode = false, deepgramApiKey = "")
        assertFalse(missingKey.shouldStart)
        assertTrue(missingKey.errorMessage?.contains("Deepgram API key not set") == true)

        val localOnlyFallback = resolveRecordingStart(isOnlineMode = true, isLocalOnlyMode = true, deepgramApiKey = "dg-key")
        assertTrue(localOnlyFallback.shouldStart)
        assertFalse(localOnlyFallback.useOnlineDeepgram)

        val onlineOk = resolveRecordingStart(isOnlineMode = true, isLocalOnlyMode = false, deepgramApiKey = "dg-key")
        assertTrue(onlineOk.shouldStart)
        assertTrue(onlineOk.useOnlineDeepgram)

        // Odd-sized PCM chunk must not throw IndexOutOfBoundsException
        assertNull(computePcm16Rms(byteArrayOf(0x01)))
        assertNotNull(computePcm16Rms(byteArrayOf(0x00, 0x10, 0x7F)))

        // TTS backend switches off Deepgram whenever Local-Only Mode is active
        assertFalse(shouldUseDeepgramTts(isLocalOnlyMode = true, deepgramApiKey = "dg-key"))
        assertTrue(shouldUseDeepgramTts(isLocalOnlyMode = false, deepgramApiKey = "dg-key"))
        assertFalse(shouldUseDeepgramTts(isLocalOnlyMode = false, deepgramApiKey = ""))
    }
}
