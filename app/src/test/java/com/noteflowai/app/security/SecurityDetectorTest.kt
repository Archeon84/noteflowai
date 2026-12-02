package com.noteflowai.app.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityDetectorTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun testVirtualSpaceDetector_doesNotFlagCleanEnvironment() {
        // Standard clean Robolectric environment should not trigger virtual space detection
        val isVirtual = SecurityDetector.isVirtualSpaceDetected(context)
        assertFalse("Clean test environment should not be detected as virtual space", isVirtual)
    }

    @Test
    fun testGetCertificateFingerprints_returnsList() {
        val certs = AppSignatureVerifier.getCertificateFingerprints(context)
        assertNotNull(certs)
    }

    @Test
    fun testEnforceIntegrityOrExit_doesNotCrashInTestEnvironment() {
        // In Robolectric test environment, this must safely return without calling exitProcess
        AppSignatureVerifier.enforceIntegrityOrExit(context)
    }

    @Test
    fun testIsCompromised_returnsFalseInTestEnvironment() {
        val compromised = SecurityDetector.isCompromised(context)
        assertFalse(compromised)
    }
}
