package com.noteflowai.app.data.export

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import androidx.core.content.FileProvider
import com.noteflowai.app.data.memory.model.Commitment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Zero-permission Calendar / `.ics` / follow-up nudge helpers for commitments.
 */
object CalendarExportHelper {

    private const val DEFAULT_DURATION_MS = 30L * 60L * 1000L // 30-min reminder slot

    fun buildInsertEventIntent(
        title: String,
        description: String,
        dueAtMs: Long,
        durationMs: Long = DEFAULT_DURATION_MS
    ): Intent = Intent(Intent.ACTION_INSERT).apply {
        data = CalendarContract.Events.CONTENT_URI
        putExtra(CalendarContract.Events.TITLE, title.take(160))
        putExtra(CalendarContract.Events.DESCRIPTION, description)
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, dueAtMs)
        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, dueAtMs + durationMs)
    }

    fun buildIcsContent(
        uid: String,
        summary: String,
        description: String,
        dueAtMs: Long,
        durationMs: Long = DEFAULT_DURATION_MS,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val utcFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dtStamp = utcFmt.format(Date(nowMs))
        val dtStart = utcFmt.format(Date(dueAtMs))
        val dtEnd = utcFmt.format(Date(dueAtMs + durationMs))
        val safeSummary = escapeIcs(summary)
        val safeDesc = escapeIcs(description)
        return buildString {
            append("BEGIN:VCALENDAR\r\n")
            append("VERSION:2.0\r\n")
            append("PRODID:-//NoteFlowAI//Commitments//EN\r\n")
            append("BEGIN:VEVENT\r\n")
            append("UID:${escapeIcs(uid)}@noteflowai.local\r\n")
            append("DTSTAMP:$dtStamp\r\n")
            append("DTSTART:$dtStart\r\n")
            append("DTEND:$dtEnd\r\n")
            append("SUMMARY:$safeSummary\r\n")
            if (safeDesc.isNotBlank()) {
                append("DESCRIPTION:$safeDesc\r\n")
            }
            append("END:VEVENT\r\n")
            append("END:VCALENDAR\r\n")
        }
    }

    private fun escapeIcs(value: String): String =
        value.replace("\\", "\\\\")
            .replace("\r\n", "\\n")
            .replace("\n", "\\n")
            .replace("\r", "\\n")
            .replace(";", "\\;")
            .replace(",", "\\,")

    fun shareIcsFile(context: Context, commitment: Commitment): Boolean {
        val dueAt = commitment.dueAt ?: return false
        return runCatching {
            val dir = File(context.cacheDir, "exports").also { it.mkdirs() }
            val safeId = commitment.id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32)
            val file = File(dir, "commitment_$safeId.ics")
            val desc = buildString {
                append(commitment.action)
                commitment.ownerText?.takeIf { it.isNotBlank() }?.let { append("\nOwner: $it") }
            }
            file.writeText(buildIcsContent(commitment.id, commitment.action, desc, dueAt), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/calendar"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, commitment.action)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share Calendar Invite (.ics)"))
            true
        }.getOrDefault(false)
    }

    fun buildFollowUpMessage(commitment: Commitment): String {
        val owner = commitment.ownerText?.trim()?.takeIf { it.isNotEmpty() } ?: "there"
        val duePart = commitment.dueAt?.let {
            val fmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
            " (due ${fmt.format(Date(it))})"
        }.orEmpty()
        return "Hi $owner, quick check-in on: ${commitment.action}$duePart. Let me know if there are any updates or blockers. Thanks!"
    }

    fun buildFollowUpIntent(commitment: Commitment): Intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Follow-up: ${commitment.action.take(80)}")
        putExtra(Intent.EXTRA_TEXT, buildFollowUpMessage(commitment))
    }
}
