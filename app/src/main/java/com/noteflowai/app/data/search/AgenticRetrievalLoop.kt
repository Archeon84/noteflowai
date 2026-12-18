package com.noteflowai.app.data.search

/**
 * Bounded Retrieve -> Grade -> Rewrite agentic loop for on-device hybrid RAG.
 *
 * Adapted from LangGraph's `retrieve -> grade_documents -> rewrite_query` pattern:
 * - Uses the fused / cross-encoder reranker top score as a fast, zero-LLM-cost
 *   document grader.
 * - When the first pass fails the grade (empty or top score below [minPassingScore]),
 *   rewrites the query via an optional compact LLM rewriter or [QueryReformulator]
 *   (which includes learned personal aliases) and re-retrieves up to [maxAttempts].
 * - Always returns the highest-scoring candidate list across attempts so a worse
 *   rewrite never degrades retrieval.
 */
class AgenticRetrievalLoop(
    private val queryReformulator: QueryReformulator,
    private val minPassingScore: Float = DEFAULT_MIN_PASSING_SCORE,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS
) {
    companion object {
        const val DEFAULT_MIN_PASSING_SCORE = 0.28f
        const val DEFAULT_MAX_ATTEMPTS = 2
    }

    data class LoopOutcome(
        val results: List<RetrievalResult>,
        val finalQuery: String,
        val rewrittenQuery: String?,
        val attempts: Int,
        val passedGrade: Boolean,
        val bestScore: Float
    )

    suspend fun execute(
        initialQuery: String,
        retrieveAndRank: suspend (query: String) -> List<RetrievalResult>,
        llmRewriter: (suspend (query: String, attempt: Int) -> String?)? = null
    ): LoopOutcome {
        val cleanInitial = initialQuery.trim()
        if (cleanInitial.isEmpty()) {
            return LoopOutcome(
                results = emptyList(),
                finalQuery = cleanInitial,
                rewrittenQuery = null,
                attempts = 0,
                passedGrade = false,
                bestScore = 0f
            )
        }

        var currentQuery = cleanInitial
        var rewritten: String? = null
        var bestResults: List<RetrievalResult> = emptyList()
        var bestScore = 0f
        var bestQuery = cleanInitial
        var attempts = 0
        val triedQueries = mutableSetOf(cleanInitial.lowercase())

        val cap = maxAttempts.coerceAtLeast(1)
        while (attempts < cap) {
            attempts++
            val candidateResults = retrieveAndRank(currentQuery)
            val topScore = candidateResults.maxOfOrNull { it.score } ?: 0f

            if (candidateResults.isNotEmpty() && (bestResults.isEmpty() || topScore > bestScore)) {
                bestResults = candidateResults
                bestScore = topScore
                bestQuery = currentQuery
            }

            // Document grading gate: pass if we have results clearing the floor
            if (candidateResults.isNotEmpty() && topScore >= minPassingScore) {
                return LoopOutcome(
                    results = bestResults,
                    finalQuery = bestQuery,
                    rewrittenQuery = rewritten,
                    attempts = attempts,
                    passedGrade = true,
                    bestScore = bestScore
                )
            }

            if (attempts >= cap) break

            // Query rewrite: prefer optional LLM rewriter, fall back to QueryReformulator + learned aliases
            val llmCandidate = runCatching { llmRewriter?.invoke(currentQuery, attempts) }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.lowercase() !in triedQueries }

            val nextQuery = llmCandidate ?: queryReformulator
                .reformulateIfNeeded(currentQuery, topScore, candidateResults.size)
                ?.reformulatedQuery
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.lowercase() !in triedQueries }
                ?: break

            triedQueries.add(nextQuery.lowercase())
            rewritten = nextQuery
            currentQuery = nextQuery
        }

        return LoopOutcome(
            results = bestResults,
            finalQuery = bestQuery,
            rewrittenQuery = rewritten,
            attempts = attempts,
            passedGrade = bestResults.isNotEmpty() && bestScore >= minPassingScore,
            bestScore = bestScore
        )
    }
}
