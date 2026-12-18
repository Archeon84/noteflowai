package com.noteflowai.app.data.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartSnippetExtractorTest {

    private val extractor = SmartSnippetExtractor()

    @Test
    fun `extract expands contiguous markdown list when match is inside a list`() {
        val markdownNote = """
            # Project Milestones
            Here is the overview of the project.

            ## Key Dates:
            - 2026-09-01: Architecture review
            - 2026-09-05: Database migration
            - 2026-09-10: Security audit
            - 2026-09-15: Beta testing
            - 2026-09-20: Production release

            Additional details follow below.
            We will discuss this in the next meeting.
        """.trimIndent()

        val tokens = listOf("migration", "dates")
        val snippet = extractor.extract(markdownNote, tokens)

        assertTrue(snippet.text.contains("## Key Dates:"))
        assertTrue(snippet.text.contains("- 2026-09-01: Architecture review"))
        assertTrue(snippet.text.contains("- 2026-09-05: Database migration"))
        assertTrue(snippet.text.contains("- 2026-09-10: Security audit"))
        assertTrue(snippet.text.contains("- 2026-09-15: Beta testing"))
        assertTrue(snippet.text.contains("- 2026-09-20: Production release"))
    }

    @Test
    fun `extract expands numbered list when match is inside a numbered list`() {
        val note = """
            Items to buy:
            1. Apples
            2. Bananas
            3. Milk
            4. Bread
            5. Eggs

            End of list.
        """.trimIndent()

        val tokens = listOf("milk")
        val snippet = extractor.extract(note, tokens)

        assertTrue(snippet.text.contains("1. Apples"))
        assertTrue(snippet.text.contains("2. Bananas"))
        assertTrue(snippet.text.contains("3. Milk"))
        assertTrue(snippet.text.contains("4. Bread"))
        assertTrue(snippet.text.contains("5. Eggs"))
    }

    @Test
    fun `extract uses larger ceiling for list or comprehensive queries`() {
        val longContent = (1..30).joinToString("\n") { "- Item $it: detail and description for task $it" }
        val note = "Action Items:\n$longContent"

        val queryTokens = listOf("list", "all", "items")
        val snippet = extractor.extract(note, queryTokens)

        assertTrue(snippet.text.length > 500)
        assertTrue(snippet.text.contains("Item 1:"))
        assertTrue(snippet.text.contains("Item 10:"))
    }

    @Test
    fun `extract handles blank text and empty tokens gracefully`() {
        val snippet1 = extractor.extract("", listOf("query"))
        assertEquals("", snippet1.text)
        assertFalse(snippet1.isPartial)

        val snippet2 = extractor.extract("Some note content", emptyList())
        assertEquals("Some note content", snippet2.text)
    }

    @Test
    fun `extract captures complete key-value record with birthday and identity card numbers`() {
        val note = """
            Personal Profile
            Name: John Doe
            Birthday: 15 August 1995
            Identity card: 950815-01-2345
            Address: 123 Main Street
        """.trimIndent()

        val tokens = listOf("birthday")
        val snippet = extractor.extract(note, tokens)

        assertTrue(snippet.text.contains("Birthday: 15 August 1995"))
        assertTrue(snippet.text.contains("Identity card: 950815-01-2345"))
        assertTrue(snippet.text.contains("Name: John Doe"))
    }

    @Test
    fun `extract matches DOB when query token is birthday via synonym expansion`() {
        val note = """
            Identity Document
            Name: Alice Tan
            DOB: 12/04/1992
            IC: 920412-10-5678
        """.trimIndent()

        val tokens = listOf("birthday", "date")
        val snippet = extractor.extract(note, tokens)

        assertTrue(snippet.text.contains("DOB: 12/04/1992"))
        assertTrue(snippet.text.contains("IC: 920412-10-5678"))
    }

    @Test
    fun `extract preserves dotted dates and abbreviations without fragmentation`() {
        val note = """
            Important Info.
            Birth date: 15. 08. 1990.
            ID No. 900815-14-5521.
        """.trimIndent()

        val tokens = listOf("birth", "date")
        val snippet = extractor.extract(note, tokens)

        assertTrue(snippet.text.contains("15. 08. 1990"))
        assertTrue(snippet.text.contains("ID No. 900815-14-5521"))
    }

    @Test
    fun `extract preserves multi-item records separated by blank lines without cutting entries`() {
        val note = """
            # Family Birthday
            Mohd Noor - Father
            - 20 February 1956
            - 560220-08-5049

            Hamizan - First Son
            - 3 May 2008
            - 080503-14-1589

            Hazmi - Second Son
            - 24 Julai 2013
            - 130724-10-2201

            Hamza - Third Son
            - 8 March 2018
            - 180308-08-0483
        """.trimIndent()

        val tokens = listOf("son", "birthday")
        val snippet = extractor.extract(note, tokens)

        assertTrue(snippet.text.contains("Hamizan - First Son"))
        assertTrue(snippet.text.contains("3 May 2008"))
        assertTrue(snippet.text.contains("Hazmi - Second Son"))
        assertTrue(snippet.text.contains("24 Julai 2013"))
        assertTrue(snippet.text.contains("Hamza - Third Son"))
        assertTrue(snippet.text.contains("8 March 2018"))
    }

    @Test
    fun `extract expands beyond single context sentence when budget allows`() {
        val transcript = """
            Audience: Is coffee allowed during intermittent fasting?
            Speaker: Let me explain carefully how fasting physiology works.
            During a strict fast, plain black coffee contains virtually zero calories and does not trigger an insulin response.
            However, adding milk, cream, or sugar breaks the fasting state immediately because of the caloric load.
            Always check whether your specific fasting rules permit non-caloric beverages.
            Unrelated closing announcements follow at the end of the hall event.
        """.trimIndent()

        val tokens = listOf("coffee", "fasting")
        val snippet = extractor.extract(transcript, tokens, maxSnippetLength = 750)

        assertTrue(snippet.text.contains("Audience: Is coffee allowed during intermittent fasting?"))
        assertTrue(snippet.text.contains("plain black coffee contains virtually zero calories"))
        assertTrue(snippet.text.contains("adding milk, cream, or sugar breaks the fasting state"))
    }
}
