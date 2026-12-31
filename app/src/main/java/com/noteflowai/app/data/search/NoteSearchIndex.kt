package com.noteflowai.app.data.search

import android.content.Context
import android.util.Log
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.displayTitle
import kotlin.math.ln
import kotlin.math.max

/**
 * BM25 search index over the user's notes with field boosting.
 *
 * Replaces the previous TF-IDF cosine-similarity implementation with Okapi BM25,
 * which handles term frequency saturation better (a word appearing 10 times isn't
 * 10x more relevant than appearing once).
 *
 * Field boosts ensure title/tag matches rank higher than body-only matches:
 *  - fileName: 3x
 *  - tags: 2.5x
 *  - category: 2x
 *  - preview: 1.5x
 *  - content: 1x (baseline)
 *
 * Performance targets:
 *  - rebuildIndex(): ~50-100ms for 500 notes
 *  - search():       <200ms for 500 docs x 50 query tokens
 */
class NoteSearchIndex {

    companion object {
        private const val TAG = "NoteSearchIndex"
        private const val MAX_DOC_LENGTH = 500_000 // 500k chars (~125k words) ensures large notes are indexed without truncation
        private const val EXCERPT_WINDOW = 120     // chars around match for excerpt

        // BM25 constants
        private const val BM25_K1 = 1.2f
        private const val BM25_B = 0.75f

        // Field boost multipliers
        private const val BOOST_FILE_NAME = 3.0f
        private const val BOOST_TAGS = 2.5f
        private const val BOOST_CATEGORY = 2.0f
        private const val BOOST_OUTLINE = 2.0f
        private const val BOOST_PREVIEW = 1.5f
        private const val BOOST_CONTENT = 1.0f

        private val OUTLINE_HEADING_REGEX = Regex("^(#{1,6}\\s+.+|---\\s*Page\\s+\\d+\\s*---)$")

        // Minimum relevance score threshold
        private const val DEFAULT_MIN_SCORE = 0.05f
        private const val MAX_TOKEN_LEN = 30
    }

    /** A single indexed document with field-specific token lists. */
    private data class DocEntry(
        val fileName: String,
        val title: String,
        val category: String,
        val tags: List<String>,
        val preview: String,
        val fullText: String,
        // Field-specific token lists for boosted scoring
        val fileNameTokens: List<String>,
        val tagTokens: List<String>,
        val categoryTokens: List<String>,
        val previewTokens: List<String>,
        val contentTokens: List<String>,
        val outlineTokens: List<String> = emptyList(),
        // Term frequency maps per field
        val fileNameTF: Map<String, Float>,
        val tagTF: Map<String, Float>,
        val categoryTF: Map<String, Float>,
        val previewTF: Map<String, Float>,
        val contentTF: Map<String, Float>,
        val outlineTF: Map<String, Float> = emptyMap(),
        // Union of all field vocabularies: the search prefilter checks token
        // overlap against this set before paying for BM25 math per field.
        val allTokens: Set<String>,
        // Combined document length (weighted by field importance)
        val combinedLength: Int
    )

    /** Search result with relevance score and context excerpt. */
    data class SearchResult(
        val fileName: String,
        val title: String,
        val score: Float,
        val excerpt: String,
        /** Which fields contributed to this match (for attribution). */
        val matchedFields: List<String> = emptyList(),
        /** Search provenance: "bm25", "embedding", or "hybrid". */
        val source: String = "bm25"
    )

    @Volatile
    private var docs: List<DocEntry> = emptyList()

    @Volatile
    private var idf: Map<String, Float> = emptyMap()

    @Volatile
    private var postingList: Map<String, IntArray> = emptyMap()

    @Volatile
    private var totalDocs: Int = 0

    @Volatile
    private var avgDocLength: Float = 0f

    /** Fingerprint of the last indexed notes list — skip rebuild when unchanged. */
    @Volatile
    private var lastFingerprint: String = ""

    @Volatile
    private var ftsStore: SqliteFtsSearchStore? = null

    fun attachFtsStore(store: SqliteFtsSearchStore?) {
        ftsStore = store
    }

