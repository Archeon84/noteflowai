package com.noteflowai.app.data.search

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.displayTitle
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.security.SecureRandom
import kotlin.math.max

/**
 * Encrypted SQLite FTS5 search index with automatic FTS4 fallback for environments
 * without FTS5 (such as Robolectric 4.18.1's native SQLite runtime).
 *
 * Pre-tokenizes all fields through the caller's Unicode+CJK tokenizer so CJK
 * unigrams/bigrams are searchable identically across both FTS5 and FTS4.
 */
class SqliteFtsSearchStore internal constructor(
    private val openHelper: SupportSQLiteOpenHelper
) {
    companion object {
        private const val TAG = "SqliteFtsSearchStore"
        const val DB_NAME = "noteflow_search_fts.db"
        private const val DB_VERSION = 1
        private const val ENC_FTS_DB_PASSPHRASE = "enc_fts_db_passphrase"
        private const val EXCERPT_WINDOW = 120

        @Volatile
        private var INSTANCE: SqliteFtsSearchStore? = null

        fun getInstance(context: Context): SqliteFtsSearchStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: create(context.applicationContext).also { INSTANCE = it }
            }
        }

        private fun create(context: Context): SqliteFtsSearchStore {
            val callback = object : SupportSQLiteOpenHelper.Callback(DB_VERSION) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    ensureSchema(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    ensureSchema(db)
                }
            }

            val config = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DB_NAME)
                .callback(callback)
                .build()

            val helper = try {
                System.loadLibrary("sqlcipher")
                SupportOpenHelperFactory(ftsDbPassphrase(context)).create(config)
            } catch (_: UnsatisfiedLinkError) {
                // Robolectric / JVM fallback (no libsqlcipher.so)
                FrameworkSQLiteOpenHelperFactory().create(config)
            }
            return SqliteFtsSearchStore(helper)
        }

        internal fun createInMemoryForTest(context: Context): SqliteFtsSearchStore {
            val callback = object : SupportSQLiteOpenHelper.Callback(DB_VERSION) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    ensureSchema(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    ensureSchema(db)
                }
            }
            val config = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(callback)
                .build()
            return SqliteFtsSearchStore(FrameworkSQLiteOpenHelperFactory().create(config))
        }

        private fun ensureSchema(db: SupportSQLiteDatabase): Boolean {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS notes_fts_meta (
                    file_name TEXT NOT NULL PRIMARY KEY,
                    title TEXT NOT NULL,
                    preview TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    last_modified_epoch INTEGER NOT NULL,
                    full_text TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS notes_fts_info (
                    key TEXT NOT NULL PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent()
            )

            val existingMode = queryFtsMode(db)
            if (existingMode != null) {
                return existingMode == "fts5"
            }

            val useFts5 = try {
                db.execSQL(
                    """
                    CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(
                        file_name UNINDEXED,
                        title_tok,
                        tags_tok,
                        category_tok,
                        outline_tok,
                        preview_tok,
                        content_tok,
                        tokenize='unicode61'
                    )
                    """.trimIndent()
                )
                true
            } catch (_: SQLiteException) {
                db.execSQL(
                    """
                    CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts4(
                        file_name,
                        title_tok,
                        tags_tok,
                        category_tok,
                        outline_tok,
                        preview_tok,
                        content_tok,
                        tokenize=unicode61
                    )
                    """.trimIndent()
                )
                false
            }

            val cv = ContentValues().apply {
                put("key", "engine")
                put("value", if (useFts5) "fts5" else "fts4")
            }
            db.insert("notes_fts_info", SQLiteDatabase.CONFLICT_REPLACE, cv)
            return useFts5
        }

        private fun queryFtsMode(db: SupportSQLiteDatabase): String? {
            return try {
                db.query("SELECT value FROM notes_fts_info WHERE key = 'engine'").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun ftsDbPassphrase(context: Context): ByteArray {
            val prefs = try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    "noteflow_secure_prefs",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                if (!com.noteflowai.app.BuildConfig.DEBUG ||
                    !com.noteflowai.app.security.AppSignatureVerifier.isTestEnvironment()
                ) {
                    throw IllegalStateException(
                        "Android KeyStore unavailable; refusing insecure plaintext storage fallback",
                        e
                    )
                }
                context.getSharedPreferences("noteflow_secure_prefs_fallback", Context.MODE_PRIVATE)
            }
            var passphrase = prefs.getString(ENC_FTS_DB_PASSPHRASE, null)
            if (passphrase == null) {
                val random = ByteArray(32)
                SecureRandom().nextBytes(random)
                passphrase = Base64.encodeToString(random, Base64.NO_WRAP)
                prefs.edit().putString(ENC_FTS_DB_PASSPHRASE, passphrase).commit()
            }
            return passphrase.toByteArray(Charsets.US_ASCII)
        }
    }

    @Volatile
    private var cachedIsFts5: Boolean? = null

    private val lock = Any()

    val isFts5: Boolean
        get() {
            cachedIsFts5?.let { return it }
            synchronized(lock) {
                cachedIsFts5?.let { return it }
                val db = openHelper.writableDatabase
                val mode = ensureSchema(db)
                cachedIsFts5 = mode
                return mode
            }
        }

    fun count(): Int = synchronized(lock) {
        try {
            val db = openHelper.readableDatabase
            ensureSchema(db)
            db.query("SELECT COUNT(*) FROM notes_fts_meta").use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    fun syncNotes(
        notes: List<NoteFile>,
        tokenizer: (String) -> List<String>,
        outlineExtractor: (String) -> String
    ) = synchronized(lock) {
        val db = openHelper.writableDatabase
        cachedIsFts5 = ensureSchema(db)

        val existing = HashMap<String, Pair<Long, String>>()
        db.query("SELECT file_name, last_modified_epoch, content_hash FROM notes_fts_meta").use { cursor ->
            while (cursor.moveToNext()) {
                existing[cursor.getString(0)] = cursor.getLong(1) to cursor.getString(2)
            }
        }

        val currentNames = HashSet<String>(notes.size * 2)
        db.beginTransaction()
        try {
            for (note in notes) {
                val fileName = note.fileName
                currentNames.add(fileName)
                val hash = computeMetaHash(note)
                val prev = existing[fileName]
                if (prev != null && prev.first == note.lastModifiedEpoch && prev.second == hash) {
                    continue
                }

                db.delete("notes_fts", "file_name = ?", arrayOf(fileName))
                db.delete("notes_fts_meta", "file_name = ?", arrayOf(fileName))

                val text = note.content.take(500_000)
                val titleTok = tokenizer(note.fileName).joinToString(" ")
                val tagsTok = note.tags.flatMap(tokenizer).joinToString(" ")
                val categoryTok = tokenizer(note.category).joinToString(" ")
                val outlineTok = tokenizer(outlineExtractor(text)).joinToString(" ")
                val previewTok = tokenizer(note.preview).joinToString(" ")
                val contentTok = tokenizer(text).joinToString(" ")

                val ftsValues = ContentValues().apply {
                    put("file_name", fileName)
                    put("title_tok", titleTok)
                    put("tags_tok", tagsTok)
                    put("category_tok", categoryTok)
                    put("outline_tok", outlineTok)
                    put("preview_tok", previewTok)
                    put("content_tok", contentTok)
                }
                db.insert("notes_fts", SQLiteDatabase.CONFLICT_REPLACE, ftsValues)

                val metaValues = ContentValues().apply {
                    put("file_name", fileName)
                    put("title", note.displayTitle)
                    put("preview", note.preview)
                    put("content_hash", hash)
                    put("last_modified_epoch", note.lastModifiedEpoch)
                    put("full_text", text)
                }
                db.insert("notes_fts_meta", SQLiteDatabase.CONFLICT_REPLACE, metaValues)
            }

            for (staleName in existing.keys) {
                if (staleName !in currentNames) {
                    db.delete("notes_fts", "file_name = ?", arrayOf(staleName))
                    db.delete("notes_fts_meta", "file_name = ?", arrayOf(staleName))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun search(
        query: String,
        tokenizer: (String) -> List<String>,
        maxResults: Int = 30
    ): List<NoteSearchIndex.SearchResult> = synchronized(lock) {
        if (query.isBlank()) return@synchronized emptyList()
        val queryTokens = tokenizer(query).distinct().take(24)
        if (queryTokens.isEmpty()) return@synchronized emptyList()

        val matchExpr = buildSafeFtsMatchQuery(queryTokens) ?: return@synchronized emptyList()
        val db = openHelper.readableDatabase
        val useFts5 = cachedIsFts5 ?: ensureSchema(db).also { cachedIsFts5 = it }

        return@synchronized try {
            if (useFts5) {
                searchFts5(db, matchExpr, queryTokens, maxResults)
            } else {
                searchFts4(db, matchExpr, queryTokens, maxResults)
            }
        } catch (e: Exception) {
            Log.w(TAG, "FTS search failed ($matchExpr): ${e.message}")
            emptyList()
        }
    }

    private fun searchFts5(
        db: SupportSQLiteDatabase,
        matchExpr: String,
        queryTokens: List<String>,
        maxResults: Int
    ): List<NoteSearchIndex.SearchResult> {
        val sql = """
            SELECT m.file_name, m.title, m.full_text,
                   bm25(notes_fts, 0.0, 3.0, 2.5, 2.0, 2.0, 1.5, 1.0) AS rank,
                   notes_fts.title_tok, notes_fts.tags_tok, notes_fts.category_tok,
                   notes_fts.outline_tok, notes_fts.preview_tok, notes_fts.content_tok
            FROM notes_fts
            JOIN notes_fts_meta m ON notes_fts.file_name = m.file_name
            WHERE notes_fts MATCH ?
            ORDER BY rank ASC
            LIMIT ?
        """.trimIndent()
        val results = mutableListOf<NoteSearchIndex.SearchResult>()
        db.query(sql, arrayOf<Any>(matchExpr, maxResults)).use { cursor ->
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(0)
                val title = cursor.getString(1)
                val fullText = cursor.getString(2)
                val rawRank = cursor.getDouble(3)
                val score = max((-rawRank).toFloat(), 0.05f)
                val fields = matchedFields(
                    queryTokens = queryTokens,
                    titleTok = cursor.getString(4),
                    tagsTok = cursor.getString(5),
                    categoryTok = cursor.getString(6),
                    outlineTok = cursor.getString(7),
                    previewTok = cursor.getString(8),
                    contentTok = cursor.getString(9)
                )
                results.add(
                    NoteSearchIndex.SearchResult(
                        fileName = fileName,
                        title = title,
                        score = score,
                        excerpt = extractExcerpt(fullText, queryTokens),
                        matchedFields = fields,
                        source = "fts5"
                    )
                )
            }
        }
        return results
    }

    private fun searchFts4(
        db: SupportSQLiteDatabase,
        matchExpr: String,
        queryTokens: List<String>,
        maxResults: Int
    ): List<NoteSearchIndex.SearchResult> {
        val candidateLimit = max(maxResults * 3, 60)
        val sql = """
            SELECT m.file_name, m.title, m.full_text,
                   notes_fts.title_tok, notes_fts.tags_tok, notes_fts.category_tok,
                   notes_fts.outline_tok, notes_fts.preview_tok, notes_fts.content_tok
            FROM notes_fts
            JOIN notes_fts_meta m ON notes_fts.file_name = m.file_name
            WHERE notes_fts MATCH ?
            LIMIT ?
        """.trimIndent()
        val scored = mutableListOf<NoteSearchIndex.SearchResult>()
        db.query(sql, arrayOf<Any>(matchExpr, candidateLimit)).use { cursor ->
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(0)
                val title = cursor.getString(1)
                val fullText = cursor.getString(2)
                val titleTok = cursor.getString(3)
                val tagsTok = cursor.getString(4)
                val categoryTok = cursor.getString(5)
                val outlineTok = cursor.getString(6)
                val previewTok = cursor.getString(7)
                val contentTok = cursor.getString(8)

                var score = 0f
                val fields = LinkedHashSet<String>()
                for (tok in queryTokens) {
                    if (containsToken(titleTok, tok)) { score += 3.0f; fields.add("title") }
                    if (containsToken(tagsTok, tok)) { score += 2.5f; fields.add("tags") }
                    if (containsToken(categoryTok, tok)) { score += 2.0f; fields.add("category") }
                    if (containsToken(outlineTok, tok)) { score += 2.0f; fields.add("outline") }
                    if (containsToken(previewTok, tok)) { score += 1.5f; fields.add("preview") }
                    if (containsToken(contentTok, tok)) { score += 1.0f; fields.add("content") }
                }
                if (score > 0f) {
                    scored.add(
                        NoteSearchIndex.SearchResult(
                            fileName = fileName,
                            title = title,
                            score = score,
                            excerpt = extractExcerpt(fullText, queryTokens),
                            matchedFields = fields.toList(),
                            source = "fts4"
                        )
                    )
                }
            }
        }
        return scored.sortedByDescending { it.score }.take(maxResults)
    }

    fun clear() = synchronized(lock) {
        try {
            val db = openHelper.writableDatabase
            ensureSchema(db)
            db.delete("notes_fts", null, null)
            db.delete("notes_fts_meta", null, null)
        } catch (_: Exception) {
        }
    }

    fun close() = synchronized(lock) {
        runCatching { openHelper.close() }
        cachedIsFts5 = null
    }

    private fun computeMetaHash(note: NoteFile): String {
        var h = 17
        h = 31 * h + note.category.hashCode()
        h = 31 * h + note.tags.hashCode()
        h = 31 * h + note.preview.hashCode()
        h = 31 * h + note.content.hashCode()
        return h.toString(16)
    }

    private fun buildSafeFtsMatchQuery(tokens: List<String>): String? {
        val safe = tokens.mapNotNull { raw ->
            val cleaned = raw.replace("\"", "").trim()
            if (cleaned.isEmpty()) null else "\"$cleaned\""
        }
        return if (safe.isEmpty()) null else safe.joinToString(" OR ")
    }

    private fun containsToken(spaceSeparated: String, token: String): Boolean {
        if (spaceSeparated.isEmpty()) return false
        return " $spaceSeparated ".contains(" $token ")
    }

    private fun matchedFields(
        queryTokens: List<String>,
        titleTok: String,
        tagsTok: String,
        categoryTok: String,
        outlineTok: String,
        previewTok: String,
        contentTok: String
    ): List<String> {
        val fields = LinkedHashSet<String>()
        for (tok in queryTokens) {
            if (containsToken(titleTok, tok)) fields.add("title")
            if (containsToken(tagsTok, tok)) fields.add("tags")
            if (containsToken(categoryTok, tok)) fields.add("category")
            if (containsToken(outlineTok, tok)) fields.add("outline")
            if (containsToken(previewTok, tok)) fields.add("preview")
            if (containsToken(contentTok, tok)) fields.add("content")
        }
        return fields.toList()
    }

    private fun extractExcerpt(content: String, queryTokens: List<String>): String {
        if (content.isBlank()) return ""
        val lower = content.lowercase(java.util.Locale.ROOT)
        var bestIdx = -1
        for (tok in queryTokens) {
            val idx = lower.indexOf(tok.lowercase(java.util.Locale.ROOT))
            if (idx >= 0 && (bestIdx < 0 || idx < bestIdx)) {
                bestIdx = idx
            }
        }
        if (bestIdx < 0) return content.take(EXCERPT_WINDOW).replace('\n', ' ').trim()
        val start = (bestIdx - 40).coerceAtLeast(0)
        val end = (bestIdx + EXCERPT_WINDOW).coerceAtMost(content.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < content.length) "…" else ""
        return prefix + content.substring(start, end).replace('\n', ' ').trim() + suffix
    }
}
