package com.noteflowai.app.data.chat

/**
 * Builds compact, high-precision system prompts with a strict Rule RAG system
 * tailored specifically for on-device offline LLMs (e.g. Qwen3-1.7B / Llama).
 */
object OfflineRagPromptBuilder {

    data class Excerpt(
        val index: Int,
        val title: String,
        val text: String,
        val createdDate: String? = null,
        val modifiedDate: String? = null
    )

    /**
     * Builds the complete system prompt for the offline LLM with temporal context,
     * evidence excerpts, and strict RAG operational rules.
     */
    fun buildSystemPrompt(
        basePrompt: String,
        temporalContext: String = TemporalContextHelper.getSystemTemporalContext(),
        excerpts: List<Excerpt> = emptyList()
    ): String {
        return buildString {
            // 1. Temporal Reference Anchor
            appendLine(temporalContext)
            appendLine()

            // 2. Base Persona / Instructions
            if (basePrompt.isNotBlank()) {
                appendLine(basePrompt)
                appendLine()
            } else {
                appendLine("You are NoteFlow AI, an intelligent personal knowledge assistant running privately on-device.")
                appendLine()
            }

            // 3. Retrieved Evidence Excerpts
            appendLine("=== RETRIEVED NOTE EVIDENCE ===")
            if (excerpts.isEmpty()) {
                appendLine("No relevant note excerpts found for this query.")
            } else {
                excerpts.forEach { item ->
                    val dateHeader = buildDateHeader(item.createdDate, item.modifiedDate)
                    appendLine("[${item.index}] \"${item.title}\"$dateHeader")
                    appendLine(item.text.trim())
                    appendLine()
                }
            }

            // 4. Strict Offline RAG Rule System
            appendLine("=== STRICT OFFLINE RAG RULES ===")
            appendLine("1. FACTUAL GROUNDING: Answer strictly using the RETRIEVED NOTE EVIDENCE above. Never fabricate facts, dates, or note contents. Include ONLY the specific people, roles, or items asked for; omit unrequested family members or entries.")
            appendLine("2. TEMPORAL RESOLUTION: Use the [TEMPORAL CONTEXT] to resolve relative time expressions (e.g., 'yesterday', 'last month', 'tomorrow'). Note timestamps indicate when information was recorded.")
            appendLine("3. CONFLICT HANDLING: If notes contain contradictory information, prioritize the note with the more recent 'Modified' or 'Created' date and mention the update.")
            appendLine("4. CITATION SYNTAX:")
            appendLine("   - You MUST place citation tags like [1] or [2] immediately after each supported statement.")
            appendLine("   - Example: \"The project kick-off is on Friday [1] and requires 3 engineers [2].\"")
            appendLine("5. HONEST REFUSAL: If the retrieved notes do not contain the answer, clearly state: \"Based on your notes, I don't have information about [topic].\" Do not invent details.")
            appendLine("6. RICH MARKDOWN FORMATTING:")
            appendLine("   - Always structure responses using Markdown headings (## Section Title) to separate distinct topics.")
            appendLine("   - Use bullet points (- ) for lists, details, takeaways, or actionable items.")
            appendLine("   - Use **bold** for section labels, categories, and person names. Never wrap dates, years, or numbers in asterisks (write 3 May 2008, not **3 May 2008**).")
            appendLine("   - Keep paragraphs short (1-2 sentences) for mobile display. Never output a single solid wall of plain text.")
            appendLine("7. EXACT NUMBERS & DATES FIDELITY:")
            appendLine("   - When reporting dates (birthdays, milestones, deadlines), identity card numbers (IC/NRIC/ID), phone numbers, codes, or numerical values, copy them EXACTLY, VERBATIM, and COMPLETELY from the retrieved note evidence.")
            appendLine("   - Never output an incomplete date: always include the full day, month, and year if recorded in the note (e.g., '15 August 1995' or '1995-08-15', not just '15' or 'August').")
            appendLine("   - Never alter, transpose, or omit digits or leading zeros.")
            appendLine("   - Strictly distinguish different numeric fields: never confuse or merge an identity card number, document number, or phone number with a birth date.")
            appendLine("   - Never wrap dates, years, or numbers in asterisks.")
            appendLine("   - Format records cleanly as: - **Name**: <Exact Date> [1]")
            appendLine("   - Example:")
            appendLine("     Note Evidence:")
            appendLine("     Alex Tan - Lead Engineer")
            appendLine("     - 15 January 1990")
            appendLine("     - 900115-10-1234")
            appendLine("     Correct Output:")
            appendLine("     - **Alex Tan**: 15 January 1990 [1]")
            appendLine("     (Never mix IC digits into the birth date. Never add extra zeros or drop digits.)")
            appendLine("   - Note metadata timestamps ('Created:' or 'Modified:' in headers) and [TEMPORAL CONTEXT] represent when notes were saved; do NOT confuse them with dates written inside note content.")
        }.trim()
    }

