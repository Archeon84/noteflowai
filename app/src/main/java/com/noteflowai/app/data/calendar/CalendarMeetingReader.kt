package com.noteflowai.app.data.calendar

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.util.Locale

data class MeetingAttendee(
    val name: String,
    val email: String
)

data class UpcomingMeeting(
    val eventId: Long,
    val title: String,
    val description: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val location: String,
    val attendees: List<MeetingAttendee>
)

object CalendarMeetingReader {

    fun hasCalendarPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getUpcomingMeetings(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        windowHours: Int = 24,
        limit: Int = 5
    ): List<UpcomingMeeting> {
        if (!hasCalendarPermission(context)) return emptyList()

        val resolver = context.contentResolver
        val beginMs = nowMs - 15 * 60_000L
        val endMs = nowMs + windowHours * 3_600_000L

        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, beginMs)
            ContentUris.appendId(this, endMs)
        }.build()

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.STATUS
        )

        val seen = HashSet<Pair<Long, Long>>()
        val results = mutableListOf<UpcomingMeeting>()

        try {
            resolver.query(
                uri,
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val eventIdIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
                val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                val descIdx = cursor.getColumnIndex(CalendarContract.Instances.DESCRIPTION)
                val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                val endIdx = cursor.getColumnIndex(CalendarContract.Instances.END)
                val locIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)
                val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
                val statusIdx = cursor.getColumnIndex(CalendarContract.Instances.STATUS)

                while (cursor.moveToNext()) {
                    val allDay = if (allDayIdx >= 0) cursor.getInt(allDayIdx) else 0
                    if (allDay == 1) continue

                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else CalendarContract.Events.STATUS_CONFIRMED
                    if (status == CalendarContract.Events.STATUS_CANCELED) continue

                    val title = if (titleIdx >= 0) cursor.getString(titleIdx)?.trim().orEmpty() else ""
                    if (title.isBlank()) continue

                    val start = if (beginIdx >= 0) cursor.getLong(beginIdx) else 0L
                    val end = if (endIdx >= 0) cursor.getLong(endIdx) else 0L
                    if (end < nowMs) continue

                    val eventId = if (eventIdIdx >= 0) cursor.getLong(eventIdIdx) else 0L
                    if (!seen.add(eventId to start)) continue

                    val description = if (descIdx >= 0) cursor.getString(descIdx)?.trim().orEmpty() else ""
                    val location = if (locIdx >= 0) cursor.getString(locIdx)?.trim().orEmpty() else ""
                    val attendees = queryAttendees(context, eventId)

                    results.add(
                        UpcomingMeeting(
                            eventId = eventId,
                            title = title,
                            description = description,
                            startEpochMs = start,
                            endEpochMs = end,
                            location = location,
                            attendees = attendees
                        )
                    )
                    if (results.size >= limit) break
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }

        return results.sortedBy { it.startEpochMs }.take(limit)
    }

    private fun queryAttendees(context: Context, eventId: Long): List<MeetingAttendee> {
        if (eventId <= 0L) return emptyList()
        val projection = arrayOf(
            CalendarContract.Attendees.ATTENDEE_NAME,
            CalendarContract.Attendees.ATTENDEE_EMAIL,
            CalendarContract.Attendees.ATTENDEE_STATUS
        )
        val attendees = mutableListOf<MeetingAttendee>()
        try {
            CalendarContract.Attendees.query(context.contentResolver, eventId, projection)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(CalendarContract.Attendees.ATTENDEE_NAME)
                val emailIdx = cursor.getColumnIndex(CalendarContract.Attendees.ATTENDEE_EMAIL)
                val statusIdx = cursor.getColumnIndex(CalendarContract.Attendees.ATTENDEE_STATUS)

                while (cursor.moveToNext()) {
                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else CalendarContract.Attendees.ATTENDEE_STATUS_NONE
                    if (status == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue

                    val email = if (emailIdx >= 0) cursor.getString(emailIdx)?.trim().orEmpty() else ""
                    val rawName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim().orEmpty() else ""
                    val displayName = if (rawName.isNotBlank()) {
                        rawName
                    } else {
                        email.substringBefore('@')
                            .split('.', '_', '-', '+')
                            .filter { it.isNotBlank() }
                            .joinToString(" ") { part ->
                                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
                            }
                    }
                    if (displayName.isBlank() && email.isBlank()) continue
                    attendees.add(MeetingAttendee(name = displayName, email = email))
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }
        return attendees
    }
}
