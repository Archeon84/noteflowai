package com.noteflowai.app.data.search

/**
 * Extracts the most relevant sentence/paragraph from a note.
 *
 * Instead of fixed-window excerpts, finds the passage that best
 * matches the query using sentence-level scoring.
 */
open class SmartSnippetExtractor {

    data class SmartSnippet(
        val text: String,
        val score: Float,          // relevance of this snippet
        val sentenceIndex: Int,    // position in the note
        val isPartial: Boolean     // true if truncated
    )

    companion object {
        const val DEFAULT_MAX_SNIPPET_LENGTH = 2500
        const val LIST_MAX_SNIPPET_LENGTH = 3500
        private const val CONTEXT_SENTENCES = 1  // sentences before/after the best match

        private val LIST_ITEM_REGEX = Regex("""^(\s*[-*•]|\s*\d+[.)]|\s*[\w\s/().-]{1,35}[:.]|\s*(?:id|ic|nric|no|dob)\b.*?[:.]?)\s+.*""", RegexOption.IGNORE_CASE)
        private val LIST_OR_COMPREHENSIVE_QUERY = Regex(
            """\b(list|all|every|dates|items|tasks|steps|points|summarize|full|schedule|agenda|events)\b""",
            RegexOption.IGNORE_CASE
        )

        // Tokenizer regexes hoisted so they are compiled once, not per call.
        private val SENTENCE_SPLIT = Regex(
            """(?:(?<=[。！？])|(?<!\b\d{1,4})(?<!\b(?:no|mr|mrs|ms|dr|vs|etc|i\.e|e\.g|dob|id|ic|card|jan|feb|mar|apr|jun|jul|aug|sep|oct|nov|dec))[.!?]+(?:\s+|\n+))""",
            RegexOption.IGNORE_CASE
        )
        private val NON_ALNUM = Regex("[^a-z0-9\\s]")
        private val WHITESPACE = Regex("\\s+")

        /** Common synonym groups for better snippet matching. */
        private val SYNONYM_GROUPS = listOf(
            setOf("birthday", "birthdate", "dob", "birth", "born"),
            setOf("identity", "id", "ic", "nric", "passport", "identification"),
            setOf("phone", "telephone", "mobile", "contact", "cell"),
            setOf("address", "residence", "location", "street"),
            setOf("ai", "artificial", "intelligence", "ml", "machine", "learning"),
            setOf("app", "application", "software", "program"),
            setOf("api", "interface", "endpoint", "rest"),
            setOf("data", "information", "dataset", "records"),
            setOf("code", "programming", "development", "coding", "script"),
            setOf("design", "ui", "ux", "interface", "layout"),
            setOf("database", "db", "storage", "repository"),
            setOf("test", "testing", "qa", "quality"),
            setOf("deploy", "deployment", "release", "ship"),
            setOf("bug", "error", "issue", "defect", "fix"),
            setOf("feature", "functionality", "capability"),
            setOf("note", "document", "file", "page"),
            setOf("search", "find", "query", "lookup"),
            setOf("chat", "message", "conversation", "talk"),
            setOf("image", "photo", "picture", "visual"),
            setOf("audio", "sound", "music", "recording"),
            setOf("video", "film", "movie", "clip"),
            setOf("pdf", "document", "file"),
            setOf("android", "mobile", "phone", "device"),
            setOf("kotlin", "java", "jvm"),
            setOf("python", "script", "automation"),
            setOf("web", "internet", "online", "browser"),
            setOf("security", "auth", "authentication", "permission"),
            setOf("performance", "speed", "optimize", "fast"),
            setOf("settings", "config", "configuration", "preferences"),
            setOf("model", "llm", "gpt", "transformer", "neural")
        )

        /** Build a lookup map: token -> set of synonyms including itself. */
        private val synonymIndex: Map<String, Set<String>> by lazy {
            val map = mutableMapOf<String, MutableSet<String>>()
            for (group in SYNONYM_GROUPS) {
                for (token in group) {
                    map.getOrPut(token) { mutableSetOf() }.addAll(group)
                }
            }
            map
        }

        /** Expand a token to include its synonyms. */
        fun expandSynonyms(token: String): Set<String> {
            return synonymIndex[token.lowercase(java.util.Locale.ROOT)] ?: setOf(token.lowercase(java.util.Locale.ROOT))
        }
    }