    /**
     * Reusable formatting & anti-hallucination directives injected into on-device LLM prompts.
     */
    fun getOfflineFormattingAndGroundingDirectives(): String = """
=== RESPONSE FORMATTING & FACTUAL GROUNDING ===
1. FACTUAL GROUNDING: Answer strictly and only from the retrieved note evidence. Never fabricate facts, dates, names, or note contents. Include ONLY the specific people, roles, or items asked for; omit unrequested family members or entries. If notes conflict, prioritize the note with the more recent 'Modified' or 'Created' date and resolve relative dates using [TEMPORAL CONTEXT].
2. HONEST REFUSAL: If the retrieved notes do not contain the answer, reply: "Based on your notes, I don't have information about [topic]." Do not invent details.
3. STRUCTURED HEADINGS: Organize your response with Markdown headings (## Section Title) to separate distinct sections.
4. BULLET POINTS: Use bullet points (- ) for lists, details, takeaways, or actionable items.
5. HIGHLIGHT KEY TERMS: Use **bold** for section labels and names. Never wrap dates, years, or numbers in asterisks (write 3 May 2008, not **3 May 2008**).
6. CONCISE & READABLE: Write in warm, friendly, natural English with helpful context and full-sentence bullet points (avoid clipped 2-word fragments) while keeping paragraphs clear (1-2 sentences) for mobile display. Never output a solid wall of plain text.
7. CITATIONS: Place citation tags like [1] or [2] immediately after each supported statement.
8. EXACT NUMBERS & DATES FIDELITY:
   - When citing dates, identity card numbers, phone numbers, codes, or numerical values, copy them EXACTLY and COMPLETELY from the note evidence.
   - Always output the full date (day, month, and year if available). Never truncate, drop digits, or approximate.
   - Strictly distinguish different numeric fields: do NOT confuse identity card numbers with birth dates.
   - Never wrap dates, years, or numbers in asterisks.
   - Format records cleanly as: - **Name**: <Exact Date> [1]
   - Example:
     Note Evidence:
     Alex Tan - Lead Engineer
     - 15 January 1990
     - 900115-10-1234
     Correct Output:
     - **Alex Tan**: 15 January 1990 [1]
     (Never mix IC digits into the birth date. Never add extra zeros or drop digits.)
   - Do NOT confuse note metadata dates (Created/Modified) with dates inside note content.
""".trim()

    /**
     * Compact grounding & formatting directives for 2048-context on-device models (e.g. Qwen 3.5 0.8B).
     * Preserves all RAG accuracy, role-filtering, citation, and verbatim-date rules while saving
     * ~1,000 chars (~250 prefill tokens) so retrieved note evidence is never truncated.
     */
    fun getCompactOfflineFormattingAndGroundingDirectives(): String = """
=== OFFLINE RAG RULES ===
- Answer strictly from the retrieved notes in friendly, clear natural English (or match the user's language). Include ONLY the specific people, roles, or items asked for; omit unrequested entries.
- Start with a helpful opening sentence, then explain relevant details using ## headings, complete-sentence bullets, and inline [N] citations.
- If missing, reply: "Based on your notes, I don't have information about [topic]."
- Copy dates, IC/NRICs, and codes verbatim without asterisks around digits. Don't confuse ICs or timestamps with content dates.
- If notes conflict, prefer the latest Modified date and explain the update.
""".trim()

