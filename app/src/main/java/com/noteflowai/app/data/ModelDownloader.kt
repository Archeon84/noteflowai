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
    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val TRUSTED_MODEL_DOMAINS = setOf(
        "huggingface.co",
        "hf.co",
        "github.com",
        "githubusercontent.com",
        "storage.googleapis.com"
    )

    internal fun validateModelUrl(urlString: String) {
        val parsed = URL(urlString)
        val scheme = parsed.protocol.lowercase()
        val host = parsed.host.lowercase()
        if (scheme != "https") {
            throw SecurityException("Refusing non-HTTPS model download URL: $scheme://$host")
        }
        val trusted = TRUSTED_MODEL_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
        if (!trusted) {
            throw SecurityException("Refusing model download from untrusted host: $host")
        }
    }

    internal fun extractLinkedSha256(etagHeader: String?): String? {
        if (etagHeader.isNullOrBlank()) return null
        val cleaned = etagHeader.trim().removePrefix("W/").trim('"')
        return cleaned.takeIf { SHA256_HEX_REGEX.matches(it) }?.lowercase()
    }

    /**
     * Downloads [url] to [destFile] via a staged `.part` file.
     * Enforces HTTPS + trusted model host allowlist, verifies `Content-Length`,
     * and verifies SHA-256 against [expectedSha256] (or HuggingFace `X-Linked-Etag`
     * LFS SHA-256 when available) before atomically promoting the staged file.
     */
    fun download(
        url: String,
        destFile: File,
        expectedSha256: String? = null,
        onProgress: (Long) -> Unit = {}
    ) {
        // Local-Only Mode blocks model downloads (throws before any traffic).
        com.noteflowai.app.data.NetworkModule.requireNetworkAllowed(url)
        validateModelUrl(url)

        val headInfo = fetchHeadMetadata(url)
        val expected = headInfo.contentLength
        val effectiveSha256 = expectedSha256?.trim()?.takeIf { it.isNotEmpty() } ?: headInfo.linkedSha256
        var lastError: Exception? = null
        val stagingFile = File(destFile.parentFile, "${destFile.name}.part")

        for (attempt in 1..MAX_ATTEMPTS) {
            stagingFile.delete()
            try {
                streamDownload(url, stagingFile, expected, onProgress)
                if (expected > 0 && stagingFile.length() != expected) {
                    throw Exception("Size mismatch for ${destFile.name}: ${stagingFile.length()}/$expected bytes")
                }

                if (!effectiveSha256.isNullOrBlank()) {
                    val actualHash = computeSha256(stagingFile)
                    if (!actualHash.equals(effectiveSha256, ignoreCase = true)) {
                        throw SecurityException("SHA-256 mismatch for ${destFile.name}: expected $effectiveSha256, got $actualHash")
                    }
                }

                destFile.parentFile?.mkdirs()
                val promoted = stagingFile.renameTo(destFile) || try {
                    java.nio.file.Files.move(
                        stagingFile.toPath(),
                        destFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                } catch (_: Throwable) {
                    false
                }
                if (!promoted) {
                    throw java.io.IOException("Failed to promote verified model file to ${destFile.name}")
                }

                runCatching { Log.i(TAG, "Downloaded & verified ${destFile.name}: ${destFile.length()} bytes (sha256=${effectiveSha256 != null})") }
                return
            } catch (e: Exception) {
                lastError = e
                runCatching { Log.w(TAG, "Attempt $attempt/$MAX_ATTEMPTS failed for ${destFile.name}: ${e.message}") }
            } finally {
                if (stagingFile.exists()) stagingFile.delete()
            }
        }
        throw lastError ?: Exception("Failed to download ${destFile.name}")
    }

    private data class HeadMetadata(val contentLength: Long, val linkedSha256: String?)

    private fun fetchHeadMetadata(urlString: String): HeadMetadata {
        return try {
            val conn = NetworkModule.openCheckedConnection(
                urlString = urlString,
                method = "HEAD",
                connectTimeoutMs = 15000,
                readTimeoutMs = 15000
            )
            val code = conn.responseCode
            val len = if (code == HttpURLConnection.HTTP_OK && conn.contentLengthLong > 0) conn.contentLengthLong else 0L
            val sha = extractLinkedSha256(conn.getHeaderField("X-Linked-Etag") ?: conn.getHeaderField("ETag"))
            conn.disconnect()
            HeadMetadata(len, sha)
        } catch (e: com.noteflowai.app.data.network.LocalOnlyBlockedException) {
            throw e
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "fetchHeadMetadata failed for $urlString: ${e.message}") }
            HeadMetadata(0L, null)
        }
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
