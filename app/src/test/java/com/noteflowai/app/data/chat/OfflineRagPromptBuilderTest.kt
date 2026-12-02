package com.noteflowai.app.data.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineRagPromptBuilderTest {

    @Test
    fun `buildSystemPrompt includes temporal context, evidence excerpts with dates, and rules`() {
        val temporal = "[TEMPORAL CONTEXT] Current Date: 2026-08-30"
        val excerpts = listOf(
            OfflineRagPromptBuilder.Excerpt(
                index = 1,
                title = "Budget 2026",
                text = "Approved budget is $10,000 for Q3 marketing.",
                createdDate = "Aug 20, 2026",
                modifiedDate = "Aug 25, 2026"
            ),
            OfflineRagPromptBuilder.Excerpt(
                index = 2,
                title = "Team Meeting",
                text = "Discussed Q3 launch timeline.",
                createdDate = "Aug 26, 2026"
            )
        )

        val prompt = OfflineRagPromptBuilder.buildSystemPrompt(
            basePrompt = "You are a concise assistant.",
            temporalContext = temporal,
            excerpts = excerpts
        )

        assertTrue(prompt.contains(temporal))
        assertTrue(prompt.contains("You are a concise assistant."))
        assertTrue(prompt.contains("=== RETRIEVED NOTE EVIDENCE ==="))
        assertTrue(prompt.contains("[1] \"Budget 2026\" (Created: Aug 20, 2026, Modified: Aug 25, 2026):"))
        assertTrue(prompt.contains("Approved budget is $10,000"))
        assertTrue(prompt.contains("[2] \"Team Meeting\" (Created: Aug 26, 2026):"))
        assertTrue(prompt.contains("=== STRICT OFFLINE RAG RULES ==="))
        assertTrue(prompt.contains("1. FACTUAL GROUNDING:"))
        assertTrue(prompt.contains("2. TEMPORAL RESOLUTION:"))
        assertTrue(prompt.contains("3. CONFLICT HANDLING:"))
        assertTrue(prompt.contains("4. CITATION SYNTAX:"))
        assertTrue(prompt.contains("5. HONEST REFUSAL:"))
        assertTrue(prompt.contains("6. RICH MARKDOWN FORMATTING:"))
        assertTrue(prompt.contains("Markdown headings (## Section Title)"))
        assertTrue(prompt.contains("Use bullet points (- )"))
        assertTrue(prompt.contains("7. EXACT NUMBERS & DATES FIDELITY:"))
    }

    @Test
    fun `buildSystemPrompt with empty excerpts indicates no relevant notes`() {
        val prompt = OfflineRagPromptBuilder.buildSystemPrompt(
            basePrompt = "",
            temporalContext = "[TEMPORAL CONTEXT] Today is 2026-08-30",
            excerpts = emptyList()
        )

        assertTrue(prompt.contains("No relevant note excerpts found for this query."))
        assertTrue(prompt.contains("HONEST REFUSAL"))
    }

    @Test
    fun `buildSystemPrompt includes 1-shot citation exemplar for offline models`() {
        val prompt = OfflineRagPromptBuilder.buildSystemPrompt("Base prompt")
        assertTrue(prompt.contains("Example: \"The project kick-off is on Friday [1] and requires 3 engineers [2].\""))
    }

    @Test
    fun `getOfflineFormattingAndGroundingDirectives contains headings, bullets, and refusal`() {
        val directives = OfflineRagPromptBuilder.getOfflineFormattingAndGroundingDirectives()
        assertTrue(directives.contains("1. FACTUAL GROUNDING:"))
        assertTrue(directives.contains("2. HONEST REFUSAL:"))
        assertTrue(directives.contains("3. STRUCTURED HEADINGS:"))
        assertTrue(directives.contains("4. BULLET POINTS:"))
        assertTrue(directives.contains("5. HIGHLIGHT KEY TERMS:"))
        assertTrue(directives.contains("6. CONCISE & READABLE:"))
        assertTrue(directives.contains("7. CITATIONS:"))
        assertTrue(directives.contains("8. EXACT NUMBERS & DATES FIDELITY:"))
    }

    @Test
    fun `getOfflineAssistantWebSearchDirectives contains web grounding and citations without note refusal`() {
        val directives = OfflineRagPromptBuilder.getOfflineAssistantWebSearchDirectives()
        assertTrue(directives.contains("1. WEB GROUNDING:"))
        assertTrue(directives.contains("2. CITATIONS:"))
        assertTrue(directives.contains("NO NOTE REFUSAL:"))
        assertFalse(directives.contains("Based on your notes, I don't have information"))
    }

    @Test
    fun `getOfflineGeneralKnowledgeDirectives instructs general knowledge without citations or note refusal`() {
        val directives = OfflineRagPromptBuilder.getOfflineGeneralKnowledgeDirectives()
        assertTrue(directives.contains("1. GENERAL KNOWLEDGE:"))
        assertTrue(directives.contains("2. NO CITATIONS:"))
        assertTrue(directives.contains("3. NO NOTE REFUSAL:"))
        assertFalse(directives.contains("Based on your notes, I don't have information"))
    }

    @Test
    fun `attachPostHocCitations appends citation to grounded sentence when missing`() {
        val sources = listOf(
            RagSource(
                noteFileName = "meeting.txt",
                noteTitle = "Project Kickoff",
                relevanceScore = 0.9f,
                excerpt = "The project kickoff is scheduled for Friday morning with three engineers assigned.",
                source = "test"
            )
        )
        val textWithoutCitations = "The project kickoff is scheduled for Friday morning."
        val result = OfflineRagPromptBuilder.attachPostHocCitations(textWithoutCitations, sources)

        assertTrue("Expected citation [1] to be attached, got: $result", result.contains("[1]"))
    }

    @Test
    fun `attachPostHocCitations does not modify text that already has bracket citations`() {
        val sources = listOf(
            RagSource(
                noteFileName = "meeting.txt",
                noteTitle = "Project Kickoff",
                relevanceScore = 0.9f,
                excerpt = "The project kickoff is scheduled for Friday morning.",
                source = "test"
            )
        )
        val textWithCitation = "The kickoff is on Friday [1]."
        val result = OfflineRagPromptBuilder.attachPostHocCitations(textWithCitation, sources)

        assertTrue(result == textWithCitation)
    }

    @Test
    fun `attachPostHocCitations attaches citations for web sources`() {
        val webSources = listOf(
            RagSource(
                noteFileName = "https://kotlinlang.org",
                noteTitle = "Kotlin Programming Language",
                relevanceScore = 0.95f,
                excerpt = "Kotlin is a modern concise and safe programming language.",
                source = "web"
            )
        )
        val textWithoutCitation = "Kotlin is a modern concise and safe programming language."
        val result = OfflineRagPromptBuilder.attachPostHocCitations(textWithoutCitation, webSources)
        assertTrue("Expected citation [1] to be attached to web source, got: $result", result.contains("[1]"))
    }

    @Test
    fun `ChatRecallMode parses correctly from string`() {
        assertEquals(ChatRecallMode.NOTES_ONLY, ChatRecallMode.fromString("NOTES_ONLY"))
        assertEquals(ChatRecallMode.REMOTE_API_ONLY, ChatRecallMode.fromString("REMOTE_API_ONLY"))
        assertEquals(ChatRecallMode.REMOTE_API_ONLY, ChatRecallMode.fromString("remote_api_only"))
        assertEquals(ChatRecallMode.NOTES_ONLY, ChatRecallMode.fromString(null))
        assertEquals(ChatRecallMode.NOTES_ONLY, ChatRecallMode.fromString("invalid"))
    }

    @Test
    fun `clampPromptToSafeBudget leaves short prompts unchanged`() {
        val shortPrompt = "Short prompt that fits easily within budget."
        val clamped = OfflineRagPromptBuilder.clampPromptToSafeBudget(shortPrompt, maxChars = 1000)
        assertEquals(shortPrompt, clamped)
    }

    @Test
    fun `clampPromptToSafeBudget truncates middle when exceeding budget`() {
        val head = "START_DIRECTIVE: System instruction here."
        val middle = "A".repeat(5000)
        val tail = "USER_QUERY: What are the main points in my note?"
        val longPrompt = "$head\n$middle\n$tail"

        val clamped = OfflineRagPromptBuilder.clampPromptToSafeBudget(longPrompt, maxChars = 500)
        assertTrue(clamped.length <= 550)
        assertTrue(clamped.startsWith("START_DIRECTIVE"))
        assertTrue(clamped.endsWith("in my note?"))
        assertTrue(clamped.contains("[...prior note context trimmed to fit on-device memory...]"))
    }

    @Test
    fun `resolveLocalSamplingConfig selects greedy argmax for numeric and date queries with active RAG`() {
        val birthdayConfig = OfflineRagPromptBuilder.resolveLocalSamplingConfig(
            query = "What is the birthday date of John?",
            isNotesRecallMode = true,
            hasRagSources = true,
            cfgTemp = 0.7f,
            cfgTopP = 0.9f
        )
        assertEquals(1, birthdayConfig.topK)
        assertEquals(0.01f, birthdayConfig.temperature)
        assertEquals(0.1f, birthdayConfig.topP)

        val idCardConfig = OfflineRagPromptBuilder.resolveLocalSamplingConfig(
            query = "what is his identity card number?",
            isNotesRecallMode = false,
            hasRagSources = true,
            cfgTemp = 0.7f,
            cfgTopP = 0.9f
        )
        assertEquals(1, idCardConfig.topK)
        assertEquals(0.01f, idCardConfig.temperature)
        assertEquals(0.1f, idCardConfig.topP)
    }

    @Test
    fun `resolveLocalSamplingConfig uses low temperature for general notes recall`() {
        val generalNotesConfig = OfflineRagPromptBuilder.resolveLocalSamplingConfig(
            query = "Summarize the project discussion",
            isNotesRecallMode = true,
            hasRagSources = false,
            cfgTemp = 0.7f,
            cfgTopP = 0.9f
        )
        assertEquals(20, generalNotesConfig.topK)
        assertEquals(0.1f, generalNotesConfig.temperature)
        assertEquals(0.9f, generalNotesConfig.topP)
    }

    @Test
    fun `resolveLocalSamplingConfig defaults to balanced sampling for general knowledge`() {
        val generalKnowledgeConfig = OfflineRagPromptBuilder.resolveLocalSamplingConfig(
            query = "Explain quantum computing",
            isNotesRecallMode = false,
            hasRagSources = false,
            cfgTemp = 0.7f,
            cfgTopP = 0.9f
        )
        assertEquals(20, generalKnowledgeConfig.topK)
        assertEquals(0.4f, generalKnowledgeConfig.temperature)
        assertEquals(0.9f, generalKnowledgeConfig.topP)
    }

    @Test
    fun `sanitizeOfflineOutput reconciles distorted dates and cleans broken markdown`() {
        val evidence = listOf(
            """
            # Birthday Date & Identity Card
            Mohd Noor Shaari - Father
            - 20 February 1956
            - 560220-08-5049

            Muhammad Hamizan Hakimi - First Son
            - 3 May 2008
            - 080503-14-1589

            Muhammad Hazmi Hakimi - Second Son
            - 24 Julai 2013
            - 130724-10-2201

            Muhammad Hamza Hakimi - Third Son
            - 8 March 2018
            - 180308-08-0483
            """.trimIndent()
        )

        val rawLlmResponse = """
        ## Son's Birthday
        Based on the retrieved notes, here are the birthdays for your sons:
        - **Muhammad Hamizan Hakimi**: **'s birthday is **3 May 20008** [2].
        - **Muhammad Hazmi Hakimi**:'s birthday is **24 Julai 2013** [2].
        - **Muhammad Hamza Hakimi**:'s birthday is **8 March208** [2].
        """.trimIndent()

        val sanitized = OfflineRagPromptBuilder.sanitizeOfflineOutput(rawLlmResponse, evidence)

        assertTrue("Hamizan birthday should be 3 May 2008", sanitized.contains("3 May 2008"))
        assertFalse("Hamizan distorted 20008 must not remain", sanitized.contains("20008"))

        assertTrue("Hazmi birthday should be 24 Julai 2013", sanitized.contains("24 Julai 2013"))

        assertTrue("Hamza birthday should be 8 March 2018", sanitized.contains("8 March 2018"))
        assertFalse("Hamza distorted 208 must not remain", sanitized.contains("March208"))
        assertFalse("Hamza distorted 208 must not remain", sanitized.contains("March 208"))

        assertFalse("Broken **: **'s must be cleaned", sanitized.contains("**: **'s"))
        assertFalse("Broken **:'s must be cleaned", sanitized.contains("**:'s"))
    }

    @Test
    fun `sanitizeOfflineOutput reconciles truncated or distorted identity card numbers`() {
        val evidence = listOf("Identity: Alice Tan\nIC: 920412-10-5678\nDOB: 12 April 1992")
        val rawLlm = "Alice Tan's IC number is **920412-10-567** and birthday is **12 April 19992**."

        val sanitized = OfflineRagPromptBuilder.sanitizeOfflineOutput(rawLlm, evidence)

        assertTrue(sanitized.contains("920412-10-5678"))
        assertTrue(sanitized.contains("12 April 1992"))
        assertFalse(sanitized.contains("19992"))
    }
}