    /**
     * Change fingerprint over the notes list. Content hashes (not a prefix
     * sample) so body edits past any offset invalidate; combined with a
     * StringBuilder so the 40KB string rebuild per check doesn't go O(n^2).
     */
    fun computeFingerprint(notes: List<NoteFile>): String {
        var h = 17
        for (note in notes) {
            h = 31 * h + note.fileName.hashCode()
            h = 31 * h + note.lastModifiedEpoch.hashCode()
            h = 31 * h + note.content.hashCode()
            h = 31 * h + note.preview.hashCode()
            h = 31 * h + note.category.hashCode()
            h = 31 * h + note.tags.hashCode()
        }
        return "v4_" + h.toString(16)
    }

    // ── Index building ────────────────────────────────────────────────

    /**
     * Rebuild the full index from the current notes list.
     * Call this whenever notes are created, updated, or deleted.
     *
     * Phase 1 integrity: synchronized so concurrent triggers (cold-start
     * rebuild vs the debounced notes collector) cannot interleave field
     * writes; the fingerprint early-return makes the loser a no-op. Search
     * stays lock-free on the volatile references.
     */
    fun rebuildIndex(notes: List<NoteFile>) {
        synchronized(rebuildLock) {
            rebuildIndexLocked(notes)
        }
    }

    private val rebuildLock = Any()

    private fun rebuildIndexLocked(notes: List<NoteFile>) {
        // Skip rebuild if the notes list hasn't actually changed
        val fingerprint = computeFingerprint(notes)
        if (fingerprint == lastFingerprint) return
        lastFingerprint = fingerprint

        val start = System.currentTimeMillis()
        totalDocs = notes.size

        val docCountPerTerm = HashMap<String, Int>()
        var totalCombinedLength = 0L

        val builtDocs = notes.map { note ->
            val text = note.content.take(MAX_DOC_LENGTH)

            val fileNameTokens = tokenize(note.fileName)
            val tagTokens = if (note.tags.isEmpty()) emptyList() else note.tags.flatMap { tokenize(it) }
            val categoryTokens = tokenize(note.category)
            val previewTokens = tokenize(note.preview)
            val outlineSummary = extractOutlineSummary(text)
            val outlineTokens = tokenize(outlineSummary)
            val contentTokens = tokenize(text)

            // Compute TF per field
            val fileNameTF = computeTF(fileNameTokens)
            val tagTF = computeTF(tagTokens)
            val categoryTF = computeTF(categoryTokens)
            val previewTF = computeTF(previewTokens)
            val outlineTF = computeTF(outlineTokens)
            val contentTF = computeTF(contentTokens)

            val allTokens = HashSet<String>(
                fileNameTF.size + tagTF.size + categoryTF.size + previewTF.size + outlineTF.size + contentTF.size + 4
            )
            allTokens.addAll(fileNameTF.keys)
            allTokens.addAll(tagTF.keys)
            allTokens.addAll(categoryTF.keys)
            allTokens.addAll(previewTF.keys)
            allTokens.addAll(outlineTF.keys)
            allTokens.addAll(contentTF.keys)

            for (term in allTokens) {
                docCountPerTerm[term] = (docCountPerTerm[term] ?: 0) + 1
            }

            // Combined length weighted by field importance
            val combinedLength = (fileNameTokens.size * BOOST_FILE_NAME +
                    tagTokens.size * BOOST_TAGS +
                    categoryTokens.size * BOOST_CATEGORY +
                    outlineTokens.size * BOOST_OUTLINE +
                    previewTokens.size * BOOST_PREVIEW +
                    contentTokens.size * BOOST_CONTENT).toInt()
            totalCombinedLength += combinedLength

            DocEntry(
                fileName = note.fileName,
                title = note.displayTitle,
                category = note.category,
                tags = note.tags,
                preview = note.preview,
                fullText = text,
                fileNameTokens = fileNameTokens,
                tagTokens = tagTokens,
                categoryTokens = categoryTokens,
                previewTokens = previewTokens,
                contentTokens = contentTokens,
                outlineTokens = outlineTokens,
                fileNameTF = fileNameTF,
                tagTF = tagTF,
                categoryTF = categoryTF,
                previewTF = previewTF,
                contentTF = contentTF,
                outlineTF = outlineTF,
                allTokens = allTokens,
                combinedLength = combinedLength
            )
        }
        docs = builtDocs

        // Compute average document length (weighted)
        avgDocLength = if (builtDocs.isNotEmpty()) {
            (totalCombinedLength.toDouble() / builtDocs.size).toFloat()
        } else 0f

        idf = docCountPerTerm.mapValues { (_, count) ->
            ln((totalDocs.toDouble() - count + 0.5) / (count + 0.5) + 1.0).toFloat()
        }
        postingList = buildPostingList(builtDocs, docCountPerTerm)

        ftsStore?.let { store ->
            runCatching { store.syncNotes(notes, ::tokenize, ::extractOutlineSummary) }
                .onFailure { Log.w(TAG, "FTS sync failed (continuing with in-memory BM25): ${it.message}") }
        }

        val elapsed = System.currentTimeMillis() - start
        Log.i(TAG, "Index rebuilt: $totalDocs docs, ${idf.size} unique terms, ${elapsed}ms")
    }