    /**
     * Extract the most relevant snippet from note content.
     *
     * @param text Full note content
     * @param queryTokens Tokenized search query
     * @param maxSnippetLength Maximum length for the snippet (defaults to 1000, 1500 for list queries)
     * @return Best matching snippet
     */
    open fun extract(
        text: String,
        queryTokens: List<String>,
        maxSnippetLength: Int = DEFAULT_MAX_SNIPPET_LENGTH
    ): SmartSnippet {
        val isListQuery = queryTokens.any { LIST_OR_COMPREHENSIVE_QUERY.containsMatchIn(it) }
        val effectiveMaxLen = if (isListQuery && maxSnippetLength < LIST_MAX_SNIPPET_LENGTH) {
            LIST_MAX_SNIPPET_LENGTH
        } else {
            maxSnippetLength
        }

        if (text.isBlank() || queryTokens.isEmpty()) {
            return SmartSnippet(
                text = truncateSafely(text, effectiveMaxLen),
                score = 0f,
                sentenceIndex = 0,
                isPartial = text.length > effectiveMaxLen
            )
        }

        // Synonym sets expanded once per extract — the old code re-expanded
        // per line AND per sentence inside the scoring loop.
        val expandedSynonyms = queryTokens.associateWith { expandSynonyms(it) }

        // If the entire text fits comfortably inside effectiveMaxLen, preserve the
        // note in its entirety to avoid slicing lists, dates, or identities.
        if (text.length <= effectiveMaxLen) {
            val score = computeRelevance(tokenizeSimple(text), queryTokens, expandedSynonyms)
            return SmartSnippet(
                text = text.trim(),
                score = if (score > 0f) score else 0.5f,
                sentenceIndex = 0,
                isPartial = false
            )
        }

        // 1. Line-level scan to detect and extract full contiguous list blocks if match is in a list
        val lines = text.lines()
        val scoredLines = lines.mapIndexed { index, line ->
            val tokens = tokenizeSimple(line)
            val score = computeRelevance(tokens, queryTokens, expandedSynonyms)
            Triple(index, line, score)
        }
        val bestLine = scoredLines.maxByOrNull { it.third }

        if (bestLine != null && bestLine.third > 0f && isListItem(bestLine.second)) {
            val startLine = findListStart(lines, bestLine.first)
            val endLine = findListEnd(lines, bestLine.first)
            val listBlock = lines.subList(startLine, endLine + 1).joinToString("\n").trim()

            val truncated = truncateSafely(listBlock, effectiveMaxLen)

            return SmartSnippet(
                text = truncated,
                score = bestLine.third,
                sentenceIndex = bestLine.first,
                isPartial = listBlock.length > effectiveMaxLen
            )
        }

        // 2. Sentence-level extraction with context sentences
        val sentences = splitSentences(text)
        if (sentences.isEmpty()) {
            val truncated = truncateSafely(text, effectiveMaxLen)
            return SmartSnippet(text = truncated, score = 0f, sentenceIndex = 0, isPartial = text.length > effectiveMaxLen)
        }

        val scored = sentences.mapIndexed { index, sentence ->
            val sentenceTokens = tokenizeSimple(sentence)
            val score = computeRelevance(sentenceTokens, queryTokens, expandedSynonyms)
            Triple(index, sentence, score)
        }

        val best = scored.maxByOrNull { it.third } ?: scored.first()

        val contextCount = if (isListQuery) 3 else CONTEXT_SENTENCES
        var startIdx = (best.first - contextCount).coerceAtLeast(0)
        var endIdx = (best.first + contextCount).coerceAtMost(sentences.lastIndex)

        fun joinRange(s: Int, e: Int): String =
            (s..e).joinToString("\n") { sentences[it].trim() }

        // Expand outward within effectiveMaxLen so an answer immediately following a
        // matched heading or question sentence is not starved by CONTEXT_SENTENCES = 1.
        var expanded = true
        while (expanded) {
            expanded = false
            if (endIdx < sentences.lastIndex) {
                val candidate = joinRange(startIdx, endIdx + 1)
                if (candidate.length <= effectiveMaxLen) {
                    endIdx++
                    expanded = true
                }
            }
            if (startIdx > 0) {
                val candidate = joinRange(startIdx - 1, endIdx)
                if (candidate.length <= effectiveMaxLen) {
                    startIdx--
                    expanded = true
                }
            }
        }

        val snippet = joinRange(startIdx, endIdx)

        val truncated = truncateSafely(snippet, effectiveMaxLen)

        return SmartSnippet(
            text = truncated,
            score = best.third,
            sentenceIndex = best.first,
            isPartial = snippet.length > effectiveMaxLen
        )
    }

