package com.noteflowai.app.data.search

/**
 * Header-preserving Markdown table formatting and row-aware context-budget truncation
 * (adapted from RAG-Anything's `token_budget.py` for on-device Markdown RAG).
 *
 * Ensures tables imported from DOCX/PDF/notes keep their column header row and
 * separator intact when truncated to fit tight on-device LLM token budgets.
 */
object TableBudgetUtils {

    private val TABLE_ROW_REGEX = Regex("^\\s*\\|.*\\|\\s*$")
    private val TABLE_SEP_REGEX = Regex("^\\s*\\|(?:\\s*:?-{3,}:?\\s*\\|)+\\s*$")

    /**
     * Format a 2D list of table cell strings into a canonical Markdown table.
     */
    fun formatMarkdownTable(rows: List<List<String>>): String {
        val nonEmptyRows = rows.filter { row -> row.any { it.isNotBlank() } }
        if (nonEmptyRows.isEmpty()) return ""

        val colCount = nonEmptyRows.maxOf { it.size }.coerceAtLeast(1)
        fun normalizeRow(row: List<String>): String {
            val cells = (0 until colCount).map { idx ->
                row.getOrElse(idx) { "" }
                    .replace("\r", " ")
                    .replace("\n", " ")
                    .replace("|", "\\|")
                    .trim()
            }
            return "| ${cells.joinToString(" | ")} |"
        }

        val sb = StringBuilder()
        sb.appendLine(normalizeRow(nonEmptyRows.first()))
        sb.appendLine("| ${List(colCount) { "---" }.joinToString(" | ")} |")
        for (i in 1 until nonEmptyRows.size) {
            sb.appendLine(normalizeRow(nonEmptyRows[i]))
        }
        return sb.toString().trimEnd()
    }

    /**
     * Returns true if [text] contains at least one Markdown table (header + separator).
     */
    fun containsMarkdownTable(text: String): Boolean {
        val lines = text.lines()
        for (i in 0 until lines.size - 1) {
            if (TABLE_ROW_REGEX.matches(lines[i]) && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                return true
            }
        }
        return false
    }

    /**
     * Truncate a single Markdown table to fit within [maxChars] while keeping the header
     * and separator rows intact and appending an explicit row-omission marker.
     */
    fun truncateSingleMarkdownTable(tableText: String, maxChars: Int): String {
        val trimmed = tableText.trim()
        if (maxChars <= 0 || trimmed.length <= maxChars) return trimmed

        val lines = trimmed.lines()
        if (lines.size < 2 || !TABLE_ROW_REGEX.matches(lines[0]) || !TABLE_SEP_REGEX.matches(lines[1])) {
            return trimmed.take(maxChars).trimEnd()
        }

        val headerBlock = "${lines[0]}\n${lines[1]}"
        val dataRows = lines.drop(2)
        if (dataRows.isEmpty()) return headerBlock.take(maxChars)

        // Binary search max number of complete data rows that fit alongside header + omission marker
        fun render(keepCount: Int): String {
            val omitted = dataRows.size - keepCount
            val kept = if (keepCount > 0) "\n" + dataRows.take(keepCount).joinToString("\n") else ""
            val marker = if (omitted > 0) {
                "\n<!-- $omitted rows omitted for context budget; total rows: ${dataRows.size} -->"
            } else ""
            return headerBlock + kept + marker
        }

        if (render(0).length > maxChars) {
            return render(0).take(maxChars).trimEnd()
        }

        var low = 0
        var high = dataRows.size
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (render(mid).length <= maxChars) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        return render(low)
    }

    /**
     * Truncate [text] to fit [maxChars] while preserving Markdown table headers and
     * whole rows whenever tables are present.
     */
    fun truncatePreservingTables(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        if (!containsMarkdownTable(text)) {
            return if (maxChars > 3) text.take(maxChars - 3).trimEnd() + "..." else text.take(maxChars)
        }

        val lines = text.lines()
        val blocks = mutableListOf<Pair<Boolean, String>>() // isTable to blockText
        var i = 0
        val proseBuf = StringBuilder()

        fun flushProse() {
            val p = proseBuf.toString().trim()
            if (p.isNotEmpty()) blocks.add(false to p)
            proseBuf.setLength(0)
        }

        while (i < lines.size) {
            if (i + 1 < lines.size &&
                TABLE_ROW_REGEX.matches(lines[i]) &&
                TABLE_SEP_REGEX.matches(lines[i + 1])
            ) {
                flushProse()
                val tableLines = mutableListOf(lines[i], lines[i + 1])
                i += 2
                while (i < lines.size && TABLE_ROW_REGEX.matches(lines[i])) {
                    tableLines.add(lines[i])
                    i++
                }
                blocks.add(true to tableLines.joinToString("\n"))
            } else {
                proseBuf.appendLine(lines[i])
                i++
            }
        }
        flushProse()

        val out = StringBuilder()
        for ((isTable, block) in blocks) {
            val sep = if (out.isNotEmpty()) "\n\n" else ""
            val remaining = maxChars - out.length - sep.length
            if (remaining <= 0) break

            if (block.length <= remaining) {
                out.append(sep).append(block)
            } else if (isTable) {
                val truncatedTable = truncateSingleMarkdownTable(block, remaining)
                if (truncatedTable.isNotEmpty()) {
                    out.append(sep).append(truncatedTable)
                }
                break
            } else {
                if (remaining >= 40) {
                    out.append(sep).append(block.take(remaining - 3).trimEnd()).append("...")
                }
                break
            }
        }
        return out.toString()
    }
}
