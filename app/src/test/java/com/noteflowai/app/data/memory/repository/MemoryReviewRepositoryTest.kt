package com.noteflowai.app.data.memory.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.data.memory.db.MemoryDatabase
import com.noteflowai.app.data.memory.model.Commitment
import com.noteflowai.app.data.memory.model.CommitmentStatus
import com.noteflowai.app.data.memory.model.Decision
import com.noteflowai.app.data.memory.model.DecisionStatus
import com.noteflowai.app.data.memory.model.MemoryObject
import com.noteflowai.app.data.memory.model.MemoryObjectStatus
import com.noteflowai.app.data.memory.model.MemoryReviewItem
import com.noteflowai.app.data.memory.model.MemoryType
import com.noteflowai.app.data.memory.model.ReviewItemStatus
import com.noteflowai.app.data.memory.model.ReviewItemType
import com.noteflowai.app.data.memory.model.SourceSegment
import com.noteflowai.app.data.memory.model.SourceType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemoryReviewRepositoryTest {

    private lateinit var context: Context
    private lateinit var db: MemoryDatabase
    private lateinit var reviewRepository: MemoryReviewRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        reviewRepository = MemoryReviewRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `getPendingWithDetails resolves commitment action owner due date and source note`() = runTest {
        val segment = SourceSegment(
            id = "seg_1",
            sourceId = "2026-12-19_meeting.md",
            sourceType = SourceType.NOTE,
            text = "I will send the Q4 budget slides to Alex by Friday.",
            normalizedText = "i will send the q4 budget slides to alex by friday."
        )
        val memObj = MemoryObject(
            id = "mem_1",
            type = MemoryType.COMMITMENT,
            statement = "Send the Q4 budget slides to Alex",
            normalizedStatement = "send the q4 budget slides to alex",
            status = MemoryObjectStatus.DETECTED,
            sourceSegmentId = segment.id,
            sourceId = segment.sourceId
        )
        val dueAt = 1798000000000L
        val commitment = Commitment(
            id = "com_1",
            memoryObjectId = memObj.id,
            action = "Send the Q4 budget slides to Alex",
            ownerText = "Me",
            dueAt = dueAt,
            status = CommitmentStatus.DETECTED,
            sourceSegmentId = segment.id,
            confidence = 0.88f
        )
        val reviewItem = MemoryReviewItem(
            id = "rev_1",
            type = ReviewItemType.COMMITMENT,
            referencedObjectId = commitment.id,
            reason = "AI detected a possible commitment. Please confirm."
        )

        db.sourceSegmentDao().insert(segment)
        db.memoryObjectDao().insert(memObj)
        db.commitmentDao().insert(commitment)
        db.memoryReviewItemDao().insert(reviewItem)

        val resolved = reviewRepository.getPendingWithDetails()

        assertEquals(1, resolved.size)
        val item = resolved.first()
        assertFalse(item.isMissingTarget)
        assertEquals("Send the Q4 budget slides to Alex", item.headline)
        assertEquals("Me", item.ownerText)
        assertEquals(dueAt, item.dueAt)
        assertEquals("2026-12-19_meeting.md", item.sourceNoteId)
        assertEquals("I will send the Q4 budget slides to Alex by Friday.", item.sourceExcerpt)
    }

    @Test
    fun `getPendingWithDetails resolves decision statement reason and handles missing target`() = runTest {
        val segment = SourceSegment(
            id = "seg_dec",
            sourceId = "2026-12-19_arch.md",
            sourceType = SourceType.NOTE,
            text = "We decided to keep all embeddings on-device.",
            normalizedText = "we decided to keep all embeddings on-device."
        )
        val memObj = MemoryObject(
            id = "mem_dec",
            type = MemoryType.DECISION,
            statement = "Keep all embeddings on-device",
            normalizedStatement = "keep all embeddings on-device",
            status = MemoryObjectStatus.DETECTED,
            sourceSegmentId = segment.id,
            sourceId = segment.sourceId
        )
        val decision = Decision(
            id = "dec_1",
            memoryObjectId = memObj.id,
            statement = "Keep all embeddings on-device",
            reason = "Better privacy",
            status = DecisionStatus.DETECTED,
            sourceSegmentId = segment.id
        )
        db.sourceSegmentDao().insert(segment)
        db.memoryObjectDao().insert(memObj)
        db.decisionDao().insert(decision)
        db.memoryReviewItemDao().insert(
            MemoryReviewItem(
                id = "rev_dec",
                type = ReviewItemType.DECISION,
                referencedObjectId = decision.id,
                reason = "AI detected a possible decision. Please confirm."
            )
        )
        db.memoryReviewItemDao().insert(
            MemoryReviewItem(
                id = "rev_orphan",
                type = ReviewItemType.COMMITMENT,
                referencedObjectId = "com_missing",
                reason = "AI detected a possible commitment. Please confirm."
            )
        )

        val resolved = reviewRepository.getPendingWithDetails()
        val byId = resolved.associateBy { it.item.id }

        assertEquals("Keep all embeddings on-device", byId["rev_dec"]?.headline)
        assertEquals("Better privacy", byId["rev_dec"]?.detail)
        assertEquals("2026-12-19_arch.md", byId["rev_dec"]?.sourceNoteId)
        assertTrue(byId["rev_orphan"]?.isMissingTarget == true)
    }

    @Test
    fun `ignore cancels detected commitment and resolves review item`() = runTest {
        val segment = SourceSegment(
            id = "seg_ign",
            sourceId = "note.md",
            sourceType = SourceType.NOTE,
            text = "Maybe call Sam",
            normalizedText = "maybe call sam"
        )
        val memObj = MemoryObject(
            id = "mem_ign",
            type = MemoryType.COMMITMENT,
            statement = "Call Sam",
            normalizedStatement = "call sam",
            status = MemoryObjectStatus.DETECTED,
            sourceSegmentId = segment.id,
            sourceId = segment.sourceId
        )
        val commitment = Commitment(
            id = "com_ign",
            memoryObjectId = memObj.id,
            action = "Call Sam",
            status = CommitmentStatus.DETECTED,
            sourceSegmentId = segment.id
        )
        db.sourceSegmentDao().insert(segment)
        db.memoryObjectDao().insert(memObj)
        db.commitmentDao().insert(commitment)
        db.memoryReviewItemDao().insert(
            MemoryReviewItem(
                id = "rev_ign",
                type = ReviewItemType.COMMITMENT,
                referencedObjectId = commitment.id,
                reason = "AI detected a possible commitment. Please confirm."
            )
        )

        reviewRepository.ignore("rev_ign")

        assertEquals(ReviewItemStatus.IGNORED, db.memoryReviewItemDao().getById("rev_ign")?.status)
        assertEquals(CommitmentStatus.CANCELLED, db.commitmentDao().getById("com_ign")?.status)
        assertEquals(MemoryObjectStatus.CANCELLED, db.memoryObjectDao().getById("mem_ign")?.status)
    }
}