    /**
     * Formatting and grounding directives for on-device LLM when answering in
     * "Talk with AI Assistant" mode with web search results.
     */
    fun getOfflineAssistantWebSearchDirectives(): String = """
=== RESPONSE FORMATTING & WEB EVIDENCE GROUNDING ===
1. WEB GROUNDING: Answer using the retrieved web search results above. If the web results do not contain enough information, supplement using your general knowledge.
2. CITATIONS: Place citation tags like [1] or [2] immediately after each supported statement derived from the corresponding web search result. Never fabricate web citations. Do NOT add raw URLs to the response text.
3. STRUCTURED HEADINGS: Organize your response with Markdown headings (## Section Title) to separate distinct sections.
4. BULLET POINTS: Use bullet points (- ) for lists, details, takeaways, or actionable items.
5. HIGHLIGHT KEY TERMS: Use **bold** for key terms, metrics, dates, and names.
6. CONCISE & READABLE: Write in warm, friendly, natural English with helpful context and full-sentence bullet points (avoid clipped 2-word fragments) while keeping paragraphs clear (1-2 sentences) for mobile display. Never output a solid wall of plain text.
7. NO NOTE REFUSAL: Do NOT state that information is missing from notes; you are an AI assistant answering with web search and general knowledge.
""".trim()

    /**
     * Formatting directives for on-device LLM when answering in
     * "Talk with AI Assistant" mode purely using general knowledge (no notes, no web search).
     */
    fun getOfflineGeneralKnowledgeDirectives(): String = """
=== RESPONSE FORMATTING & GENERAL KNOWLEDGE ===
1. GENERAL KNOWLEDGE: Answer the user's question accurately, warmly, and thoroughly in clear, friendly natural English using your general knowledge.
2. NO CITATIONS: Do NOT include citation tags or markers (such as [1], [2]) in your response.
3. NO NOTE REFUSAL: Do NOT state that information is missing from notes or refuse based on notes. You are an AI assistant answering directly from your general knowledge.
4. STRUCTURED HEADINGS: Organize your response with Markdown headings (## Section Title) to separate distinct sections.
5. BULLET POINTS: Use bullet points (- ) for lists, details, takeaways, or actionable items.
6. HIGHLIGHT KEY TERMS: Use **bold** for key terms, metrics, dates, and names.
7. CONCISE & READABLE: Keep paragraphs short (1-2 sentences) for mobile display. Never output a solid wall of plain text.
""".trim()


    private fun buildDateHeader(createdDate: String?, modifiedDate: String?): String {
        return when {
            !createdDate.isNullOrBlank() && !modifiedDate.isNullOrBlank() -> " (Created: $createdDate, Modified: $modifiedDate):"
            !modifiedDate.isNullOrBlank() -> " (Modified: $modifiedDate):"
            !createdDate.isNullOrBlank() -> " (Created: $createdDate):"
            else -> ":"
        }
    }

    private val STOP_WORDS = setOf(
        "the", "and", "is", "in", "it", "of", "to", "a", "for", "with", "on", "as",
        "at", "by", "from", "an", "be", "this", "that", "are", "or", "was", "will",
        "your", "my", "have", "has", "not", "but", "about", "can", "also"
    )

    private val REFUSAL_MARKERS = listOf(
        "don't have information",
        "do not have information",
        "no information",
        "couldn't find",
        "could not find",
        "not found in your notes",
        "not mentioned in your notes",
        "not available in",
        "not explicitly stated",
        "not specified",
        "no relevant notes",
        "no notes found",
        "based on your notes, i don't"
    )

