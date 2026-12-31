package com.noteflowai.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noteflowai.app.ui.NoteFlowApp
import com.noteflowai.app.ui.theme.NoteFlowTheme
import com.noteflowai.app.viewmodel.MainViewModel

sealed interface IncomingSharePayload {
    data class SharedText(val subject: String?, val text: String) : IncomingSharePayload
    data class SharedUris(val mimeType: String, val uris: List<Uri>) : IncomingSharePayload
}

class MainActivity : ComponentActivity() {

    private val widgetAction = mutableStateOf<String?>(null)
    private val deepLinkScreen = mutableStateOf<String?>(null)
    private val widgetOpenNoteFileName = mutableStateOf<String?>(null)
    private val incomingShare = mutableStateOf<IncomingSharePayload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleIntent(intent)

        setContent {
            val viewModel: MainViewModel = viewModel()
            val isDarkMode by viewModel.isDarkMode.collectAsStateWithLifecycle()
            val appTheme by viewModel.appTheme.collectAsStateWithLifecycle()
            val appFont by viewModel.appFont.collectAsStateWithLifecycle()

            NoteFlowTheme(
                darkTheme = isDarkMode,
                themeName = appTheme,
                fontName = appFont
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    NoteFlowApp(
                        viewModel = viewModel,
                        widgetAction = widgetAction,
                        deepLinkScreen = deepLinkScreen,
                        widgetOpenNoteFileName = widgetOpenNoteFileName,
                        incomingShare = incomingShare
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val deepLink = parseDeepLink(intent)
        val isInternal = com.noteflowai.app.security.InternalIntentAuth.isAuthorized(this, intent) &&
            intent.action != Intent.ACTION_VIEW

        if (isInternal) {
            widgetAction.value = intent.getStringExtra(EXTRA_WIDGET_ACTION)
            val navigateTo = validatedScreenName(intent.getStringExtra(EXTRA_NAVIGATE_TO))
            deepLinkScreen.value = navigateTo ?: deepLink
            if (intent.action == com.noteflowai.app.widget.NoteFlowWidget.ACTION_WIDGET_OPEN_NOTE) {
                widgetOpenNoteFileName.value = intent.getStringExtra(EXTRA_NOTE_FILE_NAME)
            }
        } else {
            widgetAction.value = null
            widgetOpenNoteFileName.value = null
            deepLinkScreen.value = deepLink
        }
        parseIncomingShare(intent)?.let { incomingShare.value = it }
    }

    @Suppress("DEPRECATION")
    internal fun parseIncomingShare(intent: Intent?): IncomingSharePayload? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val mime = intent.type.orEmpty().lowercase()
                if (mime.startsWith("text/")) {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                    if (!sharedText.isNullOrBlank()) {
                        IncomingSharePayload.SharedText(
                            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()?.takeIf { it.isNotEmpty() },
                            text = sharedText
                        )
                    } else null
                } else {
                    val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (uri != null) IncomingSharePayload.SharedUris(mime.ifBlank { "*/*" }, listOf(uri)) else null
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val mime = intent.type.orEmpty().lowercase().ifBlank { "*/*" }
                val uris: List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else {
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                }
                if (uris.isNotEmpty()) IncomingSharePayload.SharedUris(mime, uris) else null
            }
            else -> null
        }
    }

    private fun validatedScreenName(screen: String?): String? {
        if (screen.isNullOrBlank()) return null
        return if (screen in ALLOWED_NAVIGATE_SCREENS) screen else null
    }

    private fun parseDeepLink(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (data.scheme != "noteflowai" || data.host != "screen") return null
        val seg = data.lastPathSegment?.lowercase() ?: return null
        return when (seg) {
            "home" -> "HOME"
            "record" -> "RECORD"
            "notes" -> "NOTES"
            "scan" -> "SCAN"
            "youtube" -> "YOUTUBE"
            "chat" -> "CHAT"
            "settings" -> "SETTINGS"
            "digest" -> "DIGEST"
            "memory" -> "MEMORY"
            "action_center" -> "ACTION_CENTER"
            "graph" -> "GRAPH"
            "conflict", "conflicts" -> "CONFLICT_DETECTION"
            "review" -> "WEEKLY_REVIEW"
            "commitments" -> "COMMITMENT_DASHBOARD"
            "new_note" -> "NEW_NOTE"
            else -> null
        }
    }

    companion object {
        const val EXTRA_WIDGET_ACTION = "com.noteflowai.app.WIDGET_ACTION"
        const val EXTRA_NOTE_FILE_NAME = "com.noteflowai.app.NOTE_FILE_NAME"
        const val EXTRA_NAVIGATE_TO = "navigate_to"
        const val ACTION_WIDGET_RECORD = "record"
        const val ACTION_WIDGET_NOTE = "note"
        const val ACTION_WIDGET_CHAT = "chat"
        const val ACTION_WIDGET_SEARCH = "search"

        private val ALLOWED_NAVIGATE_SCREENS = setOf(
            "HOME", "RECORD", "NOTES", "NOTE_DETAIL", "SCAN", "YOUTUBE", "DOCUMENT",
            "CHAT", "SETTINGS", "GRAPH", "MEMORY", "DIGEST", "ACTION_CENTER", "MEMORY_INBOX",
            "DECISION_TIMELINE", "COMMITMENT_DASHBOARD", "CHANGE_ANALYSIS",
            "CONFLICT_DETECTION", "WEEKLY_REVIEW", "EVALUATION", "TIMELINE",
            "PRIVACY_DASHBOARD"
        )
    }
}