    // ── Search ────────────────────────────────────────────────────────

    /**
     * Search the index with a query string. Returns up to [maxResults] results
     * sorted by descending BM25 score with field boosting.
     *
     * @param query The search query
     * @param maxResults Maximum results to return
     * @param minScore Minimum relevance score threshold (default 0.05)
     */
    fun search(query: String, maxResults: Int = 3, minScore: Float = DEFAULT_MIN_SCORE): List<SearchResult> {
        val currentDocs = docs
        if (query.isBlank()) return emptyList()

        // Large-vault fast path: query encrypted SQLite FTS5/FTS4 directly when >= 200 notes
        // or when in-memory docs are not yet hydrated.
        val store = ftsStore
        if (store != null && (currentDocs.size >= 200 || currentDocs.isEmpty())) {
            val ftsHits = runCatching { store.search(query, ::tokenize, maxResults) }.getOrDefault(emptyList())
            if (ftsHits.isNotEmpty()) return ftsHits
        }

        if (currentDocs.isEmpty()) return emptyList()

        val queryTokens = tokenize(query)
        if (queryTokens.isEmpty()) return emptyList()

        val currentIdf = idf
        val currentPostings = postingList

        // Collect valid query tokens + pre-fetched IDF values (preserving duplicates for exact scoring).
        val validTokens = ArrayList<String>(queryTokens.size)
        val validIdfs = FloatArray(queryTokens.size)
        val liveTokens = LinkedHashSet<String>(queryTokens.size)
        var validCount = 0
        for (token in queryTokens) {
            val idfVal = currentIdf[token] ?: continue
            validTokens.add(token)
            validIdfs[validCount++] = idfVal
            liveTokens.add(token)
        }
        if (liveTokens.isEmpty()) return emptyList()

        // Gather candidate doc indices from the inverted index in ascending doc order.
        val candidateIndices: IntArray
        val candidateCount: Int
        if (liveTokens.size == 1) {
            val list = currentPostings[liveTokens.first()] ?: return emptyList()
            candidateIndices = list
            candidateCount = list.size
        } else {
            val docCount = currentDocs.size
            val seen = BooleanArray(docCount)
            val collected = IntArray(docCount)
            var count = 0
            for (tok in liveTokens) {
                val list = currentPostings[tok] ?: continue
                for (docIdx in list) {
                    if (!seen[docIdx]) {
                        seen[docIdx] = true
                        collected[count++] = docIdx
                    }
                }
            }
            if (count == 0) return emptyList()
            java.util.Arrays.sort(collected, 0, count)
            candidateIndices = collected
            candidateCount = count
        }

        data class ScoredDoc(val entry: DocEntry, val score: Float, val fieldMask: Int)

        val scored = ArrayList<ScoredDoc>(candidateCount.coerceAtMost(32))
        val avgDl = max(avgDocLength, 1f)

        for (cIdx in 0 until candidateCount) {
            val doc = currentDocs[candidateIndices[cIdx]]
            var totalScore = 0f
            var fieldMask = 0

            for (tIdx in 0 until validCount) {
                val token = validTokens[tIdx]
                val idfVal = validIdfs[tIdx]

                val fileNameScore = bm25ScoreWithAvg(token, doc.fileNameTF, idfVal, doc.fileNameTokens.size, avgDl)
                val tagScore = bm25ScoreWithAvg(token, doc.tagTF, idfVal, doc.tagTokens.size, avgDl)
                val categoryScore = bm25ScoreWithAvg(token, doc.categoryTF, idfVal, doc.categoryTokens.size, avgDl)
                val outlineScore = bm25ScoreWithAvg(token, doc.outlineTF, idfVal, doc.outlineTokens.size, avgDl)
                val previewScore = bm25ScoreWithAvg(token, doc.previewTF, idfVal, doc.previewTokens.size, avgDl)
                val contentScore = bm25ScoreWithAvg(token, doc.contentTF, idfVal, doc.contentTokens.size, avgDl)

                val boostedScore = fileNameScore * BOOST_FILE_NAME +
                        tagScore * BOOST_TAGS +
                        categoryScore * BOOST_CATEGORY +
                        outlineScore * BOOST_OUTLINE +
                        previewScore * BOOST_PREVIEW +
                        contentScore * BOOST_CONTENT

                totalScore += boostedScore

                if (fileNameScore > 0) fieldMask = fieldMask or 1
                if (tagScore > 0) fieldMask = fieldMask or 2
                if (categoryScore > 0) fieldMask = fieldMask or 4
                if (previewScore > 0) fieldMask = fieldMask or 8
                if (contentScore > 0) fieldMask = fieldMask or 16
                if (outlineScore > 0) fieldMask = fieldMask or 32
            }

            if (totalScore > minScore) {
                scored.add(ScoredDoc(doc, totalScore, fieldMask))
            }
        }

        if (scored.isEmpty()) return emptyList()

        return scored
            .sortedByDescending { it.score }
            .take(maxResults)
            .map { s ->
                val fields = ArrayList<String>(6)
                if ((s.fieldMask and 1) != 0) fields.add("title")
                if ((s.fieldMask and 2) != 0) fields.add("tags")
                if ((s.fieldMask and 4) != 0) fields.add("category")
                if ((s.fieldMask and 8) != 0) fields.add("preview")
                if ((s.fieldMask and 16) != 0) fields.add("content")
                if ((s.fieldMask and 32) != 0) fields.add("outline")
                SearchResult(
                    fileName = s.entry.fileName,
                    title = s.entry.title,
                    score = s.score,
                    excerpt = extractExcerpt(s.entry.fullText, queryTokens),
                    matchedFields = fields
                )
            }
    }

