package com.noteflowai.app.data.search

import kotlin.math.sqrt

/**
 * Query-time windowing for long-note offline reading.
 *
 * Supports hybrid section-aware chunking (Markdown headings first, merging tiny
 * sections, sliding-window splitting only oversized sections) with optional note
 * title & section breadcrumb injection so truncating on-device embedders never
 * lose document context. Pure JVM — directly unit-testable.
 *
 * Windows are ranked by cosine against the query embedding by [rankWindows];
 * callers embed each window (head+tail recommended — the on-device embedder
 * truncates to 128 tokens) and inject the top windows in document order.
 */
data class NoteWindow(
    val text: String,
    val index: Int,
    val total: Int,
    val sectionTitle: String? = null
)

private val MARKDOWN_HEADING_REGEX = Regex("^(#{1,6})\\s+(.+?)\\s*$")

private data class RawSection(
    val headingPath: String?,
    val body: String
)

fun splitNoteWindows(
    text: String,
    windowChars: Int = 2400,
    overlapChars: Int = 320,
    noteTitle: String? = null,
    sectionAware: Boolean = true,
    minSectionChars: Int = 350
): List<NoteWindow> {
    if (text.isBlank()) return emptyList()
    val trimmed = text.trim()

    val cleanTitle = noteTitle?.trim()?.takeIf { it.isNotEmpty() }
    val hasHeadings = sectionAware && trimmed.lineSequence().any { MARKDOWN_HEADING_REGEX.matches(it) }

    if (!hasHeadings) {
        val header = buildContextHeader(cleanTitle, null)
        if (header.isEmpty() && trimmed.length <= windowChars) {
            return listOf(NoteWindow(trimmed, 0, 1))
        }
        val chunks = splitWithHeader(trimmed, header, windowChars, overlapChars)
        return chunks.mapIndexed { i, w -> NoteWindow(w, i, chunks.size, sectionTitle = null) }
    }

    // 1. Parse into Markdown heading sections with breadcrumb paths ("H1 > H2").
    val rawSections = parseMarkdownSections(trimmed)

    // 2. Merge tiny sections (< minSectionChars) with adjacent sections when they fit.
    val mergedSections = mergeTinySections(rawSections, minSectionChars, windowChars)

    // 3. Emit intact sections or sliding-window oversized ones, prepending title/section header.
    val emitted = mutableListOf<Pair<String?, String>>()
    for (sec in mergedSections) {
        val header = buildContextHeader(cleanTitle, sec.headingPath)
        val chunks = splitWithHeader(sec.body, header, windowChars, overlapChars)
        for (chunk in chunks) {
            emitted.add(sec.headingPath to chunk)
        }
    }

    return emitted.mapIndexed { i, (secTitle, chunk) ->
        NoteWindow(text = chunk, index = i, total = emitted.size, sectionTitle = secTitle)
    }
}

private fun buildContextHeader(noteTitle: String?, sectionTitle: String?): String {
    val parts = mutableListOf<String>()
    if (!noteTitle.isNullOrBlank()) parts.add("Title: $noteTitle")
    if (!sectionTitle.isNullOrBlank()) parts.add("Section: $sectionTitle")
    return if (parts.isEmpty()) "" else parts.joinToString(" | ") + "\n"
}

private fun parseMarkdownSections(text: String): List<RawSection> {
    val sections = mutableListOf<RawSection>()
    val headingStack = mutableListOf<Pair<Int, String>>() // (level, title)
    var currentPath: String? = null
    val currentBody = StringBuilder()

    fun flush() {
        val body = currentBody.toString().trim()
        // Skip heading-only container lines (e.g. `# Parent` immediately followed by `## Child`)
        // so the parent still contributes to the breadcrumb stack without emitting an empty section.
        val hasContentBeyondHeading = body.lineSequence().any { line ->
            val t = line.trim()
            t.isNotEmpty() && !MARKDOWN_HEADING_REGEX.matches(t)
        }
        if (body.isNotEmpty() && hasContentBeyondHeading) {
            sections.add(RawSection(currentPath, body))
        }
        currentBody.setLength(0)
    }

    for (line in text.lineSequence()) {
        val match = MARKDOWN_HEADING_REGEX.matchEntire(line)
        if (match != null) {
            flush()
            val level = match.groupValues[1].length
            val title = match.groupValues[2].trim()
            while (headingStack.isNotEmpty() && headingStack.last().first >= level) {
                headingStack.removeAt(headingStack.lastIndex)
            }
            headingStack.add(level to title)
            currentPath = headingStack.joinToString(" > ") { it.second }
            currentBody.appendLine(line)
        } else {
            currentBody.appendLine(line)
        }
    }
    flush()
    return sections
}

private fun mergeTinySections(
    sections: List<RawSection>,
    minSectionChars: Int,
    windowChars: Int
): List<RawSection> {
    if (sections.size <= 1) return sections
    val merged = mutableListOf<RawSection>()
    var i = 0
    while (i < sections.size) {
        var cur = sections[i]
        // Merge forward if current section is tiny and combining fits within windowChars
        while (cur.body.length < minSectionChars && i + 1 < sections.size) {
            val next = sections[i + 1]
            if (cur.body.length + 2 + next.body.length <= windowChars) {
                val combinedPath = listOfNotNull(cur.headingPath, next.headingPath)
                    .distinct()
                    .joinToString(" / ")
                    .ifBlank { null }
                cur = RawSection(combinedPath, "${cur.body}\n\n${next.body}")
                i++
            } else {
                break
            }
        }
        // If the very last section is still tiny, try merging backward into previous
        if (cur.body.length < minSectionChars && merged.isNotEmpty()) {
            val prev = merged.last()
            if (prev.body.length + 2 + cur.body.length <= windowChars) {
                val combinedPath = listOfNotNull(prev.headingPath, cur.headingPath)
                    .distinct()
                    .joinToString(" / ")
                    .ifBlank { null }
                merged[merged.lastIndex] = RawSection(combinedPath, "${prev.body}\n\n${cur.body}")
                i++
                continue
            }
        }
        merged.add(cur)
        i++
    }
    return merged
}

