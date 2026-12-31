package com.noteflowai.app.data.memory.service

import android.content.Context
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.NoteRepository
import com.noteflowai.app.data.displayTitle
import com.noteflowai.app.data.calendar.UpcomingMeeting
import com.noteflowai.app.data.memory.model.Commitment
import com.noteflowai.app.data.memory.model.Conflict
import com.noteflowai.app.data.memory.model.Decision
import com.noteflowai.app.data.memory.repository.CommitmentRepository
import com.noteflowai.app.data.memory.repository.ConflictRepository
import com.noteflowai.app.data.memory.repository.DecisionRepository
import com.noteflowai.app.data.memory.repository.EntityRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale

data class DossierNoteHit(
    val fileName: String,
    val displayTitle: String,
    val snippet: String,
    val lastModified: String
)

data class MeetingDossier(
    val meeting: UpcomingMeeting,
    val youOweThem: List<Commitment>,
    val waitingOnThem: List<Commitment>,
    val pastDecisions: List<Decision>,
    val openConflicts: List<Conflict>,
    val relatedNotes: List<DossierNoteHit>,
    val matchedTopics: List<String>
) {
    val isEmpty: Boolean
        get() = youOweThem.isEmpty() &&
            waitingOnThem.isEmpty() &&
            pastDecisions.isEmpty() &&
            openConflicts.isEmpty() &&
            relatedNotes.isEmpty()
}

class PreMeetingDossierService(private val context: Context) {

    suspend fun buildDossier(meeting: UpcomingMeeting): MeetingDossier = withContext(Dispatchers.IO) {
        val tokens = extractSearchTokens(meeting)
        val notes = try {
            NoteRepository.getInstance(context).getAllNotesWithContent()
        } catch (_: Exception) {
            emptyList()
        }

        val matchedEntityIds = mutableSetOf<String>()
        val matchedSegmentIds = mutableSetOf<String>()
        var activeCommitments: List<Commitment> = emptyList()
        var activeDecisions: List<Decision> = emptyList()
        var pendingConflicts: List<Conflict> = emptyList()

        try {
            val entityRepo = EntityRepository(context)
            for (token in tokens.take(8)) {
                val hits = entityRepo.searchActive(token, limit = 10)
                matchedEntityIds.addAll(hits.map { it.id })
            }
            for (entityId in matchedEntityIds.take(15)) {
                val mentions = entityRepo.getActiveMentions(entityId)
                matchedSegmentIds.addAll(mentions.map { it.sourceSegmentId })
            }
            activeCommitments = CommitmentRepository(context).getActive()
            activeDecisions = DecisionRepository(context).getActive()
            pendingConflicts = ConflictRepository(context).getPending()
        } catch (_: Exception) {
        } catch (_: UnsatisfiedLinkError) {
        }

        buildDossierFromData(
            meeting = meeting,
            activeCommitments = activeCommitments,
            activeDecisions = activeDecisions,
            pendingConflicts = pendingConflicts,
            matchedEntityIds = matchedEntityIds,
            matchedSegmentIds = matchedSegmentIds,
            notes = notes
        )
    }

    companion object {
        private val STOP_WORDS = setOf(
            "meeting", "sync", "call", "weekly", "daily", "monthly", "standup",
            "review", "update", "check", "checkin", "catchup", "chat", "with",
            "and", "the", "for", "from", "about", "zoom", "teams", "meet",
            "google", "calendar", "invite", "gmail", "outlook", "yahoo", "icloud"
        )

        private val NON_TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF]+")
        private val EMAIL_SPLIT = Regex("[._+\\-]+")

        fun extractSearchTokens(meeting: UpcomingMeeting): List<String> {
            val tokens = LinkedHashSet<String>()

            fun addToken(raw: String) {
                val cleaned = raw.trim().lowercase(Locale.ROOT)
                if (cleaned.length >= 3 && cleaned !in STOP_WORDS) {
                    tokens.add(cleaned)
                }
            }

            meeting.title.split(NON_TOKEN_SPLIT).forEach(::addToken)

            for (attendee in meeting.attendees) {
                val name = attendee.name.trim()
                if (name.contains(' ')) {
                    addToken(name)
                }
                name.split(NON_TOKEN_SPLIT).forEach(::addToken)

                val localPart = attendee.email.substringBefore('@')
                if (localPart.isNotBlank()) {
                    localPart.split(EMAIL_SPLIT).forEach(::addToken)
                }
            }

            return tokens.take(16)
        }

