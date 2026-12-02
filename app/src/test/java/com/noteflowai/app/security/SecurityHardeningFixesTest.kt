package com.noteflowai.app.security

import android.content.Context
import android.content.Intent
import com.noteflowai.app.data.memory.repository.SourceNavigator
import com.noteflowai.app.data.youtube.YouTubeRepository
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityHardeningFixesTest {

    @Test
    fun `extractVideoId accepts legitimate YouTube URLs and bare IDs`() {
        val repo = YouTubeRepository()
        assertEquals("dQw4w9WgXcQ", repo.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", repo.extractVideoId("https://youtu.be/dQw4w9WgXcQ?t=12"))
        assertEquals("dQw4w9WgXcQ", repo.extractVideoId("https://m.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", repo.extractVideoId("youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", repo.extractVideoId("dQw4w9WgXcQ"))
    }

    @Test
    fun `extractVideoId rejects non-YouTube hosts and unsafe schemes`() {
        val repo = YouTubeRepository()
        assertNull(repo.extractVideoId("https://evil.example/watch?v=dQw4w9WgXcQ"))
        assertNull(repo.extractVideoId("https://youtube.com.evil.example/watch?v=dQw4w9WgXcQ"))
        assertNull(repo.extractVideoId("intent://youtube.com/watch?v=dQw4w9WgXcQ#Intent;end"))
        assertNull(repo.extractVideoId("javascript:alert('dQw4w9WgXcQ')"))
    }

    @Test
    fun `SourceNavigator openExternalUrl blocks unsafe schemes and permits https`() {
        val context = mockk<Context>(relaxed = true)
        val navigator = SourceNavigator(context)

        navigator.openExternalUrl("intent://scan/#Intent;scheme=zxing;end")
        navigator.openExternalUrl("file:///data/data/com.noteflowai.app/files/secret.txt")
        navigator.openExternalUrl("content://com.noteflowai.app.fileprovider/exports/note.html")
        navigator.openExternalUrl("javascript:alert(1)")
        verify(exactly = 0) { context.startActivity(any()) }

        navigator.openExternalUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        val intentSlot = slot<Intent>()
        verify(exactly = 1) { context.startActivity(capture(intentSlot)) }
        assertEquals(Intent.ACTION_VIEW, intentSlot.captured.action)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", intentSlot.captured.data.toString())
    }
}
