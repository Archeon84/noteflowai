package com.noteflowai.app.data.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConversationQueryBuilderTest {

    private val index = NoteSearchIndex()
    private val builder = ConversationQueryBuilder(index)

    @Test
    fun `topic switch drops prior conversation keywords even with what about and dummy it`() {
        val history = listOf(
            ConversationQueryBuilder.ChatTurn("user", "tell me what is adhd and autism?"),
            ConversationQueryBuilder.ChatTurn(
                "assistant",
                "Both autism and ADHD are neurodevelopmental conditions affecting attention."
            ),
            ConversationQueryBuilder.ChatTurn("user", "what are the differences?"),
            ConversationQueryBuilder.ChatTurn(
                "assistant",
                "ADHD affects attention shifting while autism features sustained focus."
            ),
            ConversationQueryBuilder.ChatTurn("user", "what about smoking? does it harmful?")
        )

        val lexicalQuery = builder.buildQuery(history)
        val embeddingQuery = builder.buildEmbeddingQuery(history)

        assertTrue("Expected smoking in query: $lexicalQuery", lexicalQuery.contains("smoking"))
        assertTrue("Expected harmful in query: $lexicalQuery", lexicalQuery.contains("harmful"))
        assertFalse("Unexpected adhd pollution in query: $lexicalQuery", lexicalQuery.contains("adhd"))
        assertFalse("Unexpected autism pollution in query: $lexicalQuery", lexicalQuery.contains("autism"))
        assertFalse("Unexpected adhd pollution in embedding query: $embeddingQuery", embeddingQuery.contains("adhd"))
    }

    @Test
    fun `generic follow-up preserves prior conversation subject`() {
        val history = listOf(
            ConversationQueryBuilder.ChatTurn("user", "tell me what is adhd and autism?"),
            ConversationQueryBuilder.ChatTurn("assistant", "Both autism and ADHD are neurodevelopmental conditions."),
            ConversationQueryBuilder.ChatTurn("user", "what are the differences?")
        )

        val lexicalQuery = builder.buildQuery(history)

        assertTrue("Expected adhd carried into follow-up: $lexicalQuery", lexicalQuery.contains("adhd"))
        assertTrue("Expected autism carried into follow-up: $lexicalQuery", lexicalQuery.contains("autism"))
    }

    @Test
    fun `personal pronoun follow-up keeps prior subject`() {
        val history = listOf(
            ConversationQueryBuilder.ChatTurn("user", "Who is Nadia Farhana?"),
            ConversationQueryBuilder.ChatTurn("assistant", "Nadia Farhana is your wife."),
            ConversationQueryBuilder.ChatTurn("user", "when is her birthday?")
        )

        val lexicalQuery = builder.buildQuery(history)

        assertTrue("Expected birthday in query: $lexicalQuery", lexicalQuery.contains("birthday"))
        assertTrue("Expected prior subject nadia in query: $lexicalQuery", lexicalQuery.contains("nadia"))
    }

    @Test
    fun `prior refusal turn keywords are excluded from follow-up queries`() {
        val history = listOf(
            ConversationQueryBuilder.ChatTurn("user", "what about smoking?"),
            ConversationQueryBuilder.ChatTurn(
                "assistant",
                "Based on your notes, I don't have information about smoking asthma."
            ),
            ConversationQueryBuilder.ChatTurn("user", "tell me more")
        )

        val lexicalQuery = builder.buildQuery(history)

        assertFalse("Refusal response tokens should not pollute query: $lexicalQuery", lexicalQuery.contains("asthma"))
    }
}