        fun buildDossierFromData(
            meeting: UpcomingMeeting,
            activeCommitments: List<Commitment>,
            activeDecisions: List<Decision>,
            pendingConflicts: List<Conflict>,
            matchedEntityIds: Set<String>,
            matchedSegmentIds: Set<String>,
            notes: List<NoteFile>
        ): MeetingDossier {
            val tokens = extractSearchTokens(meeting)

            fun matchesText(text: String?): Boolean {
                if (text.isNullOrBlank() || tokens.isEmpty()) return false
                val lower = text.lowercase(Locale.ROOT)
                return tokens.any { token -> lower.contains(token) }
            }

            val matchedCommitments = activeCommitments.filter { c ->
                (c.ownerEntityId != null && c.ownerEntityId in matchedEntityIds) ||
                    (c.projectEntityId != null && c.projectEntityId in matchedEntityIds) ||
                    c.sourceSegmentId in matchedSegmentIds ||
                    matchesText(c.ownerText) ||
                    matchesText(c.action)
            }

            val waitingOnThem = matchedCommitments
                .filter { CommitmentRepository.isWaitingOnOther(it.ownerText) }
                .take(8)
            val youOweThem = matchedCommitments
                .filter { !CommitmentRepository.isWaitingOnOther(it.ownerText) }
                .take(8)

            val matchedDecisions = activeDecisions.filter { d ->
                (d.projectEntityId != null && d.projectEntityId in matchedEntityIds) ||
                    d.sourceSegmentId in matchedSegmentIds ||
                    matchesText(d.statement) ||
                    matchesText(d.reason)
            }.sortedByDescending { it.decidedAt ?: it.createdAt }
                .take(5)

            val matchedObjectIds = buildSet {
                matchedCommitments.forEach {
                    add(it.id)
                    add(it.memoryObjectId)
                }
                matchedDecisions.forEach {
                    add(it.id)
                    add(it.memoryObjectId)
                }
            }

            val matchedConflicts = pendingConflicts.filter { conflict ->
                val segIds = parseJsonIdArray(conflict.sourceSegmentIds)
                val objIds = parseJsonIdArray(conflict.objectIds)
                segIds.any { it in matchedSegmentIds } || objIds.any { it in matchedObjectIds }
            }.sortedByDescending { it.latestObservedAt }
                .take(3)

            val noteHits = notes.mapNotNull { note ->
                if (tokens.isEmpty()) return@mapNotNull null
                val titleLower = note.displayTitle.lowercase(Locale.ROOT)
                val metaLower = (note.category + " " + note.tags.joinToString(" ")).lowercase(Locale.ROOT)
                val contentLower = note.content.lowercase(Locale.ROOT)
                var score = 0
                var firstMatchToken: String? = null
                for (token in tokens) {
                    if (titleLower.contains(token)) {
                        score += 3
                        if (firstMatchToken == null) firstMatchToken = token
                    }
                    if (metaLower.contains(token)) {
                        score += 2
                        if (firstMatchToken == null) firstMatchToken = token
                    }
                    if (contentLower.contains(token)) {
                        score += 1
                        if (firstMatchToken == null) firstMatchToken = token
                    }
                }
                if (score <= 0) return@mapNotNull null
                val snippet = extractSnippet(note.content, firstMatchToken, note.preview)
                score to DossierNoteHit(
                    fileName = note.fileName,
                    displayTitle = note.displayTitle,
                    snippet = snippet,
                    lastModified = note.lastModified
                )
            }
                .sortedByDescending { it.first }
                .take(5)
                .map { it.second }

            return MeetingDossier(
                meeting = meeting,
                youOweThem = youOweThem,
                waitingOnThem = waitingOnThem,
                pastDecisions = matchedDecisions,
                openConflicts = matchedConflicts,
                relatedNotes = noteHits,
                matchedTopics = tokens
            )
        }

        private fun parseJsonIdArray(json: String): List<String> {
            return try {
                val arr = JSONArray(json)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val value = arr.optString(i)
                        if (value.isNotBlank()) add(value)
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun extractSnippet(content: String, token: String?, fallback: String): String {
            if (content.isBlank() || token.isNullOrBlank()) {
                return fallback.trim().take(140)
            }
            val normalized = content.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
            val idx = normalized.lowercase(Locale.ROOT).indexOf(token.lowercase(Locale.ROOT))
            if (idx < 0) return normalized.take(140)
            val start = (idx - 50).coerceAtLeast(0)
            val end = (idx + token.length + 90).coerceAtMost(normalized.length)
            val prefix = if (start > 0) "…" else ""
            val suffix = if (end < normalized.length) "…" else ""
            return prefix + normalized.substring(start, end).trim() + suffix
        }
    }
}