internal fun splitWithHeader(
    text: String,
    header: String,
    windowChars: Int,
    overlapChars: Int
): List<String> {
    val effectiveHeader = if (header.length >= windowChars / 2) "" else header
    val bodyBudget = (windowChars - effectiveHeader.length).coerceAtLeast(1)
    val effectiveOverlap = overlapChars.coerceAtMost((bodyBudget / 3).coerceAtLeast(0))

    if (text.length <= bodyBudget) {
        return listOf((effectiveHeader + text).trim())
    }

    val paragraphs = text.split(Regex("\n\n+")).map { it.trim() }.filter { it.isNotEmpty() }
    val pieces = mutableListOf<String>()
    for (para in paragraphs) {
        var rest = para
        while (rest.length > bodyBudget) {
            val spaceCut = rest.lastIndexOf(' ', bodyBudget).takeIf { it > bodyBudget / 2 }
            val cjkCut = if (spaceCut == null) {
                var found = -1
                for (i in bodyBudget downTo (bodyBudget / 2 + 1)) {
                    val ch = rest[i - 1]
                    if (ch == '。' || ch == '！' || ch == '？' || ch == '，' || ch == '、' || ch == '\n') {
                        found = i
                        break
                    }
                }
                found.takeIf { it > 0 }
            } else null
            val cut = spaceCut ?: cjkCut ?: bodyBudget
            pieces.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) pieces.add(rest)
    }

    val windows = mutableListOf<String>()
    var current = StringBuilder()
    for (piece in pieces) {
        if (current.isNotEmpty() && current.length + 2 + piece.length > bodyBudget) {
            windows.add((effectiveHeader + current.toString()).trim())
            val tail = if (effectiveOverlap > 0) current.takeLast(effectiveOverlap) else ""
            val overlapStart = tail.indexOf(' ').takeIf { it >= 0 }?.plus(1) ?: 0
            current = StringBuilder(tail.substring(overlapStart))
            if (current.isNotEmpty()) current.append("\n\n")
        } else if (current.isNotEmpty()) {
            current.append("\n\n")
        }
        current.append(piece)
    }
    if (current.isNotBlank()) windows.add((effectiveHeader + current.toString()).trim())
    return windows
}

/**
 * Split a parent window into fine-grained, sentence-aligned sub-windows (~80–100 tokens,
 * default [maxSubChars] = 380) so truncating 128-token on-device embedders never drop
 * middle-of-window facts (adapted from all-in-rag's SentenceWindowNodeParser).
 *
 * Callers embed each sub-window via [rankWindows] and inject the full parent [NoteWindow]
 * for LLM generation.
 */
fun splitIntoSentenceSubWindows(
    text: String,
    maxSubChars: Int = 380,
    maxSubWindows: Int = 6
): List<String> {
    val clean = text.trim()
    if (clean.isEmpty()) return emptyList()
    if (clean.length <= maxSubChars) return listOf(clean)

    val sentences = clean.split(Regex("(?<=[。！？])|(?<=[.!?\\n])\\s+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val subWindows = mutableListOf<String>()
    var current = StringBuilder()

    for (s in sentences) {
        if (s.length > maxSubChars) {
            if (current.isNotEmpty()) {
                subWindows.add(current.toString().trim())
                current = StringBuilder()
            }
            var start = 0
            while (start < s.length) {
                val end = (start + maxSubChars).coerceAtMost(s.length)
                subWindows.add(s.substring(start, end).trim())
                start = end
            }
            continue
        }
        if (current.isNotEmpty() && current.length + 1 + s.length > maxSubChars) {
            subWindows.add(current.toString().trim())
            current = StringBuilder(s)
        } else {
            if (current.isNotEmpty()) current.append(' ')
            current.append(s)
        }
    }
    if (current.isNotBlank()) subWindows.add(current.toString().trim())

    if (subWindows.size <= maxSubWindows) return subWindows
    // Evenly sample across the parent window so head, middle, and tail are all covered
    return (0 until maxSubWindows).map { i ->
        val idx = (i * (subWindows.size - 1)) / (maxSubWindows - 1).coerceAtLeast(1)
        subWindows[idx]
    }.distinct()
}

/** Cosine similarity over raw float vectors (embeddings are L2-normalized). */
fun cosineSimilarityVec(a: FloatArray, b: FloatArray): Float {
    var dot = 0f
    var na = 0f
    var nb = 0f
    val n = minOf(a.size, b.size)
    for (i in 0 until n) {
        dot += a[i] * b[i]
        na += a[i] * a[i]
        nb += b[i] * b[i]
    }
    if (na == 0f || nb == 0f) return 0f
    return (dot / (sqrt(na) * sqrt(nb))).coerceIn(-1f, 1f)
}

/**
 * Rank window indices by best cosine against the query vector. Each window may
 * carry several embeddings (e.g. head + tail slices for truncating embedders);
 * the window score is the max over its embeddings. Returns indices sorted by
 * descending score.
 */
fun rankWindows(
    queryVector: FloatArray,
    windowVectors: List<List<FloatArray>>
): List<Int> {
    return windowVectors.indices
        .map { i ->
            val best = windowVectors[i].maxOfOrNull { cosineSimilarityVec(queryVector, it) } ?: 0f
            i to best
        }
        .sortedByDescending { it.second }
        .map { it.first }
}
