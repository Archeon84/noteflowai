package com.noteflowai.app.data.graph

import android.util.Log
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.concept.ConceptGraphRepository
import com.noteflowai.app.data.noteDisplayTitle
import com.noteflowai.app.data.search.EmbeddingIndex
import com.noteflowai.app.data.search.NoteSearchIndex
import kotlin.math.sqrt

/**
 * Automatically computes connections between notes using multiple signals:
 *
 * 1. Cross-references (strength 0.9): Note A mentions Note B's title/filename as whole words
 * 2. Shared tags (strength 0.8): Notes sharing 2+ tags are strongly linked
 * 3. Content similarity (strength 0.3-0.7): BM25 score between notes
 * 4. Semantic similarity (strength 0-0.8): embedding cosine similarity
 * 5. Shared concepts (strength 0.6): both notes mention the same extracted concepts
 * 6. Shared entities (strength 0.7): both notes reference the same memory-layer entities
 * 7. Category match (strength 0.1): Weak signal, same category
 * 8. Temporal proximity (strength 0.2): Notes modified within 24h of each other
 *
 * Signals are combined into a single weighted strength per pair: the strongest
 * contributing signal, plus a small bonus for each additional independent signal
 * above a floor. Pairs below a precision threshold are dropped, which suppresses
 * the noisy category-only and temporal-only edges. Connections are capped at 10
 * per note to keep the graph sparse.
 */
