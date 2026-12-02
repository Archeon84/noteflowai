package com.noteflowai.app.data

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Resilient model-file downloader shared by NLLB, Whisper and Qwen3 downloads.
 *
 * Guarantees:
 *  - Follows HuggingFace CDN redirects (incl. the XET bridge URLs).
 *  - Verifies the number of bytes written against the server-reported Content-Length.
 *  - Verifies cryptographic SHA-256 hash when provided (preventing tampered/corrupt models).
 *  - Retries on truncation / connection drop (the failure mode that produced
 *    silently-corrupt models in the past).
 *  - Uses an infinite read timeout so large (1GB+) transfers over a slow CDN are
 *    never killed by an idle socket timeout mid-stream.
 */
object ModelDownloader {

    private const val TAG = "ModelDownloader"
    private const val BUFFER_SIZE = 65536
    private const val MAX_ATTEMPTS = 3

    /**
     * Downloads [url] to [destFile].
     * @param expectedSha256 optional expected SHA-256 hex digest to verify downloaded file integrity.
     * @param onProgress called with bytes downloaded so far (may briefly exceed
     *        [expectedSize] if the server under-reports; callers should clamp).
     * @throws Exception if the file cannot be fetched at the expected size or hash mismatch after retries.
     */
    fun download(
        url: String,
        destFile: File,
        expectedSha256: String? = null,
        onProgress: (Long) -> Unit = {}
    ) {
        // Local-Only Mode blocks model downloads (throws before any traffic).
        com.noteflowai.app.data.NetworkModule.requireNetworkAllowed(url)
        val expected = getContentLength(url)
        var lastError: Exception? = null

        for (attempt in 1..MAX_ATTEMPTS) {
            destFile.delete()
            try {
                streamDownload(url, destFile, expected, onProgress)
                if (expected > 0 && destFile.length() != expected) {
                    throw Exception("Size mismatch for ${destFile.name}: ${destFile.length()}/$expected bytes")
                }

                if (!expectedSha256.isNullOrBlank()) {
                    val actualHash = computeSha256(destFile)
                    if (!actualHash.equals(expectedSha256.trim(), ignoreCase = true)) {
                        throw SecurityException("SHA-256 mismatch for ${destFile.name}: expected $expectedSha256, got $actualHash")
                    }
                }

                Log.i(TAG, "Downloaded & verified ${destFile.name}: ${destFile.length()} bytes")
                return
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Attempt $attempt/$MAX_ATTEMPTS failed for ${destFile.name}: ${e.message}")
            }
            destFile.delete()
        }
        throw lastError ?: Exception("Failed to download ${destFile.name}")
    }

    /**
     * Computes the SHA-256 hex digest of [file].
     */
    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                md.update(buffer, 0, bytesRead)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** HEAD request to read the server-reported Content-Length (0 if unknown). */
    fun getContentLength(urlString: String): Long {
        return try {
            val conn = NetworkModule.openCheckedConnection(
                urlString = urlString,
                method = "HEAD",
                connectTimeoutMs = 15000,
                readTimeoutMs = 15000
            )
            val code = conn.responseCode
            val len = conn.contentLengthLong
            conn.disconnect()
            if (code == HttpURLConnection.HTTP_OK && len > 0) len else 0L
        } catch (e: com.noteflowai.app.data.network.LocalOnlyBlockedException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getContentLength failed for $urlString: ${e.message}")
            0L
        }
    }

    private fun streamDownload(
        urlString: String,
        destFile: File,
        expected: Long,
        onProgress: (Long) -> Unit
    ) {
        val conn = NetworkModule.openCheckedConnection(
            urlString = urlString,
            method = "GET",
            connectTimeoutMs = 30000,
            // No idle timeout: large models over a slow CDN can stall for minutes.
            readTimeoutMs = 0
        )

        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect()
            throw Exception("HTTP $code downloading $urlString")
        }

        val input = conn.inputStream
        val output = FileOutputStream(destFile)
        val buffer = ByteArray(BUFFER_SIZE)
        var read: Int
        var total = 0L

        try {
            while (input.read(buffer).also { read = it } != -1) {
                output.write(buffer, 0, read)
                total += read
                onProgress(total)
            }
            output.flush()
        } finally {
            try { output.close() } catch (_: Exception) {}
            try { input.close() } catch (_: Exception) {}
            conn.disconnect()
        }

        if (expected > 0 && total != expected) {
            throw Exception("Incomplete download for ${destFile.name}: $total/$expected bytes")
        }
    }
}
