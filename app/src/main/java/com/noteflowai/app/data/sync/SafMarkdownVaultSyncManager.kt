package com.noteflowai.app.data.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.NoteRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VaultDocument(
    val id: String,
    val displayName: String,
    val lastModified: Long
)

interface VaultFolderStore {
    fun listMarkdownFiles(): List<VaultDocument>
    fun readText(docId: String): String
    fun writeText(docId: String, text: String): Long
    fun createMarkdownFile(displayName: String, text: String): VaultDocument?
}

data class VaultSyncEntry(
    val localHash: String,
    val remoteHash: String,
    val lastSyncedEpoch: Long
)

data class VaultSyncResult(
    val success: Boolean,
    val pushed: Int = 0,
    val pulled: Int = 0,
    val conflicts: Int = 0,
    val unchanged: Int = 0,
    val message: String = ""
)

class SafVaultFolderStore(
    private val context: Context,
    private val treeUri: Uri
) : VaultFolderStore {

    private val resolver = context.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    override fun listMarkdownFiles(): List<VaultDocument> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val docs = mutableListOf<VaultDocument>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext()) {
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                if (name.startsWith(".") || !name.endsWith(".md", ignoreCase = true)) continue
                val id = if (idIdx >= 0) cursor.getString(idIdx).orEmpty() else continue
                val lastMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                docs.add(VaultDocument(id = id, displayName = name, lastModified = lastMod))
            }
        }
        return docs
    }

    override fun readText(docId: String): String {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return resolver.openInputStream(docUri)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: ""
    }

    override fun writeText(docId: String, text: String): Long {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        resolver.openOutputStream(docUri, "wt")?.use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: throw IllegalStateException("Cannot open vault document for writing")
        return System.currentTimeMillis()
    }

    override fun createMarkdownFile(displayName: String, text: String): VaultDocument? {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val createdUri = DocumentsContract.createDocument(resolver, parentUri, "text/markdown", displayName)
            ?: return null
        resolver.openOutputStream(createdUri, "wt")?.use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        val docId = DocumentsContract.getDocumentId(createdUri)
        return VaultDocument(id = docId, displayName = displayName, lastModified = System.currentTimeMillis())
    }
}

class SafMarkdownVaultSyncManager(private val context: Context) {

    private val gson = Gson()
    private val manifestFile = File(context.filesDir, "vault_sync_manifest.json")

    suspend fun sync(treeUri: Uri, noteRepository: NoteRepository): VaultSyncResult =
        withContext(Dispatchers.IO) {
            try {
                val store = SafVaultFolderStore(context, treeUri)
                val localNotes = noteRepository.getAllNotesWithContent()
                val manifest = loadManifest()

                val result = syncWithStore(
                    store = store,
                    localNotes = localNotes,
                    manifest = manifest,
                    saveLocalNote = { fileName, body, category, tags, pinned, overwriteMetadata ->
                        noteRepository.saveNote(
                            fileName = fileName,
                            content = body,
                            category = category,
                            tags = tags,
                            pinned = pinned,
                            overwriteMetadata = overwriteMetadata
                        )
                    }
                )
                saveManifest(manifest)
                result
            } catch (e: SecurityException) {
                VaultSyncResult(
                    success = false,
                    message = "Vault folder permission lost. Please reconnect the folder."
                )
            } catch (e: Exception) {
                VaultSyncResult(
                    success = false,
                    message = "Vault sync failed: ${e.message}"
                )
            }
        }