    // ── BM25 scoring ─────────────────────────────────────────────────

    private fun bm25ScoreWithAvg(
        term: String,
        termFrequency: Map<String, Float>,
        idfVal: Float,
        fieldLength: Int,
        avgDl: Float
    ): Float {
        val rawTf = termFrequency[term] ?: return 0f
        val docLength = fieldLength.toFloat()
        val numerator = rawTf * (BM25_K1 + 1)
        val denominator = rawTf + BM25_K1 * (1 - BM25_B + BM25_B * docLength / avgDl)
        return idfVal * numerator / denominator
    }

    private fun buildPostingList(
        builtDocs: List<DocEntry>,
        docCountPerTerm: Map<String, Int>
    ): Map<String, IntArray> {
        val map = HashMap<String, IntArray>(docCountPerTerm.size * 4 / 3 + 1)
        val offsets = HashMap<String, Int>(docCountPerTerm.size * 4 / 3 + 1)
        for ((term, count) in docCountPerTerm) {
            map[term] = IntArray(count)
            offsets[term] = 0
        }
        for (docIdx in builtDocs.indices) {
            for (term in builtDocs[docIdx].allTokens) {
                val arr = map[term] ?: continue
                val pos = offsets[term] ?: 0
                if (pos < arr.size) {
                    arr[pos] = docIdx
                    offsets[term] = pos + 1
                }
            }
        }
        return map
    }

    // ── Tokenization ──────────────────────────────────────────────────

    /**
     * Tokenize text into lowercase terms, removing stop words and short tokens.
     */
    fun tokenize(text: String): List<String> {
        val len = text.length
        if (len == 0) return emptyList()

        val tokens = ArrayList<String>()
        val buf = CharArray(MAX_TOKEN_LEN)
        var tokLen = 0
        var i = 0

        while (i < len) {
            val c = text[i]
            if (c.code >= 128) {
                return tokenizeLowercased(text.lowercase(java.util.Locale.ROOT))
            }
            val lower = when {
                c in 'a'..'z' || c in '0'..'9' -> c
                c in 'A'..'Z' -> (c.code + 32).toChar()
                else -> '\u0000'
            }
            if (lower != '\u0000') {
                if (tokLen < MAX_TOKEN_LEN) {
                    buf[tokLen] = lower
                }
                tokLen++
            } else if (tokLen > 0) {
                if (tokLen >= 2) {
                    val emittedLen = if (tokLen > MAX_TOKEN_LEN) MAX_TOKEN_LEN else tokLen
                    val tok = String(buf, 0, emittedLen)
                    if (tokLen > MAX_TOKEN_LEN || !StopWords.contains(tok)) {
                        tokens.add(tok)
                    }
                }
                tokLen = 0
            }
            i++
        }
        if (tokLen >= 2) {
            val emittedLen = if (tokLen > MAX_TOKEN_LEN) MAX_TOKEN_LEN else tokLen
            val tok = String(buf, 0, emittedLen)
            if (tokLen > MAX_TOKEN_LEN || !StopWords.contains(tok)) {
                tokens.add(tok)
            }
        }
        return tokens
    }

