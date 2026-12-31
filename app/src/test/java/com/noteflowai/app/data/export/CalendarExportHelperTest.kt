package com.noteflowai.app.data.export

import android.content.Intent
import android.provider.CalendarContract
import com.noteflowai.app.data.memory.model.Commitment
import com.noteflowai.app.data.memory.model.CommitmentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CalendarExportHelperTest {

    @Test
    fun `buildIcsContent emits RFC5545 CRLF event with escaped special chars`() {
        val dueMs = 1_767_225_600_000L // 2026-01-01T00:00:00Z
        val ics = CalendarExportHelper.buildIcsContent(
            uid = "com-1",
            summary = "Send deck, Q1; final",
            description = "Line 1\nLine 2",
            dueAtMs = dueMs,
            nowMs = dueMs - 3_600_000L
        )
        assertTrue(ics.contains("BEGIN:VCALENDAR\r\n"))
        assertTrue(ics.contains("BEGIN:VEVENT\r\n"))
        assertTrue(ics.contains("SUMMARY:Send deck\\, Q1\\; final\r\n"))
        assertTrue(ics.contains("DESCRIPTION:Line 1\\nLine 2\r\n"))
        assertTrue(ics.contains("DTSTART:20260101T000000Z\r\n"))
        assertTrue(ics.contains("DTEND:20260101T003000Z\r\n"))
        assertTrue(ics.endsWith("END:VCALENDAR\r\n"))
    }

    @Test
    fun `buildInsertEventIntent targets CalendarContract without requiring permissions`() {
        val dueMs = 1_767_225_600_000L
        val intent = CalendarExportHelper.buildInsertEventIntent("Review contract", "With legal", dueMs)
        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, intent.data)
        assertEquals("Review contract", intent.getStringExtra(CalendarContract.Events.TITLE))
        assertEquals(dueMs, intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0L))
    }

    @Test
    fun `buildFollowUpIntent names owner and action`() {
        val commitment = Commitment(
            id = "c1",
            memoryObjectId = "m1",
            action = "Share signed NDA",
            ownerText = "Sarah",
            dueAt = 1_767_225_600_000L,
            status = CommitmentStatus.ACTIVE,
            sourceSegmentId = "seg1"
        )
        val intent = CalendarExportHelper.buildFollowUpIntent(commitment)
        assertEquals(Intent.ACTION_SEND, intent.action)
        val body = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertTrue(body.contains("Sarah"))
        assertTrue(body.contains("Share signed NDA"))
    }
}
