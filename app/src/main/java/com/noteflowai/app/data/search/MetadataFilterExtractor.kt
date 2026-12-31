package com.noteflowai.app.data.search

import com.noteflowai.app.data.memory.model.SourceSegment
import com.noteflowai.app.data.memory.model.SourceType
import com.noteflowai.app.data.memory.repository.EntityRepository
import com.noteflowai.app.data.memory.timeline.TimelineRepository

/**
 * Hard pre-fusion metadata prune (guide §Phase 5, Filter & Eval Gate). Pure,
 * deterministic, and unit-tested in isolation. Operates on candidate
 * [SourceSegment]s before any score normalization or fusion:
 *
 *  1. date range — chunk with a known interval outside [dateFrom, dateTo] is
 *     dropped; unknown-time chunks are kept (conservative, scoped only to plain
 *     temporal queries);
 *  2. source type — chunk whose sourceType is not in the query's sourceTypes is
 *     dropped;
 *  3. rejected entity — ANY single REJECTED mention or REJECTED entity on a
 *     segment drops the WHOLE chunk (full-chunk rejection, no partial weighting);
 *  4. required timeline — when plan.requiresTimeline, a chunk survives only if
 *     its source note has a timeline row with a decidable anchor (startMs != null).
 */
class MetadataFilterExtractor {

    companion object {
        // 2000-01-01T00:00:00Z — distinguishes Unix epoch timestamps from relative media playback offsets (0..N ms).
        private const val MIN_EPOCH_MS = 946_684_800_000L
    }

    /**
     * Filter set carried out of extraction, exposed for eval/telemetry.
     */
    data class RetrievalFilters(
        val dateFrom: Long? = null,
        val dateTo: Long? = null,
        val sourceTypes: List<SourceType> = emptyList(),
        val entityNames: List<String> = emptyList(),
        val requireTimeline: Boolean = false,
        val rejectedSegmentIds: Set<String> = emptySet()
    )

