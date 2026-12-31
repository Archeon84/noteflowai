package com.noteflowai.app.data.sync

import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.data.displayTitle
import java.security.MessageDigest

data class ParsedMarkdownNote(
    val title: String?,
    val category: String,
    val tags: List<String>,
    val pinned: Boolean,
    val createdAt: String,
    val updatedAt: String,
    val body: String,
    val hasFrontmatter: Boolean
)

object MarkdownFrontmatterCodec {

    private val INVALID_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|]+")

    fun encode(note: NoteFile): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("title: ").append(quoteYaml(note.displayTitle)).append("\n")
        sb.append("category: ").append(quoteYaml(note.category.ifBlank { "Uncategorized" })).append("\n")
        if (note.tags.isEmpty()) {
            sb.append("tags: []\n")
        } else {
            sb.append("tags: [")
            sb.append(note.tags.joinToString(", ") { quoteYamlIfNeeded(it) })
            sb.append("]\n")
        }
        sb.append("pinned: ").append(note.pinned).append("\n")
        if (note.createdAt.isNotBlank()) {
            sb.append("created: ").append(quoteYaml(note.createdAt)).append("\n")
        }
        if (note.lastModified.isNotBlank()) {
            sb.append("updated: ").append(quoteYaml(note.lastModified)).append("\n")
        }
        sb.append("source: noteflowai\n")
        sb.append("---\n\n")
        sb.append(note.content)
        return sb.toString()
    }

    fun decode(markdown: String, fallbackFileName: String): ParsedMarkdownNote {
        val normalized = markdown.replace("\r\n", "\n")
        val fallbackTitle = fallbackFileName
            .removeSuffix(".md")
            .removeSuffix(".MD")
            .replace('_', ' ')
            .trim()
            .ifBlank { null }

        if (!normalized.startsWith("---\n")) {
            return ParsedMarkdownNote(
                title = fallbackTitle,
                category = "Uncategorized",
                tags = emptyList(),
                pinned = false,
                createdAt = "",
                updatedAt = "",
                body = normalized,
                hasFrontmatter = false
            )
        }

        val closingMarkerIdx = normalized.indexOf("\n---", startIndex = 3)
        if (closingMarkerIdx < 0) {
            return ParsedMarkdownNote(
                title = fallbackTitle,
                category = "Uncategorized",
                tags = emptyList(),
                pinned = false,
                createdAt = "",
                updatedAt = "",
                body = normalized,
                hasFrontmatter = false
            )
        }

        val afterClose = closingMarkerIdx + 4
        val validClose = afterClose == normalized.length || normalized[afterClose] == '\n'
        if (!validClose) {
            return ParsedMarkdownNote(
                title = fallbackTitle,
                category = "Uncategorized",
                tags = emptyList(),
                pinned = false,
                createdAt = "",
                updatedAt = "",
                body = normalized,
                hasFrontmatter = false
            )
        }

        val frontmatterText = normalized.substring(4, closingMarkerIdx)
        var bodyStart = afterClose
        if (bodyStart < normalized.length && normalized[bodyStart] == '\n') bodyStart++
        if (bodyStart < normalized.length && normalized[bodyStart] == '\n') bodyStart++
        val body = if (bodyStart <= normalized.length) normalized.substring(bodyStart) else ""

        var title: String? = fallbackTitle
        var category = "Uncategorized"
        val tags = mutableListOf<String>()
        var pinned = false
        var createdAt = ""
        var updatedAt = ""
        var inTagsList = false

        for (rawLine in frontmatterText.lineSequence()) {
            val line = rawLine.trimEnd()
            if (line.isBlank()) {
                continue
            }
            val trimmed = line.trimStart()
            if (inTagsList && trimmed.startsWith("- ")) {
                val item = unquoteYaml(trimmed.removePrefix("- ").trim())
                if (item.isNotBlank()) tags.add(item)
                continue
            }
            inTagsList = false

            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val key = line.substring(0, colonIdx).trim().lowercase()
            val value = line.substring(colonIdx + 1).trim()

            when (key) {
                "title" -> {
                    val parsed = unquoteYaml(value)
                    if (parsed.isNotBlank()) title = parsed
                }
                "category" -> {
                    val parsed = unquoteYaml(value)
                    if (parsed.isNotBlank()) category = parsed
                }
                "tags" -> {
                    when {
                        value.isEmpty() -> inTagsList = true
                        value.startsWith("[") && value.endsWith("]") -> {
                            val inner = value.substring(1, value.length - 1).trim()
                            if (inner.isNotEmpty()) {
                                splitInlineYamlList(inner).forEach { token ->
                                    val unquoted = unquoteYaml(token.trim())
                                    if (unquoted.isNotBlank()) tags.add(unquoted)
                                }
                            }
                        }
                        else -> {
                            val single = unquoteYaml(value)
                            if (single.isNotBlank()) tags.add(single)
                        }
                    }
                }
                "pinned" -> pinned = value.equals("true", ignoreCase = true)
                "created" -> createdAt = unquoteYaml(value)
                "updated" -> updatedAt = unquoteYaml(value)
            }
        }

        return ParsedMarkdownNote(
            title = title,
            category = category,
            tags = tags.distinct(),
            pinned = pinned,
            createdAt = createdAt,
            updatedAt = updatedAt,
            body = body,
            hasFrontmatter = true
        )
    }

    fun toMarkdownFileName(noteFileName: String): String {
        val base = noteFileName
            .replace(Regex("\\.(json|txt|md)$", RegexOption.IGNORE_CASE), "")
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim()
            .ifBlank { "note" }
            .take(180)
        return "$base.md"
    }

    fun toNoteFileName(mdFileName: String): String {
        val base = mdFileName
            .replace(Regex("\\.md$", RegexOption.IGNORE_CASE), "")
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim()
            .ifBlank { "note" }
            .take(180)
        return "$base.json"
    }

    fun contentHash(text: String): String {
        val normalized = text.replace("\r\n", "\n")
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun quoteYaml(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
        return "\"$escaped\""
    }

    private fun quoteYamlIfNeeded(value: String): String {
        val needsQuote = value.isEmpty() ||
            value.first().isWhitespace() ||
            value.last().isWhitespace() ||
            value.any { it in ":#\"\\[]{},'\n\r" }
        return if (needsQuote) quoteYaml(value) else value
    }

    private fun unquoteYaml(raw: String): String {
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            val inner = raw.substring(1, raw.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    val next = inner[i + 1]
                    when (next) {
                        '\\' -> sb.append('\\')
                        '"' -> sb.append('"')
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
        if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
            return raw.substring(1, raw.length - 1).replace("''", "'")
        }
        return raw
    }

    private fun splitInlineYamlList(inner: String): List<String> {
        val items = mutableListOf<String>()
        val current = StringBuilder()
        var inDoubleQuotes = false
        var inSingleQuotes = false
        var escaped = false

        for (ch in inner) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (inDoubleQuotes && ch == '\\') {
                current.append(ch)
                escaped = true
                continue
            }
            if (!inSingleQuotes && ch == '"') {
                inDoubleQuotes = !inDoubleQuotes
                current.append(ch)
                continue
            }
            if (!inDoubleQuotes && ch == '\'') {
                inSingleQuotes = !inSingleQuotes
                current.append(ch)
                continue
            }
            if (!inDoubleQuotes && !inSingleQuotes && ch == ',') {
                items.add(current.toString())
                current.clear()
                continue
            }
            current.append(ch)
        }
        if (current.isNotEmpty()) {
            items.add(current.toString())
        }
        return items
    }
}
