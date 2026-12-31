package com.noteflowai.app.data.search

/**
 * Shared Unicode- and CJK-aware tokenization helpers so downstream RAG stages
 * (segment scoring, snippet extraction, grounding overlap, centroid windows)
 * behave consistently with [NoteSearchIndex].
 */
object UnicodeTokenizer {

    fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || // CJK Unified Ideographs
            (code in 0x3400..0x4DBF) ||    // CJK Extension A
            (code in 0x3040..0x309F) ||    // Hiragana
            (code in 0x30A0..0x30FF) ||    // Katakana
            (code in 0xAC00..0xD7AF)       // Hangul Syllables
    }

    /**
     * Extracts lowercased Unicode word tokens (`Character.isLetterOrDigit`) plus
     * CJK unigrams and bigrams so Chinese/Japanese/Korean text is never stripped.
     */
    fun tokenizeUnicodeAndCjk(
        text: String,
        minLatinLen: Int = 2,
        filterStopWords: Boolean = false
    ): List<String> {
        if (text.isBlank()) return emptyList()
        val lower = text.lowercase(java.util.Locale.ROOT)
        val tokens = ArrayList<String>()
        val buf = StringBuilder()
        var prevCjk: Char? = null

        fun flushWord() {
            if (buf.length >= minLatinLen) {
                val tok = buf.toString()
                if (!filterStopWords || !StopWords.contains(tok)) {
                    tokens.add(tok)
                }
            }
            buf.setLength(0)
        }

        for (c in lower) {
            if (isCjkChar(c)) {
                flushWord()
                tokens.add(c.toString())
                prevCjk?.let { p -> tokens.add("$p$c") }
                prevCjk = c
            } else if (Character.isLetterOrDigit(c)) {
                prevCjk = null
                buf.append(c)
            } else {
                prevCjk = null
                flushWord()
            }
        }
        flushWord()
        return tokens
    }
}
