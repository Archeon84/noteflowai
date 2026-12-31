package com.noteflowai.app.data.sync

import com.noteflowai.app.data.NoteFile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafMarkdownVaultSyncTest {

    private class FakeVaultFolderStore : VaultFolderStore {
        private var seq = 1
        data class Entry(val id: String, var name: String, var text: String, var lastModified: Long)

        val entries = LinkedHashMap<String, Entry>()

        override fun listMarkdownFiles(): List<VaultDocument> =
            entries.values.map { VaultDocument(it.id, it.name, it.lastModified) }

        override fun readText(docId: String): String =
            entries.values.first { it.id == docId }.text

        override fun writeText(docId: String, text: String): Long {
            val e = entries.values.first { it.id == docId }
            e.text = text
            e.lastModified += 1000L
            return e.lastModified
        }

        override fun createMarkdownFile(displayName: String, text: String): VaultDocument {
            val id = "doc_${seq++}"
            val entry = Entry(id, displayName, text, 1000L)
            entries[displayName] = entry
            return VaultDocument(id, displayName, entry.lastModified)
        }

        fun seedRemote(name: String, text: String, lastModified: Long) {
            val id = "doc_${seq++}"
            entries[name] = Entry(id, name, text, lastModified)
        }
    }

    @Test
    fun syncWithStore_pushesLocalPullsRemoteAndSecondSyncIsNoOp() = runTest {
        val store = FakeVaultFolderStore()
        store.seedRemote("Remote_Note.md", "Hello from Obsidian", lastModified = 5000L)

        val localNotes = mutableListOf(
            NoteFile(
                fileName = "Local_Note.json",
                lastModified = "Dec 30, 2026 10:00",
                preview = "Local content",
                content = "Local content",
                category = "Work",
                tags = listOf("sync"),
                lastModifiedEpoch = 4000L
            )
        )
        val manifest = mutableMapOf<String, VaultSyncEntry>()

        val saveLocal: suspend (String, String, String, List<String>, Boolean, Boolean) -> Unit =
            { fileName, body, category, tags, pinned, _ ->
                localNotes.removeAll { it.fileName == fileName }
                localNotes.add(
                    NoteFile(
                        fileName = fileName,
                        lastModified = "",
                        preview = body.take(100),
                        content = body,
                        category = category,
                        pinned = pinned,
                        tags = tags,
                        lastModifiedEpoch = 6000L
                    )
                )
            }

        val first = SafMarkdownVaultSyncManager.syncWithStore(
            store = store,
            localNotes = localNotes,
            manifest = manifest,
            saveLocalNote = saveLocal,
            nowMs = 10_000L
        )
        assertTrue(first.success)
        assertEquals(1, first.pushed)
        assertEquals(1, first.pulled)
        assertEquals(0, first.conflicts)
        assertTrue(store.entries.containsKey("Local_Note.md"))
        assertTrue(localNotes.any { it.fileName == "Remote_Note.json" && it.content == "Hello from Obsidian" })

        val second = SafMarkdownVaultSyncManager.syncWithStore(
            store = store,
            localNotes = localNotes,
            manifest = manifest,
            saveLocalNote = saveLocal,
            nowMs = 20_000L
        )
        assertEquals(0, second.pushed)
        assertEquals(0, second.pulled)
        assertEquals(0, second.conflicts)
        assertEquals(2, second.unchanged)
    }

    @Test
    fun syncWithStore_pushesLocalEditAndPullsRemoteEdit() = runTest {
        val store = FakeVaultFolderStore()
        val localNotes = mutableListOf(
            NoteFile(
                fileName = "Alpha.json",
                lastModified = "",
                preview = "v1",
                content = "Alpha v1",
                category = "Work",
                lastModifiedEpoch = 1000L
            ),
            NoteFile(
                fileName = "Beta.json",
                lastModified = "",
                preview = "v1",
                content = "Beta v1",
                category = "Work",
                lastModifiedEpoch = 1000L
            )
        )
        val manifest = mutableMapOf<String, VaultSyncEntry>()
        val saveLocal: suspend (String, String, String, List<String>, Boolean, Boolean) -> Unit =
            { fileName, body, category, tags, pinned, _ ->
                localNotes.removeAll { it.fileName == fileName }
                localNotes.add(
                    NoteFile(fileName, "", body.take(100), body, category, pinned, tags, 3000L)
                )
            }

        SafMarkdownVaultSyncManager.syncWithStore(store, localNotes, manifest, saveLocal, nowMs = 2000L)

        // Edit Alpha locally only
        localNotes[0] = localNotes[0].copy(content = "Alpha v2 local", lastModifiedEpoch = 5000L)
        // Edit Beta remotely only
        val betaRemote = store.entries["Beta.md"]!!
        betaRemote.text = MarkdownFrontmatterCodec.encode(localNotes[1].copy(content = "Beta v2 remote"))
        betaRemote.lastModified = 5000L

        val result = SafMarkdownVaultSyncManager.syncWithStore(store, localNotes, manifest, saveLocal, nowMs = 6000L)
        assertEquals(1, result.pushed)
        assertEquals(1, result.pulled)
        assertEquals(0, result.conflicts)
        assertTrue(store.entries["Alpha.md"]!!.text.contains("Alpha v2 local"))
        assertEquals("Beta v2 remote", localNotes.first { it.fileName == "Beta.json" }.content)
    }

    @Test
    fun syncWithStore_simultaneousEdit_preservesConflictCopy() = runTest {
        val store = FakeVaultFolderStore()
        val localNotes = mutableListOf(
            NoteFile(
                fileName = "Shared.json",
                lastModified = "",
                preview = "base",
                content = "Base content",
                category = "Work",
                lastModifiedEpoch = 1000L
            )
        )
        val manifest = mutableMapOf<String, VaultSyncEntry>()
        val saveLocal: suspend (String, String, String, List<String>, Boolean, Boolean) -> Unit =
            { fileName, body, category, tags, pinned, _ ->
                localNotes.removeAll { it.fileName == fileName }
                localNotes.add(
                    NoteFile(fileName, "", body.take(100), body, category, pinned, tags, 9000L)
                )
            }

        SafMarkdownVaultSyncManager.syncWithStore(store, localNotes, manifest, saveLocal, nowMs = 2000L)

        // Both edit simultaneously
        localNotes[0] = localNotes[0].copy(content = "Local edit", lastModifiedEpoch = 8000L)
        val remoteEntry = store.entries["Shared.md"]!!
        remoteEntry.text = MarkdownFrontmatterCodec.encode(localNotes[0].copy(content = "Remote edit"))
        remoteEntry.lastModified = 4000L

        val result = SafMarkdownVaultSyncManager.syncWithStore(store, localNotes, manifest, saveLocal, nowMs = 10_000L)
        assertEquals(1, result.conflicts)
        assertTrue(store.entries["Shared.md"]!!.text.contains("Local edit"))
        val conflictEntry = store.entries.values.firstOrNull { it.name.contains("_conflict_") }
        assertTrue("Expected conflict copy to be created", conflictEntry != null)
        assertTrue(conflictEntry!!.text.contains("Remote edit"))
    }
}