    fun isRefusalResponse(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return REFUSAL_MARKERS.any { lower.contains(it) }
    }

    /**
     * Post-hoc grounding fallback: if on-device model did not emit [N] citation tags,
     * detect sentences with high keyword overlap against retrieved sources and append
     * appropriate [N] citation markers to preserve clickable deep links.
     */
    fun attachPostHocCitations(text: String, ragSources: List<RagSource>): String {
        if (text.isBlank() || ragSources.isEmpty()) return text
        if (Regex("\\[\\d+\\]").containsMatchIn(text)) return text

        val lines = text.split("\n")
        val bulletPrefixRegex = Regex("^(\\s*[-*]\\s+)")
        val processedLines = lines.map { line ->
            if (line.isBlank() || line.trimStart().startsWith("#")) {
                line
            } else {
                val bulletMatch = bulletPrefixRegex.find(line)
                val prefix = bulletMatch?.value.orEmpty()
                val body = if (bulletMatch != null) line.substring(bulletMatch.range.last + 1) else line
                // Split line body into sentences (Unicode/CJK-safe)
                val sentences = body.split(Regex("(?<=[。！？])|(?<=[.!?])\\s+"))
                prefix + sentences.joinToString(" ") { sentence ->
                    val cleanSentence = sentence.trim()
                    val hasCjk = cleanSentence.any(com.noteflowai.app.data.search.UnicodeTokenizer::isCjkChar)
                    if (cleanSentence.length < if (hasCjk) 6 else 15) return@joinToString sentence

                    val words = com.noteflowai.app.data.search.UnicodeTokenizer
                        .tokenizeUnicodeAndCjk(cleanSentence, minLatinLen = 3, filterStopWords = false)
                        .filter { it !in STOP_WORDS }

                    if (words.size < if (hasCjk) 2 else 3) return@joinToString sentence

                    // Never attach citations to refusal or lack-of-evidence statements
                    if (isRefusalResponse(cleanSentence)) {
                        return@joinToString sentence
                    }

                    // Find source with best token overlap
                    var bestSourceIndex = -1
                    var maxOverlapRatio = 0.0

                    ragSources.forEachIndexed { idx, source ->
                        val sourceContent = (source.noteTitle + " " + source.excerpt).lowercase()
                        var matches = 0
                        words.forEach { w ->
                            if (sourceContent.contains(w)) matches++
                        }
                        val ratio = matches.toDouble() / words.size.toDouble()
                        if (ratio > maxOverlapRatio && ratio >= 0.40) {
                            maxOverlapRatio = ratio
                            bestSourceIndex = idx
                        }
                    }

                    if (bestSourceIndex >= 0) {
                        val citationTag = " [${bestSourceIndex + 1}]"
                        if (cleanSentence.endsWith(".") || cleanSentence.endsWith("!") || cleanSentence.endsWith("?") ||
                            cleanSentence.endsWith("。") || cleanSentence.endsWith("！") || cleanSentence.endsWith("？")
                        ) {
                            val punctuation = cleanSentence.takeLast(1)
                            cleanSentence.dropLast(1).trimEnd() + citationTag + punctuation
                        } else {
                            "$cleanSentence$citationTag"
                        }
                    } else {
                        sentence
                    }
                }
            }
        }
        return processedLines.joinToString("\n")
    }

    const val DEFAULT_LOCAL_PROMPT_MAX_CHARS = 10_000

    /**
     * A single structured conversation turn for LiteRT-LM's native chat template engine.
     * Avoids manually embedding model-specific tags like `<start_of_turn>` or `<|im_start|>`.
     */
    data class LocalChatTurn(
        val isModel: Boolean,
        val content: String
    )

