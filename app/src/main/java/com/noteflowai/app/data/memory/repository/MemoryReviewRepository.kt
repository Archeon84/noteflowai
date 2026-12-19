package com.noteflowai.app.data.memory.repository

import android.content.Context
import android.util.Log
import com.noteflowai.app.data.memory.dao.MemoryReviewItemDao
import com.noteflowai.app.data.memory.db.MemoryDatabase
import com.noteflowai.app.data.memory.model.CommitmentStatus
import com.noteflowai.app.data.memory.model.ConfirmationState
import com.noteflowai.app.data.memory.model.DecisionStatus
import com.noteflowai.app.data.memory.model.MemoryObjectStatus
import com.noteflowai.app.data.memory.model.MemoryReviewItem
import com.noteflowai.app.data.memory.model.ReviewItemStatus
import com.noteflowai.app.data.memory.model.ReviewItemType
import com.noteflowai.app.data.memory.model.SourceSegment
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MemoryReviewRepository(
    private val db: MemoryDatabase
) {
    constructor(context: Context) : this(MemoryDatabase.getInstance(context))

    private val dao: MemoryReviewItemDao = db.memoryReviewItemDao()

    suspend fun insert(item: MemoryReviewItem) = withContext(Dispatchers.IO) {
        dao.insert(item)
    }

    suspend fun getById(id: String): MemoryReviewItem? = withContext(Dispatchers.IO) {
        dao.getById(id)
    }

    suspend fun getPending(): List<MemoryReviewItem> = withContext(Dispatchers.IO) {
        dao.getPending()
    }

    suspend fun getPendingByType(type: ReviewItemType): List<MemoryReviewItem> = withContext(Dispatchers.IO) {
        dao.getPendingByType(type)
    }

    /**
     * UI-ready projection of a [MemoryReviewItem] paired with the actual
     * extracted commitment, decision, entity, question, or conflict it
     * refers to, plus the originating note excerpt.
     */
    data class ResolvedReviewItem(
        val item: MemoryReviewItem,
        val headline: String?,
        val detail: String? = null,
        val ownerText: String? = null,
        val dueAt: Long? = null,
        val eventDate: Long? = null,
        val confidence: Float? = null,
        val sourceNoteId: String? = null,
        val sourceExcerpt: String? = null,
        val isMissingTarget: Boolean = false
    )

    suspend fun getPendingWithDetails(): List<ResolvedReviewItem> = withContext(Dispatchers.IO) {
        resolveItems(dao.getPending())
    }

    /**
     * Resolve each review item to its referenced object and source segment
     * so review surfaces can show what the user is actually confirming.
     */
    suspend fun resolveItems(items: List<MemoryReviewItem>): List<ResolvedReviewItem> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()

        val commitments = mutableMapOf<String, com.noteflowai.app.data.memory.model.Commitment>()
        val decisions = mutableMapOf<String, com.noteflowai.app.data.memory.model.Decision>()
        val entities = mutableMapOf<String, com.noteflowai.app.data.memory.model.Entity>()
        val memoryObjects = mutableMapOf<String, com.noteflowai.app.data.memory.model.MemoryObject>()
        val conflicts = mutableMapOf<String, com.noteflowai.app.data.memory.model.Conflict>()
        val entityFirstSegmentId = mutableMapOf<String, String>()
        val segmentIds = mutableSetOf<String>()

        for (item in items) {
            when (item.type) {
                ReviewItemType.COMMITMENT -> {
                    db.commitmentDao().getById(item.referencedObjectId)?.let {
                        commitments[item.id] = it
                        if (it.sourceSegmentId.isNotBlank()) segmentIds.add(it.sourceSegmentId)
                    }
                }
                ReviewItemType.DECISION -> {
                    db.decisionDao().getById(item.referencedObjectId)?.let {
                        decisions[item.id] = it
                        if (it.sourceSegmentId.isNotBlank()) segmentIds.add(it.sourceSegmentId)
                    }
                }
                ReviewItemType.ENTITY -> {
                    db.entityDao().getById(item.referencedObjectId)?.let { entity ->
                        entities[item.id] = entity
                        db.entityMentionDao().getByEntityId(entity.id).firstOrNull()?.let { mention ->
                            entityFirstSegmentId[item.id] = mention.sourceSegmentId
                            segmentIds.add(mention.sourceSegmentId)
                        }
                    }
                }
                ReviewItemType.QUESTION -> {
                    db.memoryObjectDao().getById(item.referencedObjectId)?.let {
                        memoryObjects[item.id] = it
                        if (it.sourceSegmentId.isNotBlank()) segmentIds.add(it.sourceSegmentId)
                    }
                }
                ReviewItemType.CONFLICT -> {
                    db.conflictDao().getById(item.referencedObjectId)?.let { conflict ->
                        conflicts[item.id] = conflict
                        parseFirstSegmentId(conflict.sourceSegmentIds)?.let { segId ->
                            entityFirstSegmentId[item.id] = segId
                            segmentIds.add(segId)
                        }
                    }
                }
            }
        }

        val segmentsById: Map<String, SourceSegment> = if (segmentIds.isEmpty()) {
            emptyMap()
        } else {
            db.sourceSegmentDao().getByIds(segmentIds.toList()).associateBy { it.id }
        }

        items.map { item ->
            when (item.type) {
                ReviewItemType.COMMITMENT -> {
                    val commitment = commitments[item.id]
                    if (commitment == null) {
                        ResolvedReviewItem(item = item, headline = null, isMissingTarget = true)
                    } else {
                        val segment = segmentsById[commitment.sourceSegmentId]
                        ResolvedReviewItem(
                            item = item,
                            headline = commitment.action,
                            ownerText = commitment.ownerText,
                            dueAt = commitment.dueAt,
                            confidence = commitment.confidence,
                            sourceNoteId = segment?.sourceId,
                            sourceExcerpt = segment?.text
                        )
                    }
                }
                ReviewItemType.DECISION -> {
                    val decision = decisions[item.id]
                    if (decision == null) {
                        ResolvedReviewItem(item = item, headline = null, isMissingTarget = true)
                    } else {
                        val segment = segmentsById[decision.sourceSegmentId]
                        ResolvedReviewItem(
                            item = item,
                            headline = decision.statement,
                            detail = decision.reason,
                            eventDate = decision.decidedAt,
                            confidence = decision.confidence,
                            sourceNoteId = segment?.sourceId,
                            sourceExcerpt = segment?.text
                        )
                    }
                }
                ReviewItemType.ENTITY -> {
                    val entity = entities[item.id]
                    if (entity == null) {
                        ResolvedReviewItem(item = item, headline = null, isMissingTarget = true)
                    } else {
                        val segment = entityFirstSegmentId[item.id]?.let { segmentsById[it] }
                        ResolvedReviewItem(
                            item = item,
                            headline = entity.canonicalName,
                            detail = entity.type.name,
                            confidence = entity.confidence,
                            sourceNoteId = segment?.sourceId,
                            sourceExcerpt = segment?.text
                        )
                    }
                }
                ReviewItemType.QUESTION -> {
                    val memObj = memoryObjects[item.id]
                    if (memObj == null) {
                        ResolvedReviewItem(item = item, headline = null, isMissingTarget = true)
                    } else {
                        val segment = segmentsById[memObj.sourceSegmentId]
                        ResolvedReviewItem(
                            item = item,
                            headline = memObj.statement,
                            confidence = memObj.confidence,
                            sourceNoteId = segment?.sourceId ?: memObj.sourceId.takeIf { it.isNotBlank() },
                            sourceExcerpt = segment?.text
                        )
                    }
                }
                ReviewItemType.CONFLICT -> {
                    val conflict = conflicts[item.id]
                    if (conflict == null) {
                        ResolvedReviewItem(item = item, headline = null, isMissingTarget = true)
                    } else {
                        val segment = entityFirstSegmentId[item.id]?.let { segmentsById[it] }
                        ResolvedReviewItem(
                            item = item,
                            headline = conflict.conflictType,
                            detail = conflict.resolution,
                            confidence = conflict.confidence,
                            sourceNoteId = segment?.sourceId,
                            sourceExcerpt = segment?.text
                        )
                    }
                }
            }
        }
    }

    private fun parseFirstSegmentId(json: String): String? {
        return try {
            val array = org.json.JSONArray(json)
            if (array.length() > 0) array.getString(0) else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun pendingCount(): Int = withContext(Dispatchers.IO) {
        dao.pendingCount()
    }

    /**
     * Accept a review item and confirm the underlying object atomically.
     *
     * Runs in a single transaction: an exception after the review row is
     * written no longer leaves a half-confirmed state (ACCEPTED review over
     * an unconfirmed object). Exceptions propagate to the caller instead of
     * being swallowed — silent success with lost data was the old behavior.
     */
    suspend fun accept(itemId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val item = dao.getById(itemId) ?: return@withTransaction
            dao.update(item.copy(
                status = ReviewItemStatus.ACCEPTED,
                resolvedAt = System.currentTimeMillis()
            ))
            // Also confirm the underlying object
            when (item.type) {
                ReviewItemType.DECISION -> {
                    val decision = db.decisionDao().getById(item.referencedObjectId)
                    if (decision != null) {
                        db.decisionDao().update(decision.copy(
                            status = com.noteflowai.app.data.memory.model.DecisionStatus.CONFIRMED,
                            userConfirmed = true,
                            updatedAt = System.currentTimeMillis()
                        ))
                        val memObj = db.memoryObjectDao().getById(decision.memoryObjectId)
                        if (memObj != null) {
                            db.memoryObjectDao().update(memObj.copy(
                                status = com.noteflowai.app.data.memory.model.MemoryObjectStatus.CONFIRMED,
                                confirmedAt = System.currentTimeMillis()
                            ))
                        }
                    } else {
                        Log.w("MemoryReviewRepository", "Accept references missing decision: ${item.referencedObjectId}")
                    }
                }
                ReviewItemType.COMMITMENT -> {
                    val commitment = db.commitmentDao().getById(item.referencedObjectId)
                    if (commitment != null) {
                        db.commitmentDao().update(commitment.copy(
                            status = com.noteflowai.app.data.memory.model.CommitmentStatus.CONFIRMED,
                            userConfirmed = true,
                            updatedAt = System.currentTimeMillis()
                        ))
                        val memObj = db.memoryObjectDao().getById(commitment.memoryObjectId)
                        if (memObj != null) {
                            db.memoryObjectDao().update(memObj.copy(
                                status = com.noteflowai.app.data.memory.model.MemoryObjectStatus.CONFIRMED,
                                confirmedAt = System.currentTimeMillis()
                            ))
                        }
                    } else {
                        Log.w("MemoryReviewRepository", "Accept references missing commitment: ${item.referencedObjectId}")
                    }
                }
                ReviewItemType.ENTITY -> {
                    val entity = db.entityDao().getById(item.referencedObjectId)
                    if (entity != null) {
                        // Both columns: userConfirmed drives getUnconfirmed, while
                        // confirmation drives searchActive/getActiveByType. Setting
                        // only one splits the entity across the two query families.
                        db.entityDao().update(entity.copy(
                            confirmation = com.noteflowai.app.data.memory.model.ConfirmationState.CONFIRMED,
                            userConfirmed = true,
                            updatedAt = System.currentTimeMillis()
                        ))
                    } else {
                        Log.w("MemoryReviewRepository", "Accept references missing entity: ${item.referencedObjectId}")
                    }
                }
                ReviewItemType.QUESTION -> {
                    val memObj = db.memoryObjectDao().getById(item.referencedObjectId)
                    if (memObj != null) {
                        db.memoryObjectDao().update(memObj.copy(
                            status = MemoryObjectStatus.CONFIRMED,
                            confirmedAt = System.currentTimeMillis()
                        ))
                    } else {
                        Log.w("MemoryReviewRepository", "Accept references missing question: ${item.referencedObjectId}")
                    }
                }
                else -> { /* CONFLICT types don't have a status to update here */ }
            }
        }
    }

    suspend fun edit(itemId: String) = withContext(Dispatchers.IO) {
        val item = dao.getById(itemId) ?: return@withContext
        dao.update(item.copy(
            status = ReviewItemStatus.EDITED,
            resolvedAt = System.currentTimeMillis()
        ))
    }

    suspend fun ignore(itemId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val item = dao.getById(itemId) ?: return@withTransaction
            val now = System.currentTimeMillis()
            dao.update(item.copy(
                status = ReviewItemStatus.IGNORED,
                resolvedAt = now
            ))
            when (item.type) {
                ReviewItemType.COMMITMENT -> {
                    val commitment = db.commitmentDao().getById(item.referencedObjectId)
                    if (commitment != null && commitment.status == CommitmentStatus.DETECTED) {
                        db.commitmentDao().update(commitment.copy(
                            status = CommitmentStatus.CANCELLED,
                            updatedAt = now
                        ))
                        db.memoryObjectDao().getById(commitment.memoryObjectId)?.let { memObj ->
                            db.memoryObjectDao().update(memObj.copy(status = MemoryObjectStatus.CANCELLED))
                        }
                    }
                }
                ReviewItemType.DECISION -> {
                    val decision = db.decisionDao().getById(item.referencedObjectId)
                    if (decision != null && decision.status == DecisionStatus.DETECTED) {
                        db.memoryObjectDao().getById(decision.memoryObjectId)?.let { memObj ->
                            db.memoryObjectDao().update(memObj.copy(status = MemoryObjectStatus.CANCELLED))
                        }
                    }
                }
                ReviewItemType.QUESTION -> {
                    val memObj = db.memoryObjectDao().getById(item.referencedObjectId)
                    if (memObj != null && memObj.status == MemoryObjectStatus.DETECTED) {
                        db.memoryObjectDao().update(memObj.copy(status = MemoryObjectStatus.CANCELLED))
                    }
                }
                ReviewItemType.ENTITY -> {
                    val entity = db.entityDao().getById(item.referencedObjectId)
                    if (entity != null && entity.confirmation == ConfirmationState.SUGGESTED) {
                        db.entityDao().update(entity.copy(
                            confirmation = ConfirmationState.REJECTED,
                            userConfirmed = false,
                            updatedAt = now
                        ))
                    }
                }
                ReviewItemType.CONFLICT -> Unit
            }
        }
    }

    suspend fun deleteById(id: String) = withContext(Dispatchers.IO) {
        dao.deleteById(id)
    }
}
