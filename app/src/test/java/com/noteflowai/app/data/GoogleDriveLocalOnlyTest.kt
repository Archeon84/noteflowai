package com.noteflowai.app.data

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleDriveLocalOnlyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        NetworkModule.setLocalOnlyChecker { false }
    }

    @Test
    fun uploadBackup_isBlockedWhenLocalOnlyModeIsActive() = runTest {
        NetworkModule.setLocalOnlyChecker { true }
        val context = RuntimeEnvironment.getApplication()
        val driveManager = GoogleDriveManager(context)
        val dummyBackup = tempFolder.newFile("backup.zip").apply { writeText("test") }

        val result = driveManager.uploadBackup(dummyBackup)

        assertFalse(result.success)
        assertTrue(
            "Expected Local-Only block message, got: ${result.message}",
            result.message.contains("Local-Only Mode", ignoreCase = true)
        )
    }

    @Test
    fun downloadLatestBackup_isBlockedWhenLocalOnlyModeIsActive() = runTest {
        NetworkModule.setLocalOnlyChecker { true }
        val context = RuntimeEnvironment.getApplication()
        val driveManager = GoogleDriveManager(context)

        val result = driveManager.downloadLatestBackup()

        assertFalse(result.success)
        assertTrue(
            "Expected Local-Only block message, got: ${result.message}",
            result.message.contains("Local-Only Mode", ignoreCase = true)
        )
    }
}