    private fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || // CJK Unified Ideographs
            (code in 0x3400..0x4DBF) ||    // CJK Extension A
            (code in 0x3040..0x309F) ||    // Hiragana
            (code in 0x30A0..0x30FF) ||    // Katakana
            (code in 0xAC00..0xD7AF)       // Hangul Syllables
    }

    /**
     * Extract a compact parent-document structural outline (Markdown headings and
     * PDF page headers) for summary-first BM25 routing.
     */
    internal fun extractOutlineSummary(text: String, maxHeadings: Int = 24): String {
        if (text.isBlank()) return ""
        val headings = text.lineSequence()
            .map { it.trim() }
            .filter { OUTLINE_HEADING_REGEX.matches(it) }
            .map { it.replace(Regex("^#+\\s*"), "").trim() }
            .filter { it.isNotEmpty() }
            .take(maxHeadings)
            .toList()
        if (headings.isNotEmpty()) return headings.joinToString(" ")
        return text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(160).orEmpty()
    }

    /**
     * Unicode-aware tokenizer supporting Latin/accented words and CJK unigrams + bigrams
     * (all-in-rag Ch. 8 CJK BM25 parity without external dictionary overhead).
     */
    private fun tokenizeLowercased(lowerText: String): List<String> {
        val len = lowerText.length
        val tokens = ArrayList<String>()
        val buf = CharArray(MAX_TOKEN_LEN)
        var tokLen = 0
        var prevCjk: Char? = null
        var i = 0

        fun flushWord() {
            if (tokLen >= 2) {
                val emittedLen = if (tokLen > MAX_TOKEN_LEN) MAX_TOKEN_LEN else tokLen
                val tok = String(buf, 0, emittedLen)
                if (tokLen > MAX_TOKEN_LEN || !StopWords.contains(tok)) {
                    tokens.add(tok)
                }
            }
            tokLen = 0
        }

        while (i < len) {
            val c = lowerText[i]
            if (isCjkChar(c)) {
                flushWord()
                tokens.add(c.toString())
                prevCjk?.let { p -> tokens.add("$p$c") }
                prevCjk = c
            } else if (Character.isLetterOrDigit(c)) {
                prevCjk = null
                if (tokLen < MAX_TOKEN_LEN) {
                    buf[tokLen] = c
                }
                tokLen++
            } else {
                prevCjk = null
                flushWord()
            }
            i++
        }
        flushWord()
        return tokens
    }

    // ── TF computation ────────────────────────────────────────────────

    private fun computeTF(tokens: List<String>): Map<String, Float> {
        if (tokens.isEmpty()) return emptyMap()
        val counts = HashMap<String, Float>(tokens.size * 4 / 3 + 1)
        for (t in tokens) {
            counts[t] = (counts[t] ?: 0f) + 1f
        }
        return counts
    }

    // ── Excerpt extraction ────────────────────────────────────────────

    /**
     * Extract a text excerpt around the first occurrence of query terms in [fullText].
     */
    private fun extractExcerpt(fullText: String, queryTokens: List<String>): String {
        var bestIndex = -1

        // Find the earliest match of any query token without allocating a full-text lowercase copy
        for (token in queryTokens) {
            val idx = fullText.indexOf(token, ignoreCase = true)
            if (idx >= 0 && (bestIndex < 0 || idx < bestIndex)) {
                bestIndex = idx
            }
        }

        if (bestIndex < 0) {
            // No exact match found — return beginning of text
            return fullText.take(EXCERPT_WINDOW * 2).trim() +
                if (fullText.length > EXCERPT_WINDOW * 2) "..." else ""
        }

        val start = (bestIndex - EXCERPT_WINDOW).coerceAtLeast(0)
        val end = (bestIndex + EXCERPT_WINDOW * 2).coerceAtMost(fullText.length)
        val excerpt = fullText.substring(start, end).trim()

        val prefix = if (start > 0) "..." else ""
        val suffix = if (end < fullText.length) "..." else ""
        return "$prefix$excerpt$suffix"
    }

    // ── Disk persistence ───────────────────────────────────────

    /**
     * Try to load a previously-persisted index from disk.
     *
     * Takes the current notes so freshness is decided against a real
     * fingerprint: the old no-arg form compared against the cold-start ""
     * and never hit. @return true if a fresh cached index was adopted.
     */
    fun loadFromDisk(context: Context, notes: List<NoteFile>): Boolean {
        val snapshot = NoteIndexPersistence.load(context) ?: return false
        val fingerprint = computeFingerprint(notes)
        if (snapshot.fingerprint != fingerprint) {
            Log.i(TAG, "Stale index (fingerprint mismatch) — will rebuild")
            return false
        }

        totalDocs = snapshot.totalDocs
        avgDocLength = snapshot.avgDocLength
        idf = snapshot.idf
        lastFingerprint = snapshot.fingerprint

        val loadedDocs = snapshot.docs.map { s ->
            // Old cache files predate allTokens: recompute from the TF maps.
            val allTokens = s.allTokens.toSet().ifEmpty {
                s.fileNameTF.keys + s.tagTF.keys + s.categoryTF.keys + s.outlineTF.keys + s.previewTF.keys + s.contentTF.keys
            }
            DocEntry(
                fileName = s.fileName,
                title = s.title,
                category = s.category,
                tags = s.tags,
                preview = s.preview,
                fullText = s.fullText,
                fileNameTokens = s.fileNameTokens,
                tagTokens = s.tagTokens,
                categoryTokens = s.categoryTokens,
                previewTokens = s.previewTokens,
                contentTokens = s.contentTokens,
                outlineTokens = s.outlineTokens,
                fileNameTF = s.fileNameTF,
                tagTF = s.tagTF,
                categoryTF = s.categoryTF,
                previewTF = s.previewTF,
                contentTF = s.contentTF,
                outlineTF = s.outlineTF,
                allTokens = allTokens,
                combinedLength = s.combinedLength
            )
        }
        docs = loadedDocs
        val docCountPerTerm = HashMap<String, Int>(idf.size * 4 / 3 + 1)
        for (doc in loadedDocs) {
            for (term in doc.allTokens) {
                docCountPerTerm[term] = (docCountPerTerm[term] ?: 0) + 1
            }
        }
        postingList = buildPostingList(loadedDocs, docCountPerTerm)

        Log.i(TAG, "Loaded index from disk: $totalDocs docs, ${idf.size} terms")
        return true
    }

    /**
     * Persist the current index to disk so the next cold start can skip rebuild.
     * Should be called after rebuildIndex() completes.
     */
    fun persistIndex(context: Context) {
        if (docs.isEmpty()) return

        val snapshot = NoteIndexPersistence.Snapshot(
            fingerprint = lastFingerprint,
            totalDocs = totalDocs,
            avgDocLength = avgDocLength,
            idf = idf,
            docs = docs.map { d ->
                NoteIndexPersistence.SerializableDoc(
                    fileName = d.fileName,
                    title = d.title,
                    category = d.category,
                    tags = d.tags,
                    preview = d.preview,
                    fullText = d.fullText,
                    fileNameTokens = d.fileNameTokens,
                    tagTokens = d.tagTokens,
                    categoryTokens = d.categoryTokens,
                    previewTokens = d.previewTokens,
                    contentTokens = d.contentTokens,
                    outlineTokens = d.outlineTokens,
                    fileNameTF = d.fileNameTF,
                    tagTF = d.tagTF,
                    categoryTF = d.categoryTF,
                    previewTF = d.previewTF,
                    contentTF = d.contentTF,
                    outlineTF = d.outlineTF,
                    allTokens = d.allTokens.toList(),
                    combinedLength = d.combinedLength
                )
            }
        )

        NoteIndexPersistence.persist(context, snapshot)
    }

    // ── Utility ───────────────────────────────────────────────────────

    fun indexSize(): Int = docs.size
    fun isEmpty(): Boolean = docs.isEmpty()

    /** Get the current fingerprint (for persistence checks). */
    fun getCurrentFingerprint(): String = lastFingerprint

    /** Get all indexed document entry count. */
    fun getDocumentCount(): Int = totalDocs
}