    /**
     * Prune [candidates] against [plan]. Returns the survivors plus per-stage
     * counts in a [RetrievalTrace]. Batches repo lookups once per call (no N+1).
     */
    suspend fun prune(
        plan: QueryPlan,
        candidates: List<SourceSegment>,
        entityRepository: EntityRepository,
        timelineRepository: TimelineRepository
    ): Pair<List<SourceSegment>, RetrievalTrace> {
        if (candidates.isEmpty()) return Pair(emptyList(), RetrievalTrace(candidatesGenerated = 0))

        var prunedByDate = 0
        var prunedBySourceType = 0
        var prunedByRejectedEntity = 0
        var prunedByTimeline = 0

        // Rejected-segment set: segments whose mentions touch a REJECTED entity or
        // are themselves REJECTED. One batch for the whole candidate set.
        // Fail-open on repo errors: an unfiltered list beats an empty one,
        // and a throw here used to collapse the whole outcome to silent empty.
        val rejectedSegmentIds = try {
            buildRejectedSegmentSet(candidates, entityRepository)
        } catch (e: Exception) {
            android.util.Log.w("MetadataFilterExtractor", "Rejected-set lookup failed, skipping: ${e.message}")
            emptySet()
        }

        // Load timeline entries once when either requiresTimeline or date-range filtering is active
        // (date-range fallback uses epoch TimelineEntry anchors for notes and relative-offset media).
        val needsDateFilter = plan.dateFrom != null || plan.dateTo != null
        val timelineEntries = if (plan.requiresTimeline || needsDateFilter) {
            try {
                timelineRepository.getAll()
            } catch (e: Exception) {
                android.util.Log.w("MetadataFilterExtractor", "Timeline lookup failed, skipping: ${e.message}")
                emptyList()
            }
        } else {
            emptyList()
        }
        val timelineFlags: Map<String, Boolean> = if (plan.requiresTimeline) {
            timelineEntries
                .groupBy { it.sourceNoteId }
                .mapValues { (_, rows) -> rows.any { it.startMs != null } }
        } else {
            emptyMap()
        }
        val timelineBySegment = if (needsDateFilter) {
            timelineEntries
                .filter { it.startMs != null && it.startMs >= MIN_EPOCH_MS }
                .groupBy { it.sourceSegmentId }
        } else {
            emptyMap()
        }
        val timelineByNote = if (needsDateFilter) {
            timelineEntries
                .filter { it.startMs != null && it.startMs >= MIN_EPOCH_MS }
                .groupBy { it.sourceNoteId }
        } else {
            emptyMap()
        }

        val kept = mutableListOf<SourceSegment>()
        for (candidate in candidates) {
            if (candidate.id in rejectedSegmentIds) { prunedByRejectedEntity++; continue }

            if (plan.sourceTypes.isNotEmpty() && candidate.sourceType !in plan.sourceTypes) {
                prunedBySourceType++; continue
            }

            if (plan.requiresTimeline) {
                val anchored = timelineFlags[candidate.sourceId] ?: false
                if (!anchored) { prunedByTimeline++; continue }
            }

            if (needsDateFilter) {
                val start = candidate.startMs
                val end = candidate.endMs ?: start
                if (start != null && start >= MIN_EPOCH_MS && end != null) {
                    if (outsideRange(start, end, plan.dateFrom, plan.dateTo)) {
                        prunedByDate++; continue
                    }
                } else {
                    // Relative playback offset (AUDIO/YOUTUBE) or null (NOTE/PDF/DOCX):
                    // only filter if an epoch-millisecond TimelineEntry anchor exists.
                    val anchors = timelineBySegment[candidate.id].orEmpty()
                        .ifEmpty { timelineByNote[candidate.sourceId].orEmpty() }
                    if (anchors.isNotEmpty() && anchors.all { a ->
                            val aStart = a.startMs!!
                            val aEnd = a.endMs ?: aStart
                            outsideRange(aStart, aEnd, plan.dateFrom, plan.dateTo)
                        }
                    ) {
                        prunedByDate++; continue
                    }
                }
            }

            kept.add(candidate)
        }

        val trace = RetrievalTrace(
            candidatesGenerated = candidates.size,
            prunedByDate = prunedByDate,
            prunedBySourceType = prunedBySourceType,
            prunedByRejectedEntity = prunedByRejectedEntity,
            prunedByTimeline = prunedByTimeline,
            survivedPrune = kept.size
        )
        return Pair(kept, trace)
    }

    /**
     * Segments that must be dropped whole-chunk because they carry a REJECTED
     * mention or a mention of a REJECTED entity. Does it in exactly two batched
     * repository lookups over the whole candidate set (no per-segment N+1): the
     * "all" mention rows vs the active subset (the entities-join excludes REJECTED
     * entities and REJECTED mentions). A segment whose counts differ is rejected.
     */
    private suspend fun buildRejectedSegmentSet(
        candidates: List<SourceSegment>,
        entityRepository: EntityRepository
    ): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val segmentIds = candidates.map { it.id }
        val all = entityRepository.getMentionsBySegmentIds(segmentIds)
            .groupBy { it.sourceSegmentId }
        val active = entityRepository.getActiveMentionsBySegmentIds(segmentIds)
            .groupBy { it.sourceSegmentId }
        val rejected = mutableSetOf<String>()
        for (segmentId in segmentIds) {
            if ((all[segmentId]?.size ?: 0) != (active[segmentId]?.size ?: 0)) {
                rejected.add(segmentId)
            }
        }
        return rejected
    }

    private fun outsideRange(startMs: Long, endMs: Long, from: Long?, to: Long?): Boolean {
        val lo = from ?: Long.MIN_VALUE
        val hi = to ?: Long.MAX_VALUE
        // Fully outside [lo, hi]: end < lo or start > hi.
        return endMs < lo || startMs > hi
    }
}