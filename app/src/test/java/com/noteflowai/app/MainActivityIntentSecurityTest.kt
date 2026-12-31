package com.noteflowai.app

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.MutableState
import com.noteflowai.app.security.InternalIntentAuth
import com.noteflowai.app.widget.NoteFlowWidget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityIntentSecurityTest {

    @Suppress("UNCHECKED_CAST")
    private fun readStateField(activity: MainActivity, fieldName: String): String? {
        val field = MainActivity::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        return (field.get(activity) as MutableState<String?>).value
    }

    @Test
    fun externalIntent_cannotTriggerWidgetRecordOrArbitraryNavigation() {
        val externalIntent = Intent().apply {
            putExtra(MainActivity.EXTRA_WIDGET_ACTION, MainActivity.ACTION_WIDGET_RECORD)
            putExtra(MainActivity.EXTRA_NAVIGATE_TO, "SETTINGS")
            action = NoteFlowWidget.ACTION_WIDGET_OPEN_NOTE
            putExtra(MainActivity.EXTRA_NOTE_FILE_NAME, "secret.json")
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java, externalIntent).create()
        val activity = controller.get()

        assertNull(readStateField(activity, "widgetAction"))
        assertNull(readStateField(activity, "deepLinkScreen"))
        assertNull(readStateField(activity, "widgetOpenNoteFileName"))
    }

    @Test
    fun browsableDeepLink_ignoresSpoofedExtrasEvenWithToken() {
        val context = RuntimeEnvironment.getApplication()
        val spoofedDeepLink = InternalIntentAuth.authorize(
            context,
            Intent(Intent.ACTION_VIEW, Uri.parse("noteflowai://screen/home")).apply {
                putExtra(MainActivity.EXTRA_WIDGET_ACTION, MainActivity.ACTION_WIDGET_RECORD)
                putExtra(MainActivity.EXTRA_NAVIGATE_TO, "SETTINGS")
            }
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java, spoofedDeepLink).create()
        val activity = controller.get()

        assertNull(readStateField(activity, "widgetAction"))
        assertEquals("HOME", readStateField(activity, "deepLinkScreen"))
    }

    @Test
    fun authorizedInternalIntent_allowsWidgetActionsAndValidScreens() {
        val context = RuntimeEnvironment.getApplication()
        val internalIntent = InternalIntentAuth.authorize(
            context,
            Intent().apply {
                action = NoteFlowWidget.ACTION_WIDGET_OPEN_NOTE
                putExtra(MainActivity.EXTRA_WIDGET_ACTION, MainActivity.ACTION_WIDGET_RECORD)
                putExtra(MainActivity.EXTRA_NAVIGATE_TO, "DIGEST")
                putExtra(MainActivity.EXTRA_NOTE_FILE_NAME, "meeting.json")
            }
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java, internalIntent).create()
        val activity = controller.get()

        assertEquals(MainActivity.ACTION_WIDGET_RECORD, readStateField(activity, "widgetAction"))
        assertEquals("DIGEST", readStateField(activity, "deepLinkScreen"))
        assertEquals("meeting.json", readStateField(activity, "widgetOpenNoteFileName"))
    }

    @Test
    fun internalIntentAuth_rejectsWrongOrMissingToken() {
        val context = RuntimeEnvironment.getApplication()
        val valid = InternalIntentAuth.authorize(context, Intent())
        assertTrue(InternalIntentAuth.isAuthorized(context, valid))

        val forged = Intent().apply {
            putExtra(InternalIntentAuth.EXTRA_INTERNAL_TOKEN, "0000deadbeef")
        }
        assertFalse(InternalIntentAuth.isAuthorized(context, forged))
        assertFalse(InternalIntentAuth.isAuthorized(context, Intent()))
    }

    @Test
    fun actionSend_parsesSharedTextAndUrisWithoutBypassingInternalAuth() {
        val shareText = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Board Prep")
            putExtra(Intent.EXTRA_TEXT, "Confirm Q4 budget numbers.")
            putExtra(MainActivity.EXTRA_WIDGET_ACTION, MainActivity.ACTION_WIDGET_RECORD)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, shareText).create()
        val activity = controller.get()

        assertNull("External ACTION_SEND must never trigger widget mic auto-start", readStateField(activity, "widgetAction"))
        val payloadField = MainActivity::class.java.getDeclaredField("incomingShare").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val payload = (payloadField.get(activity) as MutableState<IncomingSharePayload?>).value
        assertTrue(payload is IncomingSharePayload.SharedText)
        val textPayload = payload as IncomingSharePayload.SharedText
        assertEquals("Board Prep", textPayload.subject)
        assertEquals("Confirm Q4 budget numbers.", textPayload.text)

        val pdfUri = Uri.parse("content://example.provider/doc.pdf")
        val sharePdf = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, pdfUri)
        }
        val parsedPdf = activity.parseIncomingShare(sharePdf)
        assertTrue(parsedPdf is IncomingSharePayload.SharedUris)
        assertEquals(listOf(pdfUri), (parsedPdf as IncomingSharePayload.SharedUris).uris)
    }
}
