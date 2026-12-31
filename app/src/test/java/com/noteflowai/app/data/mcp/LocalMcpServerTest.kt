package com.noteflowai.app.data.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket

class LocalMcpServerTest {

    private val token = "0123456789abcdef0123456789abcdef"
    private lateinit var server: LocalMcpServer
    private var port: Int = 0

    private val fakeBackend = object : McpToolBackend {
        override suspend fun searchNotes(query: String, limit: Int): JsonObject =
            JsonObject().apply {
                addProperty("query", query)
                addProperty("count", 1)
            }

        override suspend fun readNote(fileName: String): JsonObject =
            JsonObject().apply {
                addProperty("fileName", fileName)
                addProperty("content", "sample note")
            }

        override suspend fun listCommitments(filter: String, limit: Int): JsonObject =
            JsonObject().apply {
                addProperty("filter", filter)
                addProperty("count", 2)
            }

        override suspend fun listDecisions(limit: Int): JsonObject =
            JsonObject().apply { addProperty("count", 1) }

        override suspend fun listConflicts(limit: Int): JsonObject =
            JsonObject().apply { addProperty("count", 0) }

        override suspend fun getPreMeetingDossier(title: String?, attendees: List<String>): JsonObject =
            JsonObject().apply {
                addProperty("meetingTitle", title ?: "Next Meeting")
                addProperty("attendeeCount", attendees.size)
            }
    }

    @Before
    fun setUp() {
        server = LocalMcpServer(
            bindHost = "127.0.0.1",
            requestedPort = 0,
            authToken = token,
            backend = fakeBackend,
            allowLan = false
        )
        port = server.start()
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun rawHttp(
        method: String,
        path: String,
        host: String = "127.0.0.1:$port",
        auth: String? = null,
        origin: String? = null,
        body: String = ""
    ): Pair<Int, String> {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: $host\r\n")
                if (auth != null) append("Authorization: $auth\r\n")
                if (origin != null) append("Origin: $origin\r\n")
                if (bodyBytes.isNotEmpty()) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = sock.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val statusLine = reader.readLine() ?: return 0 to ""
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }
            val respBody = reader.readText()
            return statusCode to respBody
        }
    }

    @Test
    fun securityGuards_enforceBearerTokenHostAndOrigin() {
        assertEquals("127.0.0.1", LocalMcpServer.effectiveBindHost(allowLan = true, isLocalOnly = true))
        assertEquals("0.0.0.0", LocalMcpServer.effectiveBindHost(allowLan = true, isLocalOnly = false))
        assertEquals(LocalMcpServer.DEFAULT_PORT, LocalMcpServer.sanitizePort(27042))
        assertTrue(LocalMcpServer.isAuthorizedBearer("Bearer $token", token))
        assertFalse(LocalMcpServer.isAuthorizedBearer("Bearer wrong", token))

        val (healthCode, healthBody) = rawHttp("GET", "/health")
        assertEquals(200, healthCode)
        assertTrue(healthBody.contains("\"status\":\"ok\""))

        val (unauthCode, _) = rawHttp("POST", "/mcp", body = """{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals(401, unauthCode)

        val (badHostCode, _) = rawHttp("GET", "/health", host = "attacker.com")
        assertEquals(403, badHostCode)

        val (originCode, _) = rawHttp("POST", "/mcp", auth = "Bearer $token", origin = "https://evil.com", body = "{}")
        assertEquals(403, originCode)
    }

    @Test
    fun jsonRpc_initializeListAndCallReadOnlyTools() {
        val (initCode, initBody) = rawHttp(
            "POST", "/mcp",
            auth = "Bearer $token",
            body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""
        )
        assertEquals(200, initCode)
        val initJson = JsonParser.parseString(initBody).asJsonObject
        assertEquals("noteflowai-local-mcp", initJson.getAsJsonObject("result").getAsJsonObject("serverInfo").get("name").asString)

        val (listCode, listBody) = rawHttp(
            "POST", "/mcp",
            auth = "Bearer $token",
            body = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
        )
        assertEquals(200, listCode)
        val tools = JsonParser.parseString(listBody).asJsonObject
            .getAsJsonObject("result")
            .getAsJsonArray("tools")
        assertEquals(6, tools.size())
        tools.forEach { el ->
            assertTrue(el.asJsonObject.getAsJsonObject("annotations").get("readOnlyHint").asBoolean)
        }

        val (callCode, callBody) = rawHttp(
            "POST", "/mcp",
            auth = "Bearer $token",
            body = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_notes","arguments":{"query":"roadmap","limit":5}}}"""
        )
        assertEquals(200, callCode)
        val callResult = JsonParser.parseString(callBody).asJsonObject.getAsJsonObject("result")
        assertFalse(callResult.get("isError").asBoolean)
        val text = callResult.getAsJsonArray("content")[0].asJsonObject.get("text").asString
        assertTrue(text.contains("\"query\":\"roadmap\""))
    }
}