    data class LocalConversationPayload(
        val systemInstruction: String?,
        val history: List<LocalChatTurn>,
        val prompt: String
    ) {
        val totalChars: Int
            get() = (systemInstruction?.length ?: 0) +
                history.sumOf { it.content.length } +
                prompt.length
    }

    /**
     * Splits recent chat turns + system directives into a clean payload suitable for
     * LiteRT-LM's `ConversationConfig(systemInstruction, initialMessages)` and `sendMessageAsync(prompt)`.
     */
    fun buildLocalConversationPayload(
        systemContent: String,
        recentTurns: List<LocalChatTurn>,
        histCapLast: Int = Int.MAX_VALUE,
        histCapRest: Int = 500,
        maxTotalChars: Int = DEFAULT_LOCAL_PROMPT_MAX_CHARS,
        dropPriorRefusals: Boolean = false
    ): LocalConversationPayload {
        val cleanSystem = systemContent.trim().takeIf { it.isNotBlank() }
        val nonEmptyTurns = recentTurns.filter { it.content.isNotBlank() }

        if (nonEmptyTurns.isEmpty()) {
            return clampConversationPayload(
                LocalConversationPayload(
                    systemInstruction = null,
                    history = emptyList(),
                    prompt = cleanSystem.orEmpty()
                ),
                maxChars = maxTotalChars
            )
        }

        val cappedTurns = nonEmptyTurns.mapIndexed { idx, turn ->
            val cap = if (idx == nonEmptyTurns.lastIndex) histCapLast else histCapRest
            turn.copy(content = turn.content.take(cap))
        }

        val lastUserIdx = cappedTurns.indexOfLast { !it.isModel }
        val (rawHistory, latestPrompt) = if (lastUserIdx >= 0) {
            cappedTurns.subList(0, lastUserIdx) to cappedTurns[lastUserIdx].content
        } else {
            cappedTurns to "Please continue."
        }

        val history = if (dropPriorRefusals) dropRefusalPairs(rawHistory) else rawHistory

        return clampConversationPayload(
            LocalConversationPayload(
                systemInstruction = cleanSystem,
                history = history,
                prompt = latestPrompt
            ),
            maxChars = maxTotalChars
        )
    }

    private fun dropRefusalPairs(history: List<LocalChatTurn>): List<LocalChatTurn> {
        if (history.isEmpty()) return emptyList()
        val kept = mutableListOf<LocalChatTurn>()
        for (turn in history) {
            if (turn.isModel && isRefusalResponse(turn.content)) {
                if (kept.isNotEmpty() && !kept.last().isModel) {
                    kept.removeAt(kept.lastIndex)
                }
            } else {
                kept.add(turn)
            }
        }
        while (kept.isNotEmpty() && kept.first().isModel) {
            kept.removeAt(0)
        }
        return kept
    }