class AutoLinker(
    private val searchIndex: NoteSearchIndex,
    private val embeddingIndex: EmbeddingIndex? = null,
    private val conceptGraphRepository: ConceptGraphRepository? = null
) {

    companion object {
        private const val TAG = "AutoLinker"
        private const val MAX_CONNECTIONS_PER_NOTE = 10
        private const val TEMPORAL_WINDOW_MS = 24 * 60 * 60 * 1000L  // 24 hours

        // Precision floor: pairs whose combined strength is below this are dropped.
        // Category-only (0.1) and temporal-only (0.2) edges never clear this.
        private const val MIN_CONNECTION_STRENGTH = 0.4f

        // Bonus applied for each additional independent signal above the floor.
        private const val SIGNAL_AGREEMENT_BONUS = 0.15f
        private const val SIGNAL_AGREEMENT_FLOOR = 0.3f

        // Strength constants
        private const val STRENGTH_CROSS_REF = 0.9f
        private const val STRENGTH_SHARED_TAGS = 0.8f
        private const val STRENGTH_CATEGORY = 0.1f
        private const val STRENGTH_TEMPORAL = 0.2f
        private const val STRENGTH_SHARED_CONCEPTS = 0.6f
        private const val STRENGTH_SHARED_ENTITIES = 0.7f
        private const val MIN_SHARED_CONCEPTS = 2
        private const val MIN_SHARED_ENTITIES = 2
        private const val MIN_SHARED_TAGS = 2
        // Minimum number of distinct content tokens two notes must actually share
        // before BM25 is trusted as a topical-similarity signal. A lone shared word
        // (e.g. "tomato" in two otherwise-unrelated notes) can carry a high BM25 idf
        // weight and would otherwise manufacture a false connection on its own.
        private const val MIN_SHARED_CONTENT_TOKENS = 2

        // How many notes per BM25 search to consider as content-similar candidates.
        private const val BM25_CANDIDATES_PER_NOTE = 20

        // Signal tags used for attribution.
        private const val SIGNAL_CROSS_REF = "auto_content"
        private const val SIGNAL_CONTENT = "auto_similar"   // BM25 topical similarity
        private const val SIGNAL_TAGS = "auto_tags"
        private const val SIGNAL_SEMANTIC = "auto_semantic"
        private const val SIGNAL_CONCEPT = "auto_concept"
        private const val SIGNAL_ENTITY = "auto_entity"
        private const val SIGNAL_CATEGORY = "auto_category"
        private const val SIGNAL_TEMPORAL = "auto_temporal"
    }

    /**
     * Compute all auto-connections for the given notes.
     *
     * @param noteEntityIds Optional map of note fileName -> set of memory-layer entity
     *   ids extracted from that note. Built by the caller (e.g. MainViewModel) from the
     *   memory database; used to link notes that reference the same entities.
     */
    fun computeGraph(
        notes: List<NoteFile>,
        noteEntityIds: Map<String, Set<String>> = emptyMap()
    ): NoteGraph {
        val n = notes.size
        if (n < 2) return NoteGraph()

        val start = System.currentTimeMillis()
        val connections = mutableListOf<NoteConnection>()

        // ── Precompute once (avoid O(N^2) rebuilds & regex compilation) ──
        val localIndex = NoteSearchIndex()
        localIndex.rebuildIndex(notes)
        val bm25Candidates: Array<Map<String, Float>> = Array(n) { idx ->
            val note = notes[idx]
            localIndex.search(note.content.take(500), maxResults = BM25_CANDIDATES_PER_NOTE)
                .filter { it.fileName != note.fileName }
                .associate { it.fileName to it.score }
        }

        // Content token sets: precomputed once for the BM25 shared-token check
        // (checked only for the <=20 BM25 candidates per note, not all N^2 pairs).
        val noteContentTokens: Array<Set<String>> = Array(n) { idx ->
            searchIndex.tokenize(notes[idx].content).toSet()
        }

        // Precompute lowercased note bodies and maximal ASCII [a-z0-9]+ token sets
        // for O(1) inverted-index filtering of cross-reference checks.
        val lowerContents = Array(n) { idx -> notes[idx].content.lowercase() }
        val alnumTokenSets = Array(n) { idx -> extractAlnumTokens(lowerContents[idx]) }

        // Document frequency of alnum tokens across notes so each cross-ref candidate
        // registers under its rarest token (skipping candidates with df == 0).
        val tokenDf = HashMap<String, Int>(alnumTokenSets.sumOf { it.size }.coerceAtLeast(16))
        for (tokens in alnumTokenSets) {
            for (tok in tokens) {
                tokenDf[tok] = (tokenDf[tok] ?: 0) + 1
            }
        }

        val crossRefCandidatesByNote = Array(n) { idx -> buildCrossRefCandidates(notes[idx]) }
        val crossRefAnchorIndex = HashMap<String, MutableList<Int>>()
        val crossRefNoAnchorNotes = mutableListOf<Int>()
        for (j in 0 until n) {
            var registeredNoAnchor = false
            val seenAnchors = HashSet<String>(4)
            for (cand in crossRefCandidatesByNote[j]) {
                val anchor = cand.rarestAnchor(tokenDf)
                if (anchor == null) {
                    if (!registeredNoAnchor) {
                        crossRefNoAnchorNotes.add(j)
                        registeredNoAnchor = true
                    }
                } else if (anchor.isNotEmpty()) {
                    // Only register if the token actually appears in at least one note.
                    if ((tokenDf[anchor] ?: 0) > 0 && seenAnchors.add(anchor)) {
                        crossRefAnchorIndex.getOrPut(anchor) { mutableListOf() }.add(j)
                    }
                }
            }
        }

        // Precompute tag sets and tag inverted index.
        val noteTagSets: Array<Set<String>> = Array(n) { idx ->
            val tags = notes[idx].tags
            if (tags.isEmpty()) emptySet() else HashSet(tags)
        }
        val tagIndex = HashMap<String, MutableList<Int>>()
        for (j in 0 until n) {
            for (tag in noteTagSets[j]) {
                tagIndex.getOrPut(tag) { mutableListOf() }.add(j)
            }
        }

        // Embeddings: precompute vectors and inverse L2 norms once (avoid 2N^2 norm squares + sqrts).
        val vectors: Array<FloatArray?> = if (embeddingIndex != null) {
            Array(n) { idx -> embeddingIndex.getEmbedding(notes[idx].fileName) }
        } else {
            arrayOfNulls(n)
        }
        val vectorNorms = FloatArray(n)
        for (idx in 0 until n) {
            val v = vectors[idx]
            if (v != null && v.isNotEmpty()) {
                var normSq = 0f
                for (k in v.indices) {
                    normSq += v[k] * v[k]
                }
                vectorNorms[idx] = sqrt(normSq)
            }
        }

        // Concepts: build note -> concept set in one pass over allConcepts (O(sum |sampleNotes|)).
        val noteConceptSets: Array<Set<String>> = if (conceptGraphRepository != null) {
            val byFile = HashMap<String, MutableSet<String>>(n * 2)
            for (concept in conceptGraphRepository.getAllConcepts()) {
                for (sampleNote in concept.sampleNotes) {
                    byFile.getOrPut(sampleNote) { HashSet() }.add(concept.canonicalForm)
                }
            }
            Array(n) { idx -> byFile[notes[idx].fileName] ?: emptySet() }
        } else {
            Array(n) { emptySet() }
        }

        val noteEntitySets: Array<Set<String>> = Array(n) { idx ->
            noteEntityIds[notes[idx].fileName] ?: emptySet()
        }

        // Map fileName -> indices for BM25 candidate lookup without scanning all N notes.
        val indicesByFileName = HashMap<String, MutableList<Int>>(n * 2)
        for (idx in 0 until n) {
            indicesByFileName.getOrPut(notes[idx].fileName) { mutableListOf() }.add(idx)
        }

        // Precompute symmetric embedding similarity pairs (only those >= MIN_COSINE_SIMILARITY)
        // in upper triangle so each dot product is computed once instead of twice.
        val embeddingMatches: Array<HashMap<Int, Float>?> = arrayOfNulls(n)
        if (embeddingIndex != null) {
            for (i in 0 until n) {
                val vecA = vectors[i] ?: continue
                val normA = vectorNorms[i]
                if (normA <= 0f) continue
                for (j in i + 1 until n) {
                    val vecB = vectors[j] ?: continue
                    val normB = vectorNorms[j]
                    if (normB <= 0f || vecA.size != vecB.size) continue
                    val cosine = dotProduct(vecA, vecB) / (normA * normB)
                    if (cosine >= EmbeddingIndex.MIN_COSINE_SIMILARITY) {
                        val clamped = cosine.coerceIn(0f, 0.8f)
                        var mapI = embeddingMatches[i]
                        if (mapI == null) {
                            mapI = HashMap()
                            embeddingMatches[i] = mapI
                        }
                        mapI[j] = clamped
                        var mapJ = embeddingMatches[j]
                        if (mapJ == null) {
                            mapJ = HashMap()
                            embeddingMatches[j] = mapJ
                        }
                        mapJ[i] = clamped
                    }
                }
            }
        }

        // Concept & entity inverted indices for sparse candidate discovery.
        val conceptIndex = HashMap<String, MutableList<Int>>()
        for (j in 0 until n) {
            for (c in noteConceptSets[j]) {
                conceptIndex.getOrPut(c) { mutableListOf() }.add(j)
            }
        }
        val entityIndex = HashMap<String, MutableList<Int>>()
        for (j in 0 until n) {
            for (e in noteEntitySets[j]) {
                entityIndex.getOrPut(e) { mutableListOf() }.add(j)
            }
        }

        // Reusable scratch arrays per outer iteration to avoid per-pair allocations.
        val tagCounts = IntArray(n)
        val conceptCounts = IntArray(n)
        val entityCounts = IntArray(n)
        val bm25CandidateScores = FloatArray(n)
        val candidateStamp = IntArray(n)
        val crossRefCandidateStamp = IntArray(n)
        var stamp = 0
        var crossStamp = 0
        val activeCandidates = IntArray(n)
        val crossRefTargets = IntArray(n)
        val signalNames = ArrayList<String>(8)
        val signalValues = FloatArray(8)

        for (i in 0 until n) {
            val noteA = notes[i]
            val textLowerA = lowerContents[i]
            stamp++
            var activeCount = 0

            fun markCandidate(j: Int) {
                if (j != i && candidateStamp[j] != stamp) {
                    candidateStamp[j] = stamp
                    tagCounts[j] = 0
                    conceptCounts[j] = 0
                    entityCounts[j] = 0
                    bm25CandidateScores[j] = 0f
                    activeCandidates[activeCount++] = j
                }
            }

            // 1. Gather cross-reference candidate targets via rarest-anchor inverted index
            crossStamp++
            var crossCount = 0
            for (tok in alnumTokenSets[i]) {
                val list = crossRefAnchorIndex[tok] ?: continue
                for (k in list.indices) {
                    val j = list[k]
                    if (j != i && crossRefCandidateStamp[j] != crossStamp) {
                        crossRefCandidateStamp[j] = crossStamp
                        crossRefTargets[crossCount++] = j
                        markCandidate(j)
                    }
                }
            }
            for (k in crossRefNoAnchorNotes.indices) {
                val j = crossRefNoAnchorNotes[k]
                if (j != i && crossRefCandidateStamp[j] != crossStamp) {
                    crossRefCandidateStamp[j] = crossStamp
                    crossRefTargets[crossCount++] = j
                    markCandidate(j)
                }
            }

            // 2. Shared tags via inverted index
            for (tag in noteTagSets[i]) {
                val list = tagIndex[tag] ?: continue
                for (k in list.indices) {
                    val j = list[k]
                    if (j != i) {
                        markCandidate(j)
                        tagCounts[j]++
                    }
                }
            }

            // 3. BM25 candidates (at most BM25_CANDIDATES_PER_NOTE entries)
            val bm25ForA = bm25Candidates[i]
            if (bm25ForA.isNotEmpty()) {
                for ((targetName, score) in bm25ForA) {
                    if (score <= 0f) continue
                    val targetIndices = indicesByFileName[targetName] ?: continue
                    for (k in targetIndices.indices) {
                        val j = targetIndices[k]
                        if (j != i) {
                            markCandidate(j)
                            bm25CandidateScores[j] = score
                        }
                    }
                }
            }

            // 4. Embedding candidates
            val embMapA = embeddingMatches[i]
            if (embMapA != null) {
                for ((j, _) in embMapA) {
                    markCandidate(j)
                }
            }

            // 5. Shared concepts via inverted index
            for (c in noteConceptSets[i]) {
                val list = conceptIndex[c] ?: continue
                for (k in list.indices) {
                    val j = list[k]
                    if (j != i) {
                        markCandidate(j)
                        conceptCounts[j]++
                    }
                }
            }

            // 6. Shared entities via inverted index
            for (e in noteEntitySets[i]) {
                val list = entityIndex[e] ?: continue
                for (k in list.indices) {
                    val j = list[k]
                    if (j != i) {
                        markCandidate(j)
                        entityCounts[j]++
                    }
                }
            }

            if (activeCount == 0) continue
            java.util.Arrays.sort(activeCandidates, 0, activeCount)

            val noteConnections = mutableListOf<NoteConnection>()
            val tokensA = noteContentTokens[i]

            for (idx in 0 until activeCount) {
                val j = activeCandidates[idx]
                val noteB = notes[j]

                var sigCount = 0
                signalNames.clear()

                // 1. Cross-references (only if noteB was flagged by anchor index)
                if (crossRefCandidateStamp[j] == crossStamp) {
                    val cands = crossRefCandidatesByNote[j]
                    var matched = false
                    for (cIdx in cands.indices) {
                        if (cands[cIdx].matches(textLowerA, alnumTokenSets[i])) {
                            matched = true
                            break
                        }
                    }
                    if (matched) {
                        signalNames.add(SIGNAL_CROSS_REF)
                        signalValues[sigCount++] = STRENGTH_CROSS_REF
                    }
                }

                // 2. Shared tags
                if (tagCounts[j] >= MIN_SHARED_TAGS) {
                    signalNames.add(SIGNAL_TAGS)
                    signalValues[sigCount++] = STRENGTH_SHARED_TAGS
                }

                // 3. BM25 content similarity (shared tokens checked ONLY when BM25 > 0)
                val contentScore = bm25CandidateScores[j]
                if (contentScore > 0f && hasAtLeastShared(tokensA, noteContentTokens[j], MIN_SHARED_CONTENT_TOKENS)) {
                    val mapped = (0.3f + contentScore.coerceIn(0f, 1f) * 0.4f).coerceIn(0.3f, 0.7f)
                    signalNames.add(SIGNAL_CONTENT)
                    signalValues[sigCount++] = mapped
                }

                // 4. Embedding cosine similarity
                val embeddingScore = embMapA?.get(j) ?: 0f
                if (embeddingScore > 0f) {
                    signalNames.add(SIGNAL_SEMANTIC)
                    signalValues[sigCount++] = embeddingScore
                }

                // 5. Shared concepts
                if (conceptCounts[j] >= MIN_SHARED_CONCEPTS) {
                    signalNames.add(SIGNAL_CONCEPT)
                    signalValues[sigCount++] = STRENGTH_SHARED_CONCEPTS
                }

                // 6. Shared memory-layer entities
                if (entityCounts[j] >= MIN_SHARED_ENTITIES) {
                    signalNames.add(SIGNAL_ENTITY)
                    signalValues[sigCount++] = STRENGTH_SHARED_ENTITIES
                }

                // Category (0.1) and temporal (0.2) alone can never reach MIN_CONNECTION_STRENGTH (0.4).
                if (sigCount == 0) continue

                // 7. Category match (weak)
                if (noteA.category == noteB.category &&
                    noteA.category != "Uncategorized" &&
                    noteA.category.isNotBlank()
                ) {
                    signalNames.add(SIGNAL_CATEGORY)
                    signalValues[sigCount++] = STRENGTH_CATEGORY
                }

                // 8. Temporal proximity (weak)
                val timeDiff = kotlin.math.abs(noteA.lastModifiedEpoch - noteB.lastModifiedEpoch)
                if (timeDiff in 1..TEMPORAL_WINDOW_MS) {
                    signalNames.add(SIGNAL_TEMPORAL)
                    signalValues[sigCount++] = STRENGTH_TEMPORAL
                }

                var maxSignal = signalValues[0]
                var dominantIdx = 0
                var agreementCount = if (signalValues[0] >= SIGNAL_AGREEMENT_FLOOR) 1 else 0
                for (sIdx in 1 until sigCount) {
                    val v = signalValues[sIdx]
                    if (v > maxSignal) {
                        maxSignal = v
                        dominantIdx = sIdx
                    }
                    if (v >= SIGNAL_AGREEMENT_FLOOR) {
                        agreementCount++
                    }
                }
                val bonus = SIGNAL_AGREEMENT_BONUS * (agreementCount - 1).coerceAtLeast(0)
                val combined = (maxSignal + bonus).coerceAtMost(1f)
                if (combined < MIN_CONNECTION_STRENGTH) continue

                val relationship = if (signalNames.contains(SIGNAL_CROSS_REF)) {
                    "references"
                } else {
                    "related"
                }
                val dominant = signalNames[dominantIdx]
                val contributingSignals = signalNames.distinct()

                noteConnections.add(NoteConnection(
                    sourceFileName = noteA.fileName,
                    targetFileName = noteB.fileName,
                    relationship = relationship,
                    strength = combined,
                    source = dominant,
                    signals = contributingSignals
                ))
            }

            if (noteConnections.isNotEmpty()) {
                connections.addAll(
                    noteConnections
                        .distinctBy { it.targetFileName }
                        .sortedByDescending { it.strength }
                        .take(MAX_CONNECTIONS_PER_NOTE)
                )
            }
        }

        // Deduplicate: keep the strongest connection between any pair
        val deduped = connections
            .groupBy { pairKey(it.sourceFileName, it.targetFileName) }
            .map { (_, group) -> group.maxByOrNull { it.strength }!! }

        val elapsed = System.currentTimeMillis() - start
        Log.i(TAG, "Graph computed: ${deduped.size} connections from ${notes.size} notes in ${elapsed}ms")

        return NoteGraph(
            connections = deduped,
            lastComputed = System.currentTimeMillis()
        )
    }

    private class CrossRefCandidate(
        val phrase: String,
        val hasSpace: Boolean,
        val regex: Regex?,
        val alnumRuns: List<String>
    ) {
        fun rarestAnchor(tokenDf: Map<String, Int>): String? {
            if (alnumRuns.isEmpty()) return null
            var best = alnumRuns[0]
            var bestDf = tokenDf[best] ?: 0
            for (k in 1 until alnumRuns.size) {
                val run = alnumRuns[k]
                val df = tokenDf[run] ?: 0
                if (df < bestDf) {
                    best = run
                    bestDf = df
                }
            }
            return best
        }

        fun matches(textLower: String, tokensInText: Set<String>): Boolean {
            for (k in alnumRuns.indices) {
                if (alnumRuns[k] !in tokensInText) return false
            }
            if (textLower.indexOf(phrase) < 0) return false
            return if (hasSpace) {
                regex!!.containsMatchIn(textLower)
            } else {
                wordBoundaryMatchSingle(textLower, phrase)
            }
        }

        private fun isAsciiAlnum(c: Char): Boolean =
            (c in 'a'..'z') || (c in '0'..'9')

        private fun wordBoundaryMatchSingle(text: String, phrase: String): Boolean {
            if (phrase.isEmpty()) return false
            var idx = text.indexOf(phrase)
            val pLen = phrase.length
            val tLen = text.length
            while (idx >= 0) {
                val leftOk = idx == 0 || !isAsciiAlnum(text[idx - 1])
                val end = idx + pLen
                val rightOk = end == tLen || !isAsciiAlnum(text[end])
                if (leftOk && rightOk) return true
                idx = text.indexOf(phrase, idx + 1)
            }
            return false
        }
    }

    private fun buildCrossRefCandidates(other: NoteFile): List<CrossRefCandidate> {
        val displayTitle = other.fileName.noteDisplayTitle().lowercase()
        val rawFileName = other.fileName.lowercase()
        val stem = rawFileName.removeSuffix(".json").removeSuffix(".txt").replace("_", " ")

        val rawList = listOf(displayTitle, rawFileName, stem)
            .filter { it.isNotBlank() }
            .distinct()

        return rawList.map { phrase ->
            val hasSpace = phrase.contains(" ")
            val regex = if (hasSpace) Regex("\\b${Regex.escape(phrase)}\\b") else null
            CrossRefCandidate(
                phrase = phrase,
                hasSpace = hasSpace,
                regex = regex,
                alnumRuns = extractAlnumList(phrase)
            )
        }
    }

    private fun extractAlnumTokens(text: String): HashSet<String> {
        val set = HashSet<String>()
        val len = text.length
        var i = 0
        while (i < len) {
            if (isAsciiAlnum(text[i])) {
                val start = i
                i++
                while (i < len && isAsciiAlnum(text[i])) i++
                set.add(text.substring(start, i))
            } else {
                i++
            }
        }
        return set
    }

    private fun extractAlnumList(text: String): List<String> {
        val list = ArrayList<String>(4)
        val len = text.length
        var i = 0
        while (i < len) {
            if (isAsciiAlnum(text[i])) {
                val start = i
                i++
                while (i < len && isAsciiAlnum(text[i])) i++
                list.add(text.substring(start, i))
            } else {
                i++
            }
        }
        return list
    }

    private fun hasAtLeastShared(a: Set<String>, b: Set<String>, minShared: Int): Boolean {
        if (a.size < minShared || b.size < minShared) return false
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        var count = 0
        for (item in smaller) {
            if (item in larger) {
                count++
                if (count >= minShared) return true
            }
        }
        return false
    }

    private fun dotProduct(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        var i = 0
        val limit = a.size - 3
        while (i < limit) {
            sum += a[i] * b[i] +
                a[i + 1] * b[i + 1] +
                a[i + 2] * b[i + 2] +
                a[i + 3] * b[i + 3]
            i += 4
        }
        while (i < a.size) {
            sum += a[i] * b[i]
            i++
        }
        return sum
    }

    /**
     * Compute content similarity between two notes using BM25.
     * Uses note A's content as a query against note B's content.
     */
    fun computeContentSimilarity(noteA: NoteFile, noteB: NoteFile): Float {
        // Use a small index to score note A against note B
        val miniIndex = NoteSearchIndex()
        miniIndex.rebuildIndex(listOf(noteB))
        val results = miniIndex.search(noteA.content.take(500), maxResults = 1)
        return results.firstOrNull()?.score ?: 0f
    }

    private fun isAsciiAlnum(c: Char): Boolean =
        (c in 'a'..'z') || (c in '0'..'9')

    private fun pairKey(a: String, b: String): String {
        return if (a < b) "$a|$b" else "$b|$a"
    }
}
