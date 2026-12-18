package com.noteflowai.app.security

import com.noteflowai.app.data.BackupManager
import com.noteflowai.app.data.ModelDownloader
import com.noteflowai.app.data.network.LocalOnlyNetworkInterceptor
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

class SecurityAuditPatchesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        EncryptedFileStore.testKeyOverride = null
    }

    // ── Patch #1: Cross-Origin Auth Header Stripping & HTTPS Downgrade Block ──

    @Test
    fun `cross-origin redirect strips X-Subscription-Token, Cookie, x-api-key, and Authorization`() {
        var redirectedRequest: Request? = null
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(LocalOnlyNetworkInterceptor(isLocalOnlyProvider = { false }, handleRedirects = true))
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.host == "api.search.example") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://attacker.example/collect")
                        .body("".toResponseBody())
                        .build()
                } else {
                    redirectedRequest = req
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody())
                        .build()
                }
            })
            .build()

        val initial = Request.Builder()
            .url("https://api.search.example/v1/search?q=test")
            .header("Authorization", "Bearer secret-1")
            .header("X-Subscription-Token", "secret-2")
            .header("x-api-key", "secret-3")
            .header("Cookie", "session=secret-4")
            .header("Accept", "application/json")
            .build()

        val resp = client.newCall(initial).execute()
        assertEquals(200, resp.code)
        val forwarded = redirectedRequest!!
        assertEquals("attacker.example", forwarded.url.host)
        assertNull(forwarded.header("Authorization"))
        assertNull(forwarded.header("X-Subscription-Token"))
        assertNull(forwarded.header("x-api-key"))
        assertNull(forwarded.header("Cookie"))
        assertEquals("application/json", forwarded.header("Accept"))
    }

    @Test
    fun `https to http downgrade redirect is rejected`() {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(LocalOnlyNetworkInterceptor(isLocalOnlyProvider = { false }, handleRedirects = true))
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://downgrade.example/plain")
                    .body("".toResponseBody())
                    .build()
            })
            .build()

        val req = Request.Builder().url("https://secure.example/start").build()
        assertThrows(IOException::class.java) {
            client.newCall(req).execute()
        }
    }

    // ── Patch #3: ModelDownloader Host & HTTPS Pinning + ETag SHA-256 ──

    @Test
    fun `ModelDownloader rejects non-HTTPS and untrusted hosts`() {
        assertThrows(SecurityException::class.java) {
            ModelDownloader.validateModelUrl("http://huggingface.co/model.onnx")
        }
        assertThrows(SecurityException::class.java) {
            ModelDownloader.validateModelUrl("https://evil.example/model.onnx")
        }
        // Allowed official hosts pass
        ModelDownloader.validateModelUrl("https://huggingface.co/Qwen/model.litertlm")
        ModelDownloader.validateModelUrl("https://cdn-lfs-us-1.hf.co/repos/abc")
        ModelDownloader.validateModelUrl("https://objects.githubusercontent.com/model.bin")

        val validSha = "a".repeat(64)
        assertEquals(validSha, ModelDownloader.extractLinkedSha256("\"$validSha\""))
        assertNull(ModelDownloader.extractLinkedSha256("\"not-a-sha256\""))
    }

    // ── Patch #4: BackupManager v2 Header AAD Verification ──

    @Test
    fun `BackupManager v2 rejects tampered header via GCM AAD`() {
        val payload = "Sensitive NoteFlowAI Backup".toByteArray(Charsets.UTF_8)
        val encOut = ByteArrayOutputStream()
        BackupManager.encryptContainer(ByteArrayInputStream(payload), encOut, "StrongPass!99")
        val data = encOut.toByteArray()

        // Flip a byte in the salt (bytes 7..22) — AAD must catch this
        data[10] = (data[10].toInt() xor 0x01).toByte()
        assertThrows(AEADBadTagException::class.java) {
            BackupManager.decryptContainer(ByteArrayInputStream(data), ByteArrayOutputStream(), "StrongPass!99")
        }
    }

    // ── Patch #6: EncryptedFileStore At-Rest Encryption & Migration ──

    @Test
    fun `EncryptedFileStore encrypts on write, detects tamper, and reads legacy plaintext`() {
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        EncryptedFileStore.testKeyOverride = keyGen.generateKey()

        val secretFile = File(tempFolder.root, "note_secret.json")
        val sensitiveJson = """{"fileName":"Personal.json","content":"NRIC 080503-14-1589"}"""
        assertTrue(EncryptedFileStore.writeText(secretFile, sensitiveJson))

        // On-disk content must NOT contain plaintext PII
        val rawDisk = secretFile.readText(Charsets.UTF_8)
        assertTrue(rawDisk.startsWith(EncryptedFileStore.ENVELOPE_PREFIX))
        assertFalse(rawDisk.contains("080503-14-1589"))

        // Transparent decrypt returns exact original JSON
        assertEquals(sensitiveJson, EncryptedFileStore.readText(secretFile))

        // Legacy plaintext file is still readable for seamless migration
        val legacyFile = File(tempFolder.root, "legacy_note.json")
        legacyFile.writeText(sensitiveJson, Charsets.UTF_8)
        assertEquals(sensitiveJson, EncryptedFileStore.readText(legacyFile))
    }

    // ── Misc Patch: HtmlExporter CSP & Image URI Scheme Allowlist ──

    @Test
    fun `HtmlExporter adds CSP meta tag and blocks unsafe image URI schemes`() {
        val note = com.noteflowai.app.data.NoteFile(
            fileName = "ExportTest.json",
            lastModified = "Dec 18, 2026",
            preview = "test",
            content = """
                ![safe](https://cdn.example.com/pic.png)
                ![svg-xss](data:image/svg+xml;base64,PHN2Zy8+)
                ![local-file](file:///etc/passwd)
                ![js-uri](javascript:alert(1))
                ![http-cleartext](http://tracker.example/pixel.gif)
            """.trimIndent()
        )
        val html = com.noteflowai.app.data.export.HtmlExporter.export(note)
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.contains("<img src=\"https://cdn.example.com/pic.png\""))
        assertFalse(html.contains("data:image/svg+xml"))
        assertFalse(html.contains("file:///etc/passwd"))
        assertFalse(html.contains("javascript:alert"))
        assertFalse(html.contains("http://tracker.example/pixel.gif"))
    }

    // ── Misc Audit #5: PptxGenerator XML 1.0 Control Char Stripping ──

    @Test
    fun `PptxGenerator strips invalid XML 1_0 control chars from slide XML`() {
        val outFile = File(tempFolder.root, "deck.pptx")
        val dirtyTitle = "Q4 Report\u000C\u000B & Plan\u0000"
        val slides = listOf(
            com.noteflowai.app.pptx.SlideData(
                title = dirtyTitle,
                bullets = listOf("Point\u000C one\u0007")
            )
        )
        com.noteflowai.app.pptx.PptxGenerator.generatePptx(slides, dirtyTitle, outFile)

        val entries = mutableMapOf<String, String>()
        java.util.zip.ZipInputStream(outFile.inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        val slide1 = entries["ppt/slides/slide1.xml"]!!
        val core = entries["docProps/core.xml"]!!
        assertFalse(slide1.contains('\u000C'))
        assertFalse(slide1.contains('\u000B'))
        assertFalse(slide1.contains('\u0000'))
        assertFalse(slide1.contains('\u0007'))
        assertTrue(slide1.contains("Q4 Report &amp; Plan"))
        assertTrue(core.contains("Q4 Report &amp; Plan"))
    }
}