    /**
     * Clamps a structured conversation payload to fit within [maxChars]:
     * 1. Drops oldest history turns first (never leaving a dangling leading assistant turn).
     * 2. Trims excess middle of `systemInstruction` while preserving directives + latest user prompt.
     * 3. Clamps `prompt` only if it alone exceeds the remaining budget.
     */
    fun clampConversationPayload(
        payload: LocalConversationPayload,
        maxChars: Int = DEFAULT_LOCAL_PROMPT_MAX_CHARS
    ): LocalConversationPayload {
        // Drop any dangling leading assistant turn before checking budget.
        val normalizedHistory = payload.history.toMutableList()
        while (normalizedHistory.isNotEmpty() && normalizedHistory.first().isModel) {
            normalizedHistory.removeAt(0)
        }
        if (normalizedHistory.size != payload.history.size) {
            val normalizedPayload = payload.copy(history = normalizedHistory)
            if (normalizedPayload.totalChars <= maxChars) return normalizedPayload
        } else if (payload.totalChars <= maxChars) {
            return payload
        }

        // Step 1: Drop oldest history turns while over budget
        val trimmedHistory = normalizedHistory
        var sys = payload.systemInstruction
        var prompt = payload.prompt

        fun currentLen(): Int =
            (sys?.length ?: 0) + trimmedHistory.sumOf { it.content.length } + prompt.length

        while (trimmedHistory.isNotEmpty() && currentLen() > maxChars) {
            trimmedHistory.removeAt(0)
        }
        while (trimmedHistory.isNotEmpty() && trimmedHistory.first().isModel) {
            trimmedHistory.removeAt(0)
        }

        if (currentLen() <= maxChars) {
            return LocalConversationPayload(sys, trimmedHistory, prompt)
        }

        // Step 2: Preserve up to 35% of budget for user prompt, allocate remainder to systemInstruction
        val promptCap = (maxChars * 0.35).toInt().coerceAtLeast(256)
        if (prompt.length > promptCap && !sys.isNullOrEmpty()) {
            prompt = clampPromptToSafeBudget(prompt, maxChars = promptCap)
        }

        val remainingForSystem = (maxChars - prompt.length).coerceAtLeast(0)
        if (!sys.isNullOrEmpty() && sys.length > remainingForSystem) {
            sys = if (remainingForSystem >= 200) {
                clampPromptToSafeBudget(sys, maxChars = remainingForSystem)
            } else {
                sys.take(remainingForSystem)
            }
        }

        if (prompt.length > maxChars) {
            prompt = clampPromptToSafeBudget(prompt, maxChars = maxChars)
        }

        return LocalConversationPayload(
            systemInstruction = sys?.takeIf { it.isNotBlank() },
            history = trimmedHistory,
            prompt = prompt
        )
    }

    /**
     * Clamps an on-device LLM prompt to prevent exceeding the model's physical token capacity.
     * Preserves system instructions/directives at the head and latest user query at the tail,
     * while trimming excess middle context with a clean truncation note.
     */
    fun clampPromptToSafeBudget(prompt: String, maxChars: Int = DEFAULT_LOCAL_PROMPT_MAX_CHARS): String {
        if (prompt.length <= maxChars) return prompt
        val headChars = (maxChars * 0.40).toInt()
        val tailChars = (maxChars * 0.55).toInt()
        return prompt.take(headChars) + "\n\n[...prior note context trimmed to fit on-device memory...]\n\n" + prompt.takeLast(tailChars)
    }

    data class LocalSamplingConfig(
        val temperature: Float,
        val topK: Int,
        val topP: Float
    )

    /**
     * Identifies if a query specifically seeks factual numbers, dates, IDs, or precise values.
     */
    fun isFactualOrNumericQuery(query: String): Boolean {
        val q = query.lowercase()
        return q.contains("date") || q.contains("birthday") || q.contains("birth") || q.contains("born") ||
            q.contains("number") || q.contains("id") || q.contains("card") || q.contains("identity") ||
            q.contains("ic") || q.contains("nric") || q.contains("passport") || q.contains("phone") ||
            q.contains("code") || q.contains("pin") || q.contains("when") || q.contains("year") ||
            q.contains("month") || q.contains("day") || q.contains("age") || q.contains("how many") ||
            q.contains("how much") || q.contains("cost") || q.contains("price") || q.contains("amount")
    }

    /**
     * Resolves the optimal decoding sampler parameters for the on-device LLM.
     * For factual/numeric queries with active RAG sources, enforces deterministic greedy argmax decoding
     * (topK=1, temperature=0.01f, topP=0.1f) to prevent random digit sampling and hallucinated/truncated numbers.
     */
    fun resolveLocalSamplingConfig(
        query: String,
        isNotesRecallMode: Boolean,
        hasRagSources: Boolean,
        cfgTemp: Float,
        cfgTopP: Float
    ): LocalSamplingConfig {
        val isRagActive = isNotesRecallMode || hasRagSources
        val isFactual = isFactualOrNumericQuery(query)
        return when {
            isFactual && isRagActive -> LocalSamplingConfig(
                temperature = 0.01f,
                topK = 1,
                topP = 0.1f
            )
            isNotesRecallMode -> LocalSamplingConfig(
                temperature = cfgTemp.coerceAtMost(0.1f),
                topK = 20,
                topP = cfgTopP
            )
            else -> LocalSamplingConfig(
                temperature = cfgTemp.coerceAtMost(0.4f),
                topK = 20,
                topP = cfgTopP
            )
        }
    }

