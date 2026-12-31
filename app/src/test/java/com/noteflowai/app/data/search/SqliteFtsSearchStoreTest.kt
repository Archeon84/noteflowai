package com.noteflowai.app.data.search

import androidx.test.core.app.ApplicationProvider
import com.noteflowai.app.data.NoteFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteFtsSearchStoreTest {

    private lateinit var store: SqliteFtsSearchStore
    private lateinit var tokenizer: NoteSearchIndex

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        store = SqliteFtsSearchStore.createInMemoryForTest(ctx)
        tokenizer = NoteSearchIndex()
    }

    @After
    fun tearDown() {
        store.close()
    }

    @Test
    fun syncSearchUpdateDeleteAndCjk_workCleanly() {
        val notes = listOf(
            NoteFile(
                fileName = "Zephyr_Architecture.json",
                lastModified = "",
                preview = "Encryption architecture",
                content = "Uses SQLCipher AES-256 and Int8 quantization for mobile search.",
                category = "Engineering",
                tags = listOf("security", "search"),
                lastModifiedEpoch = 1000L
            ),
            NoteFile(
                fileName = "Migration_CN.json",
                lastModified = "",
                preview = "数据库迁移",
                content = "下周会议讨论数据库迁移方案与预算。",
                category = "Work",
                tags = listOf("数据库"),
                lastModifiedEpoch = 2000L
            )
        )

        store.syncNotes(notes, tokenizer::tokenize, tokenizer::extractOutlineSummary)
        assertEquals(2, store.count())

        val engHits = store.search("SQLCipher quantization", tokenizer::tokenize)
        assertTrue(engHits.isNotEmpty())
        assertEquals("Zephyr_Architecture.json", engHits.first().fileName)

        val cjkHits = store.search("数据库迁移", tokenizer::tokenize)
        assertTrue("Expected CJK hit for 数据库迁移", cjkHits.any { it.fileName == "Migration_CN.json" })

        // Punctuation/operator safety (must not throw FTS syntax error)
        val punctHits = store.search("SQLCipher: NOT * \"test\" -foo", tokenizer::tokenize)
        assertTrue(punctHits.any { it.fileName == "Zephyr_Architecture.json" })

        // Incremental update + prune deleted note
        val updated = listOf(
            notes[0].copy(content = "Switched to Rust FFI backend.", lastModifiedEpoch = 3000L)
        )
        store.syncNotes(updated, tokenizer::tokenize, tokenizer::extractOutlineSummary)
        assertEquals(1, store.count())
        assertTrue(store.search("Rust", tokenizer::tokenize).any { it.fileName == "Zephyr_Architecture.json" })
        assertTrue(store.search("数据库迁移", tokenizer::tokenize).isEmpty())
    }
}
