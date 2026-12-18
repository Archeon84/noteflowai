package com.noteflowai.app.data.importer

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.noteflowai.app.security.EncryptedFileStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * SHA-256 content-addressed parse cache for local media/document importers
 * (adapted from RAG-Anything's `processor_cache.py` & `_fingerprint_local_file`).
 *
 * Avoids redundant PDFBox, Apache POI, and ML Kit OCR runs when the same binary
 * file is imported or queried more than once. Persists via [EncryptedFileStore].
 */
class MediaParseCache(
    private val storageFile: File? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        private const val BUFFER_SIZE = 32768

        fun computeSha256(inputStream: InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = inputStream.read(buf)
                if (read == -1) break
                md.update(buf, 0, read)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun computeSha256(file: File): String? {
            if (!file.exists() || !file.isFile) return null
            return runCatching {
                file.inputStream().use { computeSha256(it) }
            }.getOrNull()
        }

        fun computeSha256(context: Context, input: ImportInput): String? {
            input.file?.let { f -> computeSha256(f)?.let { return it } }
            val uri: Uri = input.uri ?: return null
            return runCatching {
                context.contentResolver.openInputStream(uri)?.use { computeSha256(it) }
            }.getOrNull()
        }
    }

    data class CachedParse(
        val key: String,
        val sha256: String,
        val format: String,
        val title: String,
        val text: String,
        val wordCount: Int,
        val charCount: Int,
        val cachedAtMs: Long = System.currentTimeMillis()
    )

    private data class PersistedState(
        val entries: List<CachedParse> = emptyList()
    )

    private val gson = Gson()
    private val lock = Any()
    private val lru = LinkedHashMap<String, CachedParse>(maxEntries, 0.75f, true)

    init {
        loadFromDisk()
    }

    fun get(sha256: String, importerTag: String): CachedParse? = synchronized(lock) {
        if (sha256.isBlank()) return null
        lru["$importerTag:$sha256"]
    }

    fun put(
        sha256: String,
        importerTag: String,
        result: ImportResult.Success
    ) {
        if (sha256.isBlank() || result.text.isBlank()) return
        synchronized(lock) {
            val k = "$importerTag:$sha256"
            lru[k] = CachedParse(
                key = k,
                sha256 = sha256,
                format = result.format,
                title = result.title,
                text = result.text,
                wordCount = result.wordCount,
                charCount = result.charCount
            )
            while (lru.size > maxEntries) {
                val eldest = lru.keys.firstOrNull() ?: break
                lru.remove(eldest)
            }
            persistLocked()
        }
    }

    fun clear() = synchronized(lock) {
        lru.clear()
        persistLocked()
    }

    fun size(): Int = synchronized(lock) { lru.size }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val state = gson.fromJson(EncryptedFileStore.readText(file), PersistedState::class.java) ?: return
            synchronized(lock) {
                lru.clear()
                for (entry in state.entries) {
                    lru[entry.key] = entry
                }
            }
        } catch (_: Exception) {
            // Corrupt cache is safe to ignore.
        }
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        EncryptedFileStore.writeText(file, gson.toJson(PersistedState(lru.values.toList())))
    }
}
