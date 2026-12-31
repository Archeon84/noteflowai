package com.noteflowai.app.data.mcp

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Locale

/**
 * Strictly read-only backend invoked by [LocalMcpServer] JSON-RPC `tools/call` handlers.
 * Injected as an interface so HTTP/auth/security logic is unit-testable on pure JVM.
 */
interface McpToolBackend {
    suspend fun searchNotes(query: String, limit: Int): JsonObject
    suspend fun readNote(fileName: String): JsonObject
    suspend fun listCommitments(filter: String, limit: Int): JsonObject
    suspend fun listDecisions(limit: Int): JsonObject
    suspend fun listConflicts(limit: Int): JsonObject
    suspend fun getPreMeetingDossier(title: String?, attendees: List<String>): JsonObject
}

/**
 * Zero-dependency authenticated HTTP/1.1 + JSON-RPC 2.0 Model Context Protocol (MCP) server.
 *
 * Security invariants:
 * - Constant-time Bearer token validation (`MessageDigest.isEqual`) on every `/mcp` call.
 * - DNS rebinding protection: validates HTTP `Host` header against loopback (+ active LAN IPs only if LAN enabled).
 * - Rejects browser `Origin` headers with `403 Forbidden` (no CORS wildcards).
 * - Strictly read-only tools (`annotations.readOnlyHint = true`).
 * - Local-Only Mode ALWAYS forces bind host to `127.0.0.1` (USB `adb forward` still works).
 * - Request body capped at 256 KB, `soTimeout = 15s`, max 8 concurrent connections.
 */