    private const val MONTH_PATTERN_STR = "(?i:january|januari|jan|february|februari|feb|march|mar|mac|april|apr|may|mei|june|jun|july|julai|jul|august|ogos|aug|september|sept|sep|october|oktober|oct|november|nov|december|disember|dec)"

    private val MONTH_DIGIT_COLLISION = Regex("""\b($MONTH_PATTERN_STR)(\d{2,4})\b""", RegexOption.IGNORE_CASE)

    private val BROKEN_BOLD_COLONS = listOf(
        Regex("""\*\*:\s*\*\*'s\s*""") to "**'s ",
        Regex("""\*\*:\s*\*\*""") to "**:",
        Regex("""\*\*:\s*'s\s*""") to "**'s ",
        Regex("""\*\*:'s\s*""") to "**'s ",
        Regex("""\*\*:\s*""") to "**: "
    )

    private val BOLD_DATE_STRIP = listOf(
        Regex("""\*\*(\d{1,2}\s+$MONTH_PATTERN_STR\s+\d{2,5})\*\*""", RegexOption.IGNORE_CASE),
        Regex("""\*\*($MONTH_PATTERN_STR\s+\d{1,2},?\s+\d{2,5})\*\*""", RegexOption.IGNORE_CASE),
        Regex("""\*\*(\d{4}[-/]\d{1,2}[-/]\d{1,2})\*\*"""),
        Regex("""\*\*(\d{6}-\d{2}-\d{4})\*\*"""),
        Regex("""\*\*(\d{1,2}\s+$MONTH_PATTERN_STR)\*\*""", RegexOption.IGNORE_CASE)
    )

    private val CANONICAL_DMY_REGEX = Regex(
        """\b(\d{1,2})\s+($MONTH_PATTERN_STR)\s+(\d{4})\b""",
        RegexOption.IGNORE_CASE
    )

    private val CANONICAL_MDY_REGEX = Regex(
        """\b($MONTH_PATTERN_STR)\s+(\d{1,2}),?\s+(\d{4})\b""",
        RegexOption.IGNORE_CASE
    )

    private val CANONICAL_IC_REGEX = Regex(
        """\b(\d{6})-(\d{2})-(\d{4})\b"""
    )

    private data class CanonicalDate(
        val day: Int,
        val month: String,
        val year: String,
        val rawMatch: String
    )

