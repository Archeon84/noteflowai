package com.noteflowai.app.data.mcp

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.noteflowai.app.data.NoteRepository
import com.noteflowai.app.data.calendar.CalendarMeetingReader
import com.noteflowai.app.data.calendar.MeetingAttendee
import com.noteflowai.app.data.calendar.UpcomingMeeting
import com.noteflowai.app.data.displayTitle
import com.noteflowai.app.data.memory.repository.CommitmentRepository
import com.noteflowai.app.data.memory.repository.ConflictRepository
import com.noteflowai.app.data.memory.repository.DecisionRepository
import com.noteflowai.app.data.memory.service.PreMeetingDossierService
import com.noteflowai.app.data.search.NoteSearchIndex
import com.noteflowai.app.data.search.SqliteFtsSearchStore
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Strictly read-only Android implementation of [McpToolBackend].
 * Never makes outbound network calls and gracefully degrades if SQLCipher is unavailable.
 */
class NoteFlowMcpBackend(private val context: Context) : McpToolBackend {

    private val appContext = context.applicationContext
    private val noteRepository = NoteRepository.getInstance(appContext)
    private val searchIndex = NoteSearchIndex().apply {
        runCatching { attachFtsStore(SqliteFtsSearchStore.getInstance(appContext)) }
    }

    override suspend fun searchNotes(query: String, limit: Int): JsonObject {
        val notes = noteRepository.getAllNotesWithContent()
        val notesByName = notes.associateBy { it.fileName }
        searchIndex.rebuildIndex(notes)
        val hits = searchIndex.search(query, maxResults = limit)

        val arr = JsonArray()
        for (hit in hits) {
            val note = notesByName[hit.fileName]
            arr.add(JsonObject().apply {
                addProperty("fileName", hit.fileName)
                addProperty("title", hit.title)
                addProperty("score", hit.score)
                addProperty("excerpt", hit.excerpt)
                addProperty("category", note?.category ?: "Uncategorized")
                addProperty("lastModified", note?.lastModified.orEmpty())
                add("tags", JsonArray().apply { note?.tags?.forEach { add(it) } })
            })
        }
        return JsonObject().apply {
            addProperty("query", query)
            addProperty("count", arr.size())
            add("results", arr)
        }
    }

    override suspend fun readNote(fileName: String): JsonObject {
        val note = noteRepository.getNoteFile(fileName)
            ?: return JsonObject().apply {
                addProperty("error", "Note not found: $fileName")
            }
        val content = noteRepository.readNote(fileName)
        return JsonObject().apply {
            addProperty("fileName", note.fileName)
            addProperty("title", note.displayTitle)
            addProperty("category", note.category)
            addProperty("pinned", note.pinned)
            addProperty("createdAt", note.createdAt)
            addProperty("lastModified", note.lastModified)
            add("tags", JsonArray().apply { note.tags.forEach { add(it) } })
            addProperty("content", content)
        }
    }

    override suspend fun listCommitments(filter: String, limit: Int): JsonObject {
        val arr = JsonArray()
        var unavailable = false
        try {
            val repo = CommitmentRepository(appContext)
            val items = when (filter.lowercase(Locale.ROOT)) {
                "overdue" -> repo.getOverdue()
                "waiting" -> repo.getActive().filter { CommitmentRepository.isWaitingOnOther(it.ownerText) }
                "completed" -> repo.getCompleted()
                "due_soon" -> repo.getDueSoon(TimeUnit.DAYS.toMillis(7))
                else -> repo.getActive()
            }
            for (c in items.take(limit)) {
                arr.add(JsonObject().apply {
                    addProperty("id", c.id)
                    addProperty("action", c.action)
                    addProperty("owner", c.ownerText ?: "Me")
                    addProperty("status", c.status.name)
                    c.dueAt?.let { addProperty("dueAt", it) }
                    addProperty("waitingOnOther", CommitmentRepository.isWaitingOnOther(c.ownerText))
                })
            }
        } catch (_: UnsatisfiedLinkError) {
            unavailable = true
        } catch (_: Exception) {
            unavailable = true
        }
        return JsonObject().apply {
            addProperty("filter", filter)
            addProperty("count", arr.size())
            if (unavailable) addProperty("note", "Memory database unavailable")
            add("commitments", arr)
        }
    }