class LocalMcpServer(
    private val bindHost: String,
    private val requestedPort: Int,
    private val authToken: String,
    private val backend: McpToolBackend,
    private val allowLan: Boolean = false,
    private val localLanIpsProvider: () -> Set<String> = { emptySet() }
) {
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLimiter = Semaphore(MAX_CONCURRENT_CONNECTIONS)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptJob: Job? = null

    val isRunning: Boolean
        get() = serverSocket?.let { !it.isClosed } == true

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (isRunning) return boundPort
        val effectivePort = if (requestedPort == 0) 0 else sanitizePort(requestedPort)
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(bindHost), effectivePort), 16)
        }
        serverSocket = socket
        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                launch {
                    connectionLimiter.withPermit {
                        handleClient(client)
                    }
                }
            }
        }
        return socket.localPort
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        scope.cancel()
    }

    private suspend fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeHttp(output, 400, "Bad Request", jsonError(-32700, "Malformed HTTP request line"))
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore('?')

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }

            // Reject browser Origin headers (prevent CSRF / cross-origin exfiltration)
            if (headers.containsKey("origin")) {
                writeHttp(output, 403, "Forbidden", jsonError(-32003, "Browser Origin rejected"))
                return
            }

            // DNS rebinding guard: validate Host header
            val hostHeader = headers["host"]
            if (!isAllowedHostHeader(hostHeader, allowLan, localLanIpsProvider())) {
                writeHttp(output, 403, "Forbidden", jsonError(-32003, "Invalid Host header"))
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeHttp(output, 413, "Payload Too Large", jsonError(-32600, "Request body exceeds 256 KB limit"))
                return
            }

            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n < 0) break
                readTotal += n
            }

            if (method == "GET" && path == "/health") {
                val health = JsonObject().apply {
                    addProperty("status", "ok")
                    addProperty("service", "noteflowai-mcp")
                }
                writeHttp(output, 200, "OK", health)
                return
            }

            if (path != "/mcp") {
                writeHttp(output, 404, "Not Found", jsonError(-32004, "Not found"))
                return
            }

            if (method != "POST") {
                writeHttp(output, 405, "Method Not Allowed", jsonError(-32600, "Use POST /mcp"))
                return
            }

            if (!isAuthorizedBearer(headers["authorization"], authToken)) {
                writeHttp(output, 401, "Unauthorized", jsonError(-32001, "Missing or invalid Bearer token"))
                return
            }

            val rawJson = String(bodyBytes, 0, readTotal, Charsets.UTF_8).trim()
            val req = try {
                JsonParser.parseString(rawJson).asJsonObject
            } catch (_: Exception) {
                writeHttp(output, 400, "Bad Request", jsonError(-32700, "Invalid JSON"))
                return
            }

            val id: JsonElement? = req.get("id")
            val rpcMethod = req.get("method")?.asString.orEmpty()
            val params = req.get("params")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

            when (rpcMethod) {
                "notifications/initialized" -> {
                    writeHttpRaw(output, 202, "Accepted", "")
                }
                "initialize" -> {
                    val result = JsonObject().apply {
                        addProperty("protocolVersion", PROTOCOL_VERSION)
                        add("capabilities", JsonObject().apply {
                            add("tools", JsonObject())
                        })
                        add("serverInfo", JsonObject().apply {
                            addProperty("name", "noteflowai-local-mcp")
                            addProperty("version", "1.0.0")
                        })
                    }
                    writeHttp(output, 200, "OK", jsonResult(id, result))
                }
                "ping" -> {
                    writeHttp(output, 200, "OK", jsonResult(id, JsonObject()))
                }
                "tools/list" -> {
                    val result = JsonObject().apply {
                        add("tools", buildToolList())
                    }
                    writeHttp(output, 200, "OK", jsonResult(id, result))
                }
                "tools/call" -> {
                    val toolName = params.get("name")?.asString.orEmpty()
                    val args = params.get("arguments")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                    val toolResult = dispatchTool(toolName, args)
                    writeHttp(output, 200, "OK", jsonResult(id, toolResult))
                }
                else -> {
                    writeHttp(output, 200, "OK", jsonError(-32601, "Method not found: $rpcMethod", id))
                }
            }
        } catch (_: Exception) {
            // Silently close malformed/timed-out client connections without logging auth headers
        } finally {
            runCatching { socket.close() }
        }
    }

    private suspend fun dispatchTool(name: String, args: JsonObject): JsonObject {
        return try {
            val payload: JsonObject = when (name) {
                "search_notes" -> {
                    val query = args.get("query")?.asString.orEmpty()
                    val limit = (args.get("limit")?.asInt ?: 10).coerceIn(1, 30)
                    backend.searchNotes(query, limit)
                }
                "read_note" -> {
                    val fileName = args.get("fileName")?.asString.orEmpty()
                    backend.readNote(fileName)
                }
                "list_commitments" -> {
                    val filter = args.get("filter")?.asString ?: "active"
                    val limit = (args.get("limit")?.asInt ?: 25).coerceIn(1, 100)
                    backend.listCommitments(filter, limit)
                }
                "list_decisions" -> {
                    val limit = (args.get("limit")?.asInt ?: 25).coerceIn(1, 100)
                    backend.listDecisions(limit)
                }
                "list_conflicts" -> {
                    val limit = (args.get("limit")?.asInt ?: 20).coerceIn(1, 100)
                    backend.listConflicts(limit)
                }
                "get_pre_meeting_dossier" -> {
                    val title = args.get("title")?.asString?.takeIf { it.isNotBlank() }
                    val attendees = args.get("attendees")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.mapNotNull { el -> el.asString?.takeIf { it.isNotBlank() } }
                        .orEmpty()
                    backend.getPreMeetingDossier(title, attendees)
                }
                else -> return mcpToolContent(
                    JsonObject().apply { addProperty("error", "Unknown tool: $name") },
                    isError = true
                )
            }
            mcpToolContent(payload, isError = false)
        } catch (e: Exception) {
            mcpToolContent(
                JsonObject().apply { addProperty("error", e.message ?: "Tool execution failed") },
                isError = true
            )
        }
    }

    private fun mcpToolContent(payload: JsonObject, isError: Boolean): JsonObject {
        val textItem = JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", gson.toJson(payload))
        }
        return JsonObject().apply {
            add("content", JsonArray().apply { add(textItem) })
            addProperty("isError", isError)
        }
    }

    private fun buildToolList(): JsonArray = JsonArray().apply {
        add(
            toolDef(
                name = "search_notes",
                description = "Search NoteFlowAI notes locally by keyword (Unicode/CJK + BM25/FTS).",
                properties = JsonObject().apply {
                    add("query", propString("Search query"))
                    add("limit", propInt("Max results (1-30, default 10)"))
                },
                required = listOf("query")
            )
        )
        add(
            toolDef(
                name = "read_note",
                description = "Read the full contents and metadata of a NoteFlowAI note by fileName.",
                properties = JsonObject().apply {
                    add("fileName", propString("Exact note fileName from search_notes"))
                },
                required = listOf("fileName")
            )
        )
        add(
            toolDef(
                name = "list_commitments",
                description = "List tracked commitments (active, overdue, waiting, completed).",
                properties = JsonObject().apply {
                    add("filter", propString("One of: active, overdue, waiting, completed"))
                    add("limit", propInt("Max items (1-100, default 25)"))
                },
                required = emptyList()
            )
        )
        add(
            toolDef(
                name = "list_decisions",
                description = "List active/confirmed decisions recorded in NoteFlowAI memory.",
                properties = JsonObject().apply {
                    add("limit", propInt("Max items (1-100, default 25)"))
                },
                required = emptyList()
            )
        )
        add(
            toolDef(
                name = "list_conflicts",
                description = "List pending conflicts where note sources differ.",
                properties = JsonObject().apply {
                    add("limit", propInt("Max items (1-100, default 20)"))
                },
                required = emptyList()
            )
        )
        add(
            toolDef(
                name = "get_pre_meeting_dossier",
                description = "Build an offline pre-meeting dossier matching attendees/title or the next calendar event.",
                properties = JsonObject().apply {
                    add("title", propString("Optional meeting title (omit to use next calendar event)"))
                    add("attendees", JsonObject().apply {
                        addProperty("type", "array")
                        add("items", JsonObject().apply { addProperty("type", "string") })
                        addProperty("description", "Optional attendee names or emails")
                    })
                },
                required = emptyList()
            )
        )
    }

    private fun toolDef(
        name: String,
        description: String,
        properties: JsonObject,
        required: List<String>
    ): JsonObject = JsonObject().apply {
        addProperty("name", name)
        addProperty("description", description)
        add("inputSchema", JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
            if (required.isNotEmpty()) {
                add("required", JsonArray().apply { required.forEach { add(it) } })
            }
        })
        add("annotations", JsonObject().apply {
            addProperty("readOnlyHint", true)
        })
    }

    private fun propString(desc: String) = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", desc)
    }

    private fun propInt(desc: String) = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("description", desc)
    }

    private fun jsonResult(id: JsonElement?, result: JsonObject): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        if (id != null && !id.isJsonNull) add("id", id)
        add("result", result)
    }

    private fun jsonError(code: Int, message: String, id: JsonElement? = null): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        if (id != null && !id.isJsonNull) add("id", id)
        add("error", JsonObject().apply {
            addProperty("code", code)
            addProperty("message", message)
        })
    }

    private fun writeHttp(output: java.io.OutputStream, status: Int, reason: String, json: JsonObject) {
        writeHttpRaw(output, status, reason, gson.toJson(json))
    }

    private fun writeHttpRaw(output: java.io.OutputStream, status: Int, reason: String, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var sawAny = false
        while (baos.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b == -1) return if (sawAny) baos.toString("US-ASCII") else null
            sawAny = true
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.US_ASCII)
            }
            baos.write(b)
        }
        return null
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val PROTOCOL_VERSION = "2025-03-26"
        private const val MAX_BODY_BYTES = 262_144
        private const val MAX_HEADER_LINE_BYTES = 8_192
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_CONCURRENT_CONNECTIONS = 8

        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "[::1]", "::1")
        private val FORBIDDEN_PORTS = setOf(27042, 27043)

        fun sanitizePort(port: Int): Int {
            return if (port in 1024..65535 && port !in FORBIDDEN_PORTS) port else DEFAULT_PORT
        }

        fun effectiveBindHost(allowLan: Boolean, isLocalOnly: Boolean): String {
            return if (allowLan && !isLocalOnly) "0.0.0.0" else "127.0.0.1"
        }

        fun isAuthorizedBearer(authHeader: String?, expectedToken: String): Boolean {
            if (expectedToken.isBlank() || authHeader.isNullOrBlank()) return false
            if (!authHeader.startsWith("Bearer ", ignoreCase = true)) return false
            val provided = authHeader.substring(7).trim()
            if (provided.isEmpty()) return false
            return MessageDigest.isEqual(
                provided.toByteArray(Charsets.UTF_8),
                expectedToken.toByteArray(Charsets.UTF_8)
            )
        }

        fun isAllowedHostHeader(
            hostHeader: String?,
            allowLan: Boolean,
            localLanIps: Set<String>
        ): Boolean {
            if (hostHeader.isNullOrBlank()) return false
            val trimmed = hostHeader.trim().lowercase(Locale.ROOT)
            val hostOnly = if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close < 0) return false
                trimmed.substring(0, close + 1)
            } else {
                trimmed.substringBefore(':')
            }
            if (hostOnly in LOOPBACK_HOSTS) return true
            return allowLan && localLanIps.any { it.equals(hostOnly, ignoreCase = true) }
        }

        fun buildDesktopConfigJson(endpointUrl: String, token: String): String {
            val root = JsonObject().apply {
                add("mcpServers", JsonObject().apply {
                    add("noteflowai", JsonObject().apply {
                        addProperty("url", endpointUrl)
                        add("headers", JsonObject().apply {
                            addProperty("Authorization", "Bearer $token")
                        })
                    })
                })
            }
            return com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root)
        }
    }
}