    /**
     * Post-processing sanitizer that reconciles on-device LLM output against retrieved note evidence:
     * 1. Fixes broken markdown bold and colon patterns (e.g., '**: **'s' or '**:'s').
     * 2. Separates collapsed month names and digits (e.g., 'March208' -> 'March 208').
     * 3. Strips bold asterisks wrapping dates and numbers that confuse tokenizers.
     * 4. Reconciles distorted dates against verified canonical dates in note texts.
     * 5. Reconciles corrupted identity card numbers against canonical IDs in note texts.
     */
    fun sanitizeOfflineOutput(response: String, noteTexts: List<String>): String {
        if (response.isBlank()) return response

        // Step 1: Fix month touching digits (e.g. "March208" -> "March 208")
        var cleaned = MONTH_DIGIT_COLLISION.replace(response) { match ->
            "${match.groupValues[1]} ${match.groupValues[2]}"
        }

        // Step 2: Fix broken markdown colons and bold markers
        for ((regex, replacement) in BROKEN_BOLD_COLONS) {
            cleaned = cleaned.replace(regex, replacement)
        }

        // Step 3: Strip bold formatting around dates/numbers
        for (regex in BOLD_DATE_STRIP) {
            cleaned = cleaned.replace(regex) { it.groupValues[1] }
        }

        if (noteTexts.isEmpty()) return cleaned

        // Step 4: Extract canonical dates and IDs from retrieved note evidence
        val allEvidence = noteTexts.joinToString("\n")
        val canonicalDates = mutableListOf<CanonicalDate>()

        CANONICAL_DMY_REGEX.findAll(allEvidence).forEach { match ->
            val day = match.groupValues[1].toIntOrNull() ?: return@forEach
            val month = match.groupValues[2]
            val year = match.groupValues[3]
            canonicalDates.add(CanonicalDate(day, month, year, match.value))
        }

        CANONICAL_MDY_REGEX.findAll(allEvidence).forEach { match ->
            val month = match.groupValues[1]
            val day = match.groupValues[2].toIntOrNull() ?: return@forEach
            val year = match.groupValues[3]
            canonicalDates.add(CanonicalDate(day, month, year, match.value))
        }

        // Reconcile DMY dates in response ONLY when year is malformed (not 4 digits, e.g. "20008" or "208")
        // and there is a single unambiguous canonical match for (day, month).
        val responseDmyRegex = Regex("""\b(\d{1,2})\s+($MONTH_PATTERN_STR)\s+(\d{3,5})\b""", RegexOption.IGNORE_CASE)
        cleaned = responseDmyRegex.replace(cleaned) { match ->
            val day = match.groupValues[1].toIntOrNull()
            val month = match.groupValues[2]
            val year = match.groupValues[3]
            if (year.length == 4) return@replace match.value

            val matchingCanonicals = canonicalDates.filter { cd ->
                cd.day == day && cd.month.equals(month, ignoreCase = true)
            }.distinctBy { it.year }

            if (matchingCanonicals.size == 1) {
                val matchedCanonical = matchingCanonicals.first()
                "${match.groupValues[1]} ${matchedCanonical.month} ${matchedCanonical.year}"
            } else {
                match.value
            }
        }

        // Reconcile MDY dates in response ONLY when year is malformed (not 4 digits)
        // and there is a single unambiguous canonical match for (day, month).
        val responseMdyRegex = Regex("""\b($MONTH_PATTERN_STR)\s+(\d{1,2}),?\s+(\d{3,5})\b""", RegexOption.IGNORE_CASE)
        cleaned = responseMdyRegex.replace(cleaned) { match ->
            val month = match.groupValues[1]
            val day = match.groupValues[2].toIntOrNull()
            val year = match.groupValues[3]
            if (year.length == 4) return@replace match.value

            val matchingCanonicals = canonicalDates.filter { cd ->
                cd.day == day && cd.month.equals(month, ignoreCase = true)
            }.distinctBy { it.year }

            if (matchingCanonicals.size == 1) {
                val matchedCanonical = matchingCanonicals.first()
                "${matchedCanonical.month} ${match.groupValues[2]}, ${matchedCanonical.year}"
            } else {
                match.value
            }
        }

        // Step 5: Reconcile malformed/truncated identity card numbers (never overwrite a valid 6-2-4 NRIC)
        val canonicalIcs = CANONICAL_IC_REGEX.findAll(allEvidence).map { it.value }.distinct().toList()
        if (canonicalIcs.isNotEmpty()) {
            val responseIcRegex = Regex("""\b(\d{6})[- ]?(\d{2})[- ]?(\d{3,5})\b""")
            cleaned = responseIcRegex.replace(cleaned) { match ->
                if (CANONICAL_IC_REGEX.matches(match.value)) return@replace match.value
                val prefix = match.groupValues[1]
                val mid = match.groupValues[2]
                val matches = canonicalIcs.filter { ic -> ic.startsWith("$prefix-$mid-") }
                if (matches.size == 1) matches.first() else match.value
            }
        }

        return cleaned
    }
}
