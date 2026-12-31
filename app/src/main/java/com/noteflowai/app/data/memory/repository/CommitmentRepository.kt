package com.noteflowai.app.data.memory.repository

import android.content.Context
import com.noteflowai.app.data.memory.dao.CommitmentDao
import com.noteflowai.app.data.memory.dao.MemoryObjectDao
import com.noteflowai.app.data.memory.db.MemoryDatabase
import com.noteflowai.app.data.memory.model.Commitment
import com.noteflowai.app.data.memory.model.CommitmentStatus
import com.noteflowai.app.data.memory.model.MemoryObject
import com.noteflowai.app.data.memory.model.MemoryObjectStatus
import com.noteflowai.app.data.memory.model.MemoryType
import com.noteflowai.app.data.memory.model.ReviewItemStatus
import java.util.UUID
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CommitmentRepository(context: Context) {

    private val db: MemoryDatabase = MemoryDatabase.getInstance(context)
    private val commitmentDao: CommitmentDao = db.commitmentDao()
    private val memoryObjectDao: MemoryObjectDao = db.memoryObjectDao()

    /**
     * Create a Commitment and its parent MemoryObject atomically in a Room transaction.
     */
    suspend fun createCommitment(
        memoryObject: MemoryObject,
        commitment: Commitment
    ) = withContext(Dispatchers.IO) {
        db.withTransaction {
            memoryObjectDao.insert(memoryObject)
            commitmentDao.insert(commitment)
        }
    }

    suspend fun getById(id: String): Commitment? = withContext(Dispatchers.IO) {
        commitmentDao.getById(id)
    }

    suspend fun getActive(): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getActive()
    }

    suspend fun getDueSoon(withinMillis: Long): List<Commitment> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        commitmentDao.getDueSoon(deadline = now + withinMillis, now = now)
    }

    suspend fun getOverdue(): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getOverdue()
    }

    suspend fun getCompleted(): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getCompleted()
    }

    suspend fun getByStatus(status: CommitmentStatus): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getByStatus(status)
    }

    suspend fun getByOwner(ownerId: String): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getByOwner(ownerId)
    }

    suspend fun getByProject(projectId: String): List<Commitment> = withContext(Dispatchers.IO) {
        commitmentDao.getByProject(projectId)
    }

    suspend fun confirmCommitment(commitmentId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val commitment = commitmentDao.getById(commitmentId) ?: return@withTransaction
            commitmentDao.update(commitment.copy(
                status = CommitmentStatus.CONFIRMED,
                userConfirmed = true,
                updatedAt = now
            ))
            val memObj = memoryObjectDao.getById(commitment.memoryObjectId)
            if (memObj != null) {
                memoryObjectDao.update(memObj.copy(
                    status = MemoryObjectStatus.CONFIRMED,
                    confirmedAt = now
                ))
            }
            db.memoryReviewItemDao().resolvePendingByReferencedObject(
                commitmentId,
                ReviewItemStatus.ACCEPTED,
                now
            )
        }
    }

    suspend fun completeCommitment(commitmentId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val commitment = commitmentDao.getById(commitmentId) ?: return@withTransaction
            commitmentDao.update(commitment.copy(
                status = CommitmentStatus.COMPLETED,
                completedAt = now,
                updatedAt = now
            ))
            val memObj = memoryObjectDao.getById(commitment.memoryObjectId)
            if (memObj != null) {
                memoryObjectDao.update(memObj.copy(status = MemoryObjectStatus.COMPLETED))
            }
            db.memoryReviewItemDao().resolvePendingByReferencedObject(
                commitmentId,
                ReviewItemStatus.ACCEPTED,
                now
            )
        }
    }

    suspend fun cancelCommitment(commitmentId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val commitment = commitmentDao.getById(commitmentId) ?: return@withTransaction
            commitmentDao.update(commitment.copy(
                status = CommitmentStatus.CANCELLED,
                updatedAt = now
            ))
            val memObj = memoryObjectDao.getById(commitment.memoryObjectId)
            if (memObj != null) {
                memoryObjectDao.update(memObj.copy(status = MemoryObjectStatus.CANCELLED))
            }
            db.memoryReviewItemDao().resolvePendingByReferencedObject(
                commitmentId,
                ReviewItemStatus.IGNORED,
                now
            )
        }
    }

    companion object {
        private val SELF_OWNERS = setOf("me", "i", "myself", "self", "user")

        /** Returns true when a commitment is assigned to someone other than the user. */
        fun isWaitingOnOther(ownerText: String?): Boolean {
            val cleaned = ownerText?.trim()?.lowercase() ?: return false
            return cleaned.isNotEmpty() && cleaned !in SELF_OWNERS
        }
    }

    /** Create a manual user-authored commitment with its linked parent MemoryObject. */
    suspend fun createManualCommitment(
        action: String,
        ownerText: String? = null,
        dueAt: Long? = null
    ): Commitment = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val memId = "mem_manual_${UUID.randomUUID()}"
        val comId = "com_manual_${UUID.randomUUID()}"
        val cleanAction = action.trim()
        val cleanOwner = ownerText?.trim()?.takeIf { it.isNotEmpty() }
        val memObj = MemoryObject(
            id = memId,
            type = MemoryType.COMMITMENT,
            statement = cleanAction,
            normalizedStatement = cleanAction.lowercase(),
            status = MemoryObjectStatus.CONFIRMED,
            sourceSegmentId = "manual",
            sourceId = "manual",
            confidence = 1.0f,
            extractedAt = now,
            confirmedAt = now,
            dueAt = dueAt
        )
        val commitment = Commitment(
            id = comId,
            memoryObjectId = memId,
            action = cleanAction,
            ownerText = cleanOwner,
            dueAt = dueAt,
            status = CommitmentStatus.ACTIVE,
            sourceSegmentId = "manual",
            confidence = 1.0f,
            userConfirmed = true,
            createdAt = now,
            updatedAt = now
        )
        db.withTransaction {
            memoryObjectDao.insert(memObj)
            commitmentDao.insert(commitment)
        }
        commitment
    }

    suspend fun snoozeCommitment(commitmentId: String, newDueAt: Long) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val commitment = commitmentDao.getById(commitmentId) ?: return@withTransaction
            val nextStatus = if (commitment.status == CommitmentStatus.OVERDUE && newDueAt > now) {
                CommitmentStatus.ACTIVE
            } else {
                commitment.status
            }
            commitmentDao.update(commitment.copy(dueAt = newDueAt, status = nextStatus, updatedAt = now))
            val memObj = memoryObjectDao.getById(commitment.memoryObjectId)
            if (memObj != null) {
                memoryObjectDao.update(memObj.copy(dueAt = newDueAt))
            }
        }
    }

    suspend fun editCommitment(
        commitmentId: String,
        action: String,
        dueAt: Long?,
        ownerText: String? = null
    ) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val now = System.currentTimeMillis()
            val commitment = commitmentDao.getById(commitmentId) ?: return@withTransaction
            // Same confirmation semantics as DecisionRepository.editDecision: a
            // user-edited DETECTED row becomes CONFIRMED so getActive() returns it.
            val confirmed = commitment.status == CommitmentStatus.DETECTED
            val nextOwner = ownerText?.trim()?.takeIf { it.isNotEmpty() } ?: commitment.ownerText
            val cleanAction = action.trim()
            commitmentDao.update(commitment.copy(
                action = cleanAction,
                ownerText = nextOwner,
                dueAt = dueAt,
                status = if (confirmed) CommitmentStatus.CONFIRMED else commitment.status,
                userConfirmed = true,
                updatedAt = now
            ))
            val memObj = memoryObjectDao.getById(commitment.memoryObjectId)
            if (memObj != null) {
                memoryObjectDao.update(
                    memObj.copy(
                        statement = cleanAction,
                        normalizedStatement = cleanAction.lowercase(),
                        dueAt = dueAt,
                        status = if (confirmed) MemoryObjectStatus.CONFIRMED else memObj.status,
                        confirmedAt = if (confirmed) now else memObj.confirmedAt
                    )
                )
            }
        }
    }

    suspend fun getSourceSegments(ids: List<String>): Map<String, com.noteflowai.app.data.memory.model.SourceSegment> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) emptyMap()
        else db.sourceSegmentDao().getByIds(ids).associateBy { it.id }
    }
}
