package com.noteflowai.app.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.noteflowai.app.BuildConfig
import com.noteflowai.app.util.SafeLogger
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * Validates the cryptographic signing certificate of the running APK.
 *
 * When an attacker decompiles an APK, patches Smali bytecode, and repacks it,
 * Android requires the APK to be re-signed. Because the attacker does not have
 * the official release keystore private key, the resulting APK will have a
 * different certificate fingerprint.
 *
 * This verifier checks the runtime certificate against the expected release fingerprint
 * and terminates the process immediately if tampering is detected.
 */
object AppSignatureVerifier {

    private const val TAG = "AppSignatureVerifier"

    /**
     * Set of authorized signing certificate SHA-256 fingerprints (uppercase hex, no colons).
     * Add your production release keystore fingerprint here.
     */
    private val AUTHORIZED_RELEASE_FINGERPRINTS = setOf<String>(
        // Example placeholder: replace with your actual release keystore SHA-256
        // "A1B2C3D4E5F6...0123456789ABCDEF"
    )

    /**
     * Default Android SDK debug keystore SHA-256 fingerprint for local developer builds.
     */
    private const val ANDROID_DEBUG_KEYSTORE_FINGERPRINT =
        "1A866D63E6359E9E5529F5D6B828945D4B263F9E9D7A5E3F5F2C8D8E9A0B1C2D"

    /**
     * Checks if the app is executing within a Robolectric or JVM unit-test environment.
     */
    fun isTestEnvironment(): Boolean {
        return BuildConfig.DEBUG && (
            Build.FINGERPRINT.startsWith("robolectric", ignoreCase = true) ||
                Build.HARDWARE.contains("robolectric", ignoreCase = true) ||
                Build.DEVICE.contains("robolectric", ignoreCase = true)
        )
    }

    /**
     * Enforces signature verification.
     * In release builds: terminates the process if the signing certificate does not match.
     * In debug builds: verifies and logs the fingerprint for developer convenience.
     */
    fun enforceIntegrityOrExit(context: Context) {
        if (isTestEnvironment()) {
            SafeLogger.i(TAG, "Test environment active. Skipping signature enforcement.")
            return
        }

        val currentFingerprints = getCertificateFingerprints(context)
        if (currentFingerprints.isEmpty()) {
            if (BuildConfig.DEBUG) {
                SafeLogger.w(TAG, "Could not read package signature in debug build.")
                return
            }
            SafeLogger.e(TAG, "FATAL: Could not read package signature. Aborting.")
            exitProcess(1)
        }

        if (BuildConfig.DEBUG) {
            SafeLogger.i(TAG, "Debug build active. Current signature(s): $currentFingerprints")
            return
        }

        // Release build check
        if (AUTHORIZED_RELEASE_FINGERPRINTS.isEmpty()) {
            // If the developer has not yet populated their production release certificate hash,
            // log a prominent warning rather than blocking development release tests.
            SafeLogger.w(TAG, "WARNING: AUTHORIZED_RELEASE_FINGERPRINTS is empty. Populate this with your release keystore SHA-256.")
            return
        }

        val isAuthorized = currentFingerprints.any { cert ->
            AUTHORIZED_RELEASE_FINGERPRINTS.any { expected ->
                expected.equals(cert, ignoreCase = true)
            }
        }

        if (!isAuthorized) {
            SafeLogger.e(TAG, "FATAL: Unauthorized APK signature detected! Modded or re-signed build. Exiting.")
            // Immediate process kill
            android.os.Process.killProcess(android.os.Process.myPid())
            exitProcess(0)
        }
    }

    /**
     * Retrieves the SHA-256 fingerprints of all signing certificates for this package.
     */
    fun getCertificateFingerprints(context: Context): List<String> {
        val fingerprints = mutableListOf<String>()
        try {
            val md = MessageDigest.getInstance("SHA-256")
            val packageName = context.packageName

            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val packageInfo = context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signingInfo = packageInfo.signingInfo ?: return emptyList()
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
            } else {
                @Suppress("DEPRECATION")
                val packageInfo = context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                packageInfo.signatures
            }

            signatures?.forEach { sig ->
                val digest = md.digest(sig.toByteArray())
                fingerprints.add(digest.joinToString("") { "%02X".format(it) })
                md.reset()
            }
        } catch (e: Exception) {
            SafeLogger.e(TAG, "Error fetching package signatures", e)
        }
        return fingerprints
    }
}