    override suspend fun listDecisions(limit: Int): JsonObject {
        val arr = JsonArray()
        var unavailable = false
        try {
            val items = DecisionRepository(appContext).getActive()
            for (d in items.take(limit)) {
                arr.add(JsonObject().apply {
                    addProperty("id", d.id)
                    addProperty("statement", d.statement)
                    d.reason?.takeIf { it.isNotBlank() }?.let { addProperty("reason", it) }
                    addProperty("status", d.status.name)
                    d.decidedAt?.let { addProperty("decidedAt", it) }
                })
            }
        } catch (_: UnsatisfiedLinkError) {
            unavailable = true
        } catch (_: Exception) {
            unavailable = true
        }
        return JsonObject().apply {
            addProperty("count", arr.size())
            if (unavailable) addProperty("note", "Memory database unavailable")
            add("decisions", arr)
        }
    }

    override suspend fun listConflicts(limit: Int): JsonObject {
        val arr = JsonArray()
        var unavailable = false
        try {
            val items = ConflictRepository(appContext).getPending()
            for (cf in items.take(limit)) {
                arr.add(JsonObject().apply {
                    addProperty("id", cf.id)
                    addProperty("conflictType", cf.conflictType)
                    addProperty("status", cf.status.name)
                    addProperty("firstObservedAt", cf.firstObservedAt)
                    addProperty("latestObservedAt", cf.latestObservedAt)
                })
            }
        } catch (_: UnsatisfiedLinkError) {
            unavailable = true
        } catch (_: Exception) {
            unavailable = true
        }
        return JsonObject().apply {
            addProperty("count", arr.size())
            if (unavailable) addProperty("note", "Memory database unavailable")
            add("conflicts", arr)
        }
    }

    override suspend fun getPreMeetingDossier(title: String?, attendees: List<String>): JsonObject {
        val meeting = if (!title.isNullOrBlank()) {
            UpcomingMeeting(
                eventId = 0L,
                title = title,
                description = "",
                startEpochMs = System.currentTimeMillis(),
                endEpochMs = System.currentTimeMillis() + 3_600_000L,
                location = "",
                attendees = attendees.map { raw ->
                    if (raw.contains('@')) MeetingAttendee("", raw.trim())
                    else MeetingAttendee(raw.trim(), "")
                }
            )
        } else {
            CalendarMeetingReader.getUpcomingMeetings(appContext, windowHours = 24, limit = 1).firstOrNull()
                ?: return JsonObject().apply {
                    addProperty("message", "No upcoming calendar meeting found. Pass `title` and optional `attendees`, or grant Calendar permission in NoteFlowAI.")
                }
        }

        val dossier = PreMeetingDossierService(appContext).buildDossier(meeting)
        return JsonObject().apply {
            addProperty("meetingTitle", dossier.meeting.title)
            addProperty("isEmpty", dossier.isEmpty)
            add("youOweThem", JsonArray().apply {
                dossier.youOweThem.forEach { c ->
                    add(JsonObject().apply {
                        addProperty("action", c.action)
                        c.dueAt?.let { addProperty("dueAt", it) }
                    })
                }
            })
            add("waitingOnThem", JsonArray().apply {
                dossier.waitingOnThem.forEach { c ->
                    add(JsonObject().apply {
                        addProperty("action", c.action)
                        c.ownerText?.let { addProperty("owner", it) }
                    })
                }
            })
            add("pastDecisions", JsonArray().apply {
                dossier.pastDecisions.forEach { d ->
                    add(JsonObject().apply {
                        addProperty("statement", d.statement)
                        d.reason?.let { addProperty("reason", it) }
                    })
                }
            })
            add("relatedNotes", JsonArray().apply {
                dossier.relatedNotes.forEach { n ->
                    add(JsonObject().apply {
                        addProperty("fileName", n.fileName)
                        addProperty("title", n.displayTitle)
                        addProperty("snippet", n.snippet)
                    })
                }
            })
        }
    }
}