    private fun loadManifest(): MutableMap<String, VaultSyncEntry> {
        if (!manifestFile.exists()) return mutableMapOf()
        return try {
            val type = object : TypeToken<MutableMap<String, VaultSyncEntry>>() {}.type
            gson.fromJson(manifestFile.readText(Charsets.UTF_8), type) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveManifest(manifest: Map<String, VaultSyncEntry>) {
        try {
            manifestFile.writeText(gson.toJson(manifest), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    companion object {
        suspend fun syncWithStore(
            store: VaultFolderStore,
            localNotes: List<NoteFile>,
            manifest: MutableMap<String, VaultSyncEntry>,
            saveLocalNote: suspend (
                fileName: String,
                body: String,
                category: String,
                tags: List<String>,
                pinned: Boolean,
                overwriteMetadata: Boolean
            ) -> Unit,
            nowMs: Long = System.currentTimeMillis()
        ): VaultSyncResult {
            val localByMdName = localNotes.associateBy {
                MarkdownFrontmatterCodec.toMarkdownFileName(it.fileName)
            }
            val remoteByName = store.listMarkdownFiles().associateBy { it.displayName }
            val allNames = (localByMdName.keys + remoteByName.keys).sorted()

            var pushed = 0
            var pulled = 0
            var conflicts = 0
            var unchanged = 0

            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date(nowMs))

            for (mdName in allNames) {
                val localNote = localByMdName[mdName]
                val remoteDoc = remoteByName[mdName]

                when {
                    localNote != null && remoteDoc == null -> {
                        val encoded = MarkdownFrontmatterCodec.encode(localNote)
                        val created = store.createMarkdownFile(mdName, encoded)
                        if (created != null) {
                            val hash = MarkdownFrontmatterCodec.contentHash(encoded)
                            manifest[mdName] = VaultSyncEntry(
                                localHash = hash,
                                remoteHash = hash,
                                lastSyncedEpoch = nowMs
                            )
                            pushed++
                        }
                    }

                    localNote == null && remoteDoc != null -> {
                        val remoteText = store.readText(remoteDoc.id)
                        val parsed = MarkdownFrontmatterCodec.decode(remoteText, mdName)
                        val noteFileName = MarkdownFrontmatterCodec.toNoteFileName(mdName)
                        saveLocalNote(
                            noteFileName,
                            parsed.body,
                            parsed.category,
                            parsed.tags,
                            parsed.pinned,
                            parsed.hasFrontmatter
                        )
                        val simulatedLocal = NoteFile(
                            fileName = noteFileName,
                            lastModified = parsed.updatedAt,
                            preview = parsed.body.take(100),
                            content = parsed.body,
                            category = parsed.category,
                            pinned = parsed.pinned,
                            tags = parsed.tags,
                            createdAt = parsed.createdAt
                        )
                        val localHash = MarkdownFrontmatterCodec.contentHash(
                            MarkdownFrontmatterCodec.encode(simulatedLocal)
                        )
                        val remoteHash = MarkdownFrontmatterCodec.contentHash(remoteText)
                        manifest[mdName] = VaultSyncEntry(
                            localHash = localHash,
                            remoteHash = remoteHash,
                            lastSyncedEpoch = nowMs
                        )
                        pulled++
                    }

                    localNote != null && remoteDoc != null -> {
                        val encodedLocal = MarkdownFrontmatterCodec.encode(localNote)
                        val localFullHash = MarkdownFrontmatterCodec.contentHash(encodedLocal)
                        val localBodyHash = MarkdownFrontmatterCodec.contentHash(localNote.content)

                        val remoteText = store.readText(remoteDoc.id)
                        val remoteHash = MarkdownFrontmatterCodec.contentHash(remoteText)
                        val parsedRemote = MarkdownFrontmatterCodec.decode(remoteText, mdName)
                        val remoteBodyHash = MarkdownFrontmatterCodec.contentHash(parsedRemote.body)

                        val semanticallySame = remoteHash == localFullHash || (
                            remoteBodyHash == localBodyHash &&
                                parsedRemote.category == localNote.category &&
                                parsedRemote.tags == localNote.tags &&
                                parsedRemote.pinned == localNote.pinned
                            )

                        if (semanticallySame) {
                            manifest[mdName] = VaultSyncEntry(
                                localHash = localFullHash,
                                remoteHash = remoteHash,
                                lastSyncedEpoch = nowMs
                            )
                            unchanged++
                            continue
                        }

                        val prev = manifest[mdName]
                        val localChanged = prev == null || prev.localHash != localFullHash
                        val remoteChanged = prev == null || prev.remoteHash != remoteHash

                        when {
                            localChanged && !remoteChanged -> {
                                store.writeText(remoteDoc.id, encodedLocal)
                                manifest[mdName] = VaultSyncEntry(
                                    localHash = localFullHash,
                                    remoteHash = localFullHash,
                                    lastSyncedEpoch = nowMs
                                )
                                pushed++
                            }

                            !localChanged && remoteChanged -> {
                                saveLocalNote(
                                    localNote.fileName,
                                    parsedRemote.body,
                                    if (parsedRemote.hasFrontmatter) parsedRemote.category else localNote.category,
                                    if (parsedRemote.hasFrontmatter) parsedRemote.tags else localNote.tags,
                                    if (parsedRemote.hasFrontmatter) parsedRemote.pinned else localNote.pinned,
                                    parsedRemote.hasFrontmatter
                                )
                                val mergedNote = localNote.copy(
                                    content = parsedRemote.body,
                                    category = if (parsedRemote.hasFrontmatter) parsedRemote.category else localNote.category,
                                    tags = if (parsedRemote.hasFrontmatter) parsedRemote.tags else localNote.tags,
                                    pinned = if (parsedRemote.hasFrontmatter) parsedRemote.pinned else localNote.pinned
                                )
                                val newLocalHash = MarkdownFrontmatterCodec.contentHash(
                                    MarkdownFrontmatterCodec.encode(mergedNote)
                                )
                                manifest[mdName] = VaultSyncEntry(
                                    localHash = newLocalHash,
                                    remoteHash = remoteHash,
                                    lastSyncedEpoch = nowMs
                                )
                                pulled++
                            }

                            else -> {
                                // Both sides changed (or initial sync mismatch): keep newer as primary,
                                // preserve the other side as a conflict copy so zero edits are lost.
                                val stem = mdName.removeSuffix(".md").removeSuffix(".MD")
                                val conflictName = "${stem}_conflict_${stamp}.md"
                                if (localNote.lastModifiedEpoch >= remoteDoc.lastModified) {
                                    store.createMarkdownFile(conflictName, remoteText)
                                    store.writeText(remoteDoc.id, encodedLocal)
                                    manifest[mdName] = VaultSyncEntry(
                                        localHash = localFullHash,
                                        remoteHash = localFullHash,
                                        lastSyncedEpoch = nowMs
                                    )
                                } else {
                                    store.createMarkdownFile(conflictName, encodedLocal)
                                    saveLocalNote(
                                        localNote.fileName,
                                        parsedRemote.body,
                                        if (parsedRemote.hasFrontmatter) parsedRemote.category else localNote.category,
                                        if (parsedRemote.hasFrontmatter) parsedRemote.tags else localNote.tags,
                                        if (parsedRemote.hasFrontmatter) parsedRemote.pinned else localNote.pinned,
                                        parsedRemote.hasFrontmatter
                                    )
                                    val mergedNote = localNote.copy(
                                        content = parsedRemote.body,
                                        category = if (parsedRemote.hasFrontmatter) parsedRemote.category else localNote.category,
                                        tags = if (parsedRemote.hasFrontmatter) parsedRemote.tags else localNote.tags,
                                        pinned = if (parsedRemote.hasFrontmatter) parsedRemote.pinned else localNote.pinned
                                    )
                                    val newLocalHash = MarkdownFrontmatterCodec.contentHash(
                                        MarkdownFrontmatterCodec.encode(mergedNote)
                                    )
                                    manifest[mdName] = VaultSyncEntry(
                                        localHash = newLocalHash,
                                        remoteHash = remoteHash,
                                        lastSyncedEpoch = nowMs
                                    )
                                }
                                conflicts++
                            }
                        }
                    }
                }
            }

            val summary = if (conflicts > 0) {
                "Synced: $pushed pushed, $pulled pulled, $conflicts conflict copy saved"
            } else {
                "Synced: $pushed pushed, $pulled pulled, $unchanged unchanged"
            }

            return VaultSyncResult(
                success = true,
                pushed = pushed,
                pulled = pulled,
                conflicts = conflicts,
                unchanged = unchanged,
                message = summary
            )
        }
    }
}