    private fun isListItem(line: String): Boolean {
        val trimmed = line.trim()
        return LIST_ITEM_REGEX.matches(trimmed)
    }

    private fun findListStart(lines: List<String>, matchIndex: Int): Int {
        var idx = matchIndex
        while (idx > 0) {
            if (isListItem(lines[idx - 1])) {
                idx--
            } else if (lines[idx - 1].isBlank() && idx > 1 && isListItem(lines[idx - 2])) {
                idx -= 2
            } else {
                break
            }
        }
        // Include preceding intro line if it is a section header or label (e.g. "Items:", "## Dates")
        if (idx > 0) {
            val prev = lines[idx - 1].trim()
            if (prev.isNotBlank() && (prev.endsWith(":") || prev.startsWith("#") || prev.length < 40)) {
                idx--
            }
        }
        return idx
    }

    private fun findListEnd(lines: List<String>, matchIndex: Int): Int {
        var idx = matchIndex
        while (idx < lines.lastIndex) {
            if (isListItem(lines[idx + 1])) {
                idx++
            } else if (lines[idx + 1].isBlank() && idx + 2 <= lines.lastIndex && isListItem(lines[idx + 2])) {
                idx += 2
            } else {
                break
            }
        }
        return idx
    }

    private fun truncateSafely(text: String, maxLen: Int): String {
        if (text.length <= maxLen) return text.trim()
        val candidate = text.take(maxLen)
        val lastNewline = candidate.lastIndexOf('\n')
        return if (lastNewline > maxLen / 2) {
            candidate.substring(0, lastNewline).trimEnd() + "\n..."
        } else {
            val lastSpace = candidate.lastIndexOf(' ')
            if (lastSpace > maxLen / 2) {
                candidate.substring(0, lastSpace).trimEnd() + "..."
            } else {
                candidate.trimEnd() + "..."
            }
        }
    }

    private fun computeRelevance(
        sentenceTokens: List<String>,
        queryTokens: List<String>,
        expandedSynonyms: Map<String, Set<String>>
    ): Float {
        if (sentenceTokens.isEmpty() || queryTokens.isEmpty()) return 0f

        var matchScore = 0f
        for (qt in queryTokens) {
            // Token-boundary match: the old bidirectional substring let "ai"
            // match "air"/"said"/"pair" and "art" match "part", inflating
            // every snippet score. Exact plus plural-s only.
            val directMatch = sentenceTokens.any { tokenMatches(it, qt) }
            if (directMatch) {
                matchScore += 1f
                continue
            }
            // Synonym-expanded match
            val synonyms = expandedSynonyms[qt].orEmpty()
            if (sentenceTokens.any { st -> synonyms.any { syn -> tokenMatches(st, syn) } }) {
                matchScore += 0.7f  // partial credit for synonym match
            }
        }
        return (matchScore / queryTokens.size).coerceAtMost(1f)
    }

    private fun splitSentences(text: String): List<String> {
        return text.split(SENTENCE_SPLIT)
            .map { it.trim() }
            .filter {
                it.length > 10 ||
                    (it.length >= 4 && it.any(UnicodeTokenizer::isCjkChar)) ||
                    it.contains(":") ||
                    it.any { ch -> ch.isDigit() }
            }  // preserve data, numeric, and CJK fragments
    }

    /** Exact match or plural-s variant — never substring. */
    private fun tokenMatches(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length > b.length) return a == b + "s"
        if (b.length > a.length) return b == a + "s"
        return false
    }

    private fun tokenizeSimple(text: String): List<String> {
        return UnicodeTokenizer.tokenizeUnicodeAndCjk(
            text = text,
            minLatinLen = 2,
            filterStopWords = false
        )
    }
}
