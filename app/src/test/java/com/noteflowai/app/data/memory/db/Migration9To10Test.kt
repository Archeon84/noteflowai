package com.noteflowai.app.data.memory.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration9To10Test {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        MemoryDatabase::class.java,
        emptyList(),
        SupportSQLiteOpenHelper.Factory { config ->
            val delegate = FrameworkSQLiteOpenHelperFactory().create(config)
            val resolvedPath = config.name?.let { config.context.getDatabasePath(it).absolutePath }
            if (resolvedPath == null) delegate else object : SupportSQLiteOpenHelper by delegate {
                override val databaseName: String = resolvedPath
            }
        }
    )

    @Test
    fun migration9To10_addsVectorEmbeddingsTableAndPreservesData() {
        val dbName = "migration_9_10_test.db"
        helper.createDatabase(dbName, 9).apply {
            execSQL(
                """
                INSERT INTO source_segments
                    (id, sourceId, sourceType, text, normalizedText, createdAt, updatedAt, isOriginalContent)
                VALUES ('seg_v9', 'note_v9.json', 'NOTE', 'existing memory', 'existing memory', 1000, 1000, 1)
                """.trimIndent()
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(
            dbName,
            10,
            true,
            MemoryDatabase.MIGRATION_9_10
        )

        db.query("SELECT id, text FROM source_segments WHERE id = 'seg_v9'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("seg_v9", c.getString(0))
            assertEquals("existing memory", c.getString(1))
        }

        val blob = byteArrayOf(1, -2, 3, 127)
        db.execSQL(
            """
            INSERT INTO vector_embeddings
                (id, ownerType, ownerId, sourceId, chunkIndex, lastModifiedEpoch, fingerprint, dimensions, scale, norm, quantizedVector)
            VALUES ('NOTE:note_v9.json:-1', 'NOTE', 'note_v9.json', 'note_v9.json', -1, 1000, 'fp_test', 4, 0.01, 1.0, ?)
            """.trimIndent(),
            arrayOf(blob)
        )

        db.query("SELECT dimensions, quantizedVector FROM vector_embeddings WHERE id = 'NOTE:note_v9.json:-1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(4, c.getInt(0))
            assertTrue(c.getBlob(1).contentEquals(blob))
        }

        db.close()
    }
}
