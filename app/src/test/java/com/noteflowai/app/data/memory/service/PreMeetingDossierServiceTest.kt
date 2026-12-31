package com.noteflowai.app.data.memory.service

import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.calendar.MeetingAttendee
import com.noteflowai.app.data.calendar.UpcomingMeeting
import com.noteflowai.app.data.memory.model.Commitment
import com.noteflowai.app.data.memory.model.CommitmentStatus
import com.noteflowai.app.data.memory.model.Conflict
import com.noteflowai.app.data.memory.model.ConflictStatus
import com.noteflowai.app.data.memory.model.Decision
import com.noteflowai.app.data.memory.model.DecisionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreMeetingDossierServiceTest {

    private fun sampleMeeting() = UpcomingMeeting(
        eventId = 42L,
        title = "Weekly Phoenix Roadmap Sync",
        description = "Review launch readiness",
        startEpochMs = 1_700_000_000_000L,
        endEpochMs = 1_700_003_600_000L,
        location = "Boardroom A",
        attendees = listOf(
            MeetingAttendee(name = "Alice Chen", email = "alice.chen@acme.com"),
            MeetingAttendee(name = "", email = "bob_patel@acme.com")
        )
    )

    @Test
    fun extractSearchTokens_stripsStopWordsAndSplitsEmails() {
        val tokens = PreMeetingDossierService.extractSearchTokens(sampleMeeting())
        assertTrue(tokens.contains("phoenix"))
        assertTrue(tokens.contains("roadmap"))
        assertTrue(tokens.contains("alice"))
        assertTrue(tokens.contains("chen"))
        assertTrue(tokens.contains("bob"))
        assertTrue(tokens.contains("patel"))
        assertFalse(tokens.contains("weekly"))
        assertFalse(tokens.contains("sync"))
        assertFalse(tokens.contains("with"))
    }

    @Test
    fun buildDossierFromData_matchesAndSeparatesCommitmentsDecisionsConflictsAndNotes() {
        val meeting = sampleMeeting()
        val myCommitment = Commitment(
            id = "c1",
            memoryObjectId = "mo1",
            action = "Send Phoenix pricing sheet before Friday",
            ownerText = "Me",
            sourceSegmentId = "seg_unrelated",
            status = CommitmentStatus.ACTIVE
        )
        val waitingCommitment = Commitment(
            id = "c2",
            memoryObjectId = "mo2",
            action = "Share Q3 legal sign-off",
            ownerText = "Alice Chen",
            sourceSegmentId = "seg_unrelated",
            status = CommitmentStatus.ACTIVE
        )
        val entityCommitment = Commitment(
            id = "c3",
            memoryObjectId = "mo3",
            action = "Prepare demo deck",
            ownerText = null,
            projectEntityId = "ent_phoenix",
            sourceSegmentId = "seg_unrelated",
            status = CommitmentStatus.ACTIVE
        )
        val unrelatedCommitment = Commitment(
            id = "c4",
            memoryObjectId = "mo4",
            action = "Buy coffee beans",
            ownerText = "Me",
            sourceSegmentId = "seg_other",
            status = CommitmentStatus.ACTIVE
        )

        val matchedDecision = Decision(
            id = "d1",
            memoryObjectId = "mo_d1",
            statement = "Ship Phoenix beta in March",
            reason = "Aligned with Alice Chen",
            sourceSegmentId = "seg_phoenix",
            status = DecisionStatus.CONFIRMED,
            decidedAt = 1_699_000_000_000L
        )
        val unrelatedDecision = Decision(
            id = "d2",
            memoryObjectId = "mo_d2",
            statement = "Switch office snacks vendor",
            sourceSegmentId = "seg_snacks",
            status = DecisionStatus.CONFIRMED
        )

        val matchedConflict = Conflict(
            id = "cf1",
            conflictType = "DATE_CONFLICT",
            objectIds = """["d1"]""",
            sourceSegmentIds = """["seg_other"]""",
            firstObservedAt = 1_698_000_000_000L,
            latestObservedAt = 1_699_500_000_000L,
            status = ConflictStatus.PENDING
        )
        val segConflict = Conflict(
            id = "cf2",
            conflictType = "DEADLINE_CONFLICT",
            objectIds = """["x9"]""",
            sourceSegmentIds = """["seg_phoenix"]""",
            firstObservedAt = 1_698_000_000_000L,
            latestObservedAt = 1_699_600_000_000L,
            status = ConflictStatus.PENDING
        )
        val unrelatedConflict = Conflict(
            id = "cf3",
            conflictType = "STATUS_CONFLICT",
            objectIds = """["x0"]""",
            sourceSegmentIds = """["seg_none"]""",
            firstObservedAt = 1_698_000_000_000L,
            latestObservedAt = 1_699_700_000_000L,
            status = ConflictStatus.PENDING
        )

        val notes = listOf(
            NoteFile(
                fileName = "Phoenix_Launch_Notes.json",
                lastModified = "May 01, 2026 09:00",
                preview = "Phoenix launch plan",
                content = "We discussed the Phoenix roadmap milestones with Alice Chen yesterday.",
                category = "Work",
                tags = listOf("phoenix")
            ),
            NoteFile(
                fileName = "General_Ideas.json",
                lastModified = "May 02, 2026 10:00",
                preview = "Mentioned bob briefly",
                content = "Follow up with bob on onboarding.",
                category = "Personal"
            ),
            NoteFile(
                fileName = "Grocery_List.json",
                lastModified = "May 03, 2026 11:00",
                preview = "Apples and milk",
                content = "Apples, milk, bread.",
                category = "Personal"
            )
        )

        val dossier = PreMeetingDossierService.buildDossierFromData(
            meeting = meeting,
            activeCommitments = listOf(myCommitment, waitingCommitment, entityCommitment, unrelatedCommitment),
            activeDecisions = listOf(matchedDecision, unrelatedDecision),
            pendingConflicts = listOf(matchedConflict, segConflict, unrelatedConflict),
            matchedEntityIds = setOf("ent_phoenix"),
            matchedSegmentIds = setOf("seg_phoenix"),
            notes = notes
        )

        assertFalse(dossier.isEmpty)
        assertEquals(listOf("c1", "c3"), dossier.youOweThem.map { it.id })
        assertEquals(listOf("c2"), dossier.waitingOnThem.map { it.id })
        assertEquals(listOf("d1"), dossier.pastDecisions.map { it.id })
        assertEquals(setOf("cf1", "cf2"), dossier.openConflicts.map { it.id }.toSet())
        assertEquals(listOf("Phoenix_Launch_Notes.json", "General_Ideas.json"), dossier.relatedNotes.map { it.fileName })
        assertTrue(dossier.relatedNotes.first().snippet.contains("Phoenix", ignoreCase = true))
    }
}
