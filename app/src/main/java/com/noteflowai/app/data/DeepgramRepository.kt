package com.noteflowai.app.data

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import java.io.File
import kotlin.math.pow
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.resume

class DeepgramRepository {
    private val client = NetworkModule.newClientBuilder()
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // File transcription result cache: MD5(file bytes)|language -> detailed result
    private val fileTranscriptionCache = object : LinkedHashMap<String, TranscriptionResult>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TranscriptionResult>?): Boolean {
            return size > 100
        }
    }

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var isWebSocketActive = false
    private var reconnectJob: kotlinx.coroutines.Job? = null
    @Volatile private var reconnectAttempts = 0
    private val maxReconnectAttempts = 5
    private var lastApiKey: String? = null
    private var lastLanguage: String = "multi"
    
    // Shared flow to emit transcript chunks with finality flag
    private val _transcriptFlow = MutableSharedFlow<DeepgramResult>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val transcriptFlow: Flow<DeepgramResult> = _transcriptFlow

    // Connection state flow for UI
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: kotlinx.coroutines.flow.StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val slangKeywords = listOf(
        "lah", "je", "jom", "gila", "kantoi",
        "cincai", "tak", "nak", "dah", "ke", "eh"
    )

    enum class ConnectionState {
        Disconnected,
        Connecting,
        Connected,
        Reconnecting,
        Error
    }

    internal fun buildListenUrl(language: String, streaming: Boolean = false): HttpUrl {
        val model = if (language == "multi" || language.isEmpty()) "nova-3" else "nova-2"
        val urlBuilder = "https://api.deepgram.com/v1/listen".toHttpUrl().newBuilder()
            .addQueryParameter("model", model)
            .addQueryParameter("language", language)

        if (streaming) {
            urlBuilder
                .addQueryParameter("encoding", "linear16")
                .addQueryParameter("sample_rate", "16000")
                .addQueryParameter("channels", "1")
                .addQueryParameter("interim_results", "true")
                .addQueryParameter("endpointing", "300")
                .addQueryParameter("utterance_end_ms", "1000")
        } else {
            urlBuilder
                .addQueryParameter("smart_format", "true")
                .addQueryParameter("diarize", "true")
                .addQueryParameter("utterances", "true")
        }

        // Only inject Malaysian/Manglish slang hints for Malay or multilingual detection.
        val includeSlang = language == "ms" || language == "multi" || language.isEmpty()
        if (includeSlang) {
            if (model == "nova-3") {
                // nova-3 keyterm expects bare terms without ":weight".
                slangKeywords.forEach { urlBuilder.addQueryParameter("keyterm", it) }
            } else {
                slangKeywords.forEach { kw ->
                    urlBuilder.addQueryParameter("keywords", if (streaming) kw else "$kw:3")
                }
            }
        }
        return urlBuilder.build()
    }

    internal fun parseDetailedResponse(json: String, language: String): TranscriptionResult {
        if (json.isBlank()) return TranscriptionResult("", emptyList(), "deepgram", language)
        val res = gson.fromJson(json, DeepgramResponse::class.java)
        val alt = res?.results?.channels?.firstOrNull()?.alternatives?.firstOrNull()
        val rawUtterances = res?.results?.utterances.orEmpty()
        val segments = rawUtterances
            .filter { it.transcript.isNotBlank() }
            .map { u ->
                TranscriptionSegment(
                    text = u.transcript.trim(),
                    startMs = (u.start * 1000.0).toLong().coerceAtLeast(0L),
                    endMs = (u.end * 1000.0).toLong().coerceAtLeast((u.start * 1000.0).toLong().coerceAtLeast(0L)),
                    speaker = u.speaker?.let { "Speaker ${it + 1}" },
                    confidence = u.confidence
                )
            }

        val distinctSpeakers = segments.mapNotNull { it.speaker }.distinct()
        val formattedText = if (distinctSpeakers.size > 1) {
            // Merge adjacent utterances from the same speaker for readable meeting minutes.
            val turns = mutableListOf<Triple<String, Long, StringBuilder>>()
            for (seg in segments) {
                val spk = seg.speaker ?: "Speaker 1"
                val last = turns.lastOrNull()
                if (last != null && last.first == spk) {
                    last.third.append(' ').append(seg.text)
                } else {
                    turns.add(Triple(spk, seg.startMs, StringBuilder(seg.text)))
                }
            }
            turns.joinToString("\n\n") { (speaker, startMs, text) ->
                val totalSec = startMs / 1000L
                val mm = totalSec / 60L
                val ss = totalSec % 60L
                "**$speaker** [${"%02d:%02d".format(mm, ss)}]\n${text.toString().trim()}"
            }
        } else {
            alt?.paragraphs?.transcript?.takeIf { it.isNotBlank() }
                ?: alt?.transcript?.takeIf { it.isNotBlank() }
                ?: segments.joinToString(" ") { it.text }
        }

        return TranscriptionResult(
            formattedText = formattedText,
            segments = segments,
            engine = "deepgram",
            language = language
        )
    }

    suspend fun transcribeFile(file: File, apiKey: String, language: String = "en"): String =
        transcribeFileDetailed(file, apiKey, language).formattedText

    suspend fun transcribeFileDetailed(
        file: File,
        apiKey: String,
        language: String = "en"
    ): TranscriptionResult {
        if (!file.exists()) {
            throw java.io.FileNotFoundException("Audio file not found: ${file.absolutePath}")
        }
        if (file.length() == 0L) {
            throw java.io.IOException("Audio file is empty: ${file.absolutePath}")
        }
        // Check file transcription cache (by streaming MD5 — avoids loading entire file into memory)
        val fileHash = file.inputStream().use { input ->
            val digest = java.security.MessageDigest.getInstance("MD5")
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        val cacheKey = "$fileHash|$language"
        synchronized(fileTranscriptionCache) {
            val cached = fileTranscriptionCache[cacheKey]
            if (cached != null) {
                android.util.Log.i("Deepgram", "File transcription cache HIT for ${file.name}")
                return cached
            }
        }

        val contentType = when {
            file.name.endsWith(".mp3", true) -> "audio/mp3"
            file.name.endsWith(".ogg", true) -> "audio/ogg"
            file.name.endsWith(".opus", true) -> "audio/ogg"
            file.name.endsWith(".flac", true) -> "audio/flac"
            else -> "audio/wav"
        }

        // Preprocess WAV files: streaming normalize + trim leading/trailing silence
        val fileToSend = if (contentType == "audio/wav") {
            preprocessWav(file) ?: file
        } else {
            file
        }

        val requestBody = fileToSend.asRequestBody(contentType.toMediaType())
        val request = Request.Builder()
            .url(buildListenUrl(language, streaming = false))
            .addHeader("Authorization", "Token $apiKey")
            .post(requestBody)
            .build()

        android.util.Log.i("Deepgram", "Starting file transcription: ${file.name} (${file.length()} bytes, $contentType)")

        // Adaptive timeout: larger files need longer read timeout
        val fileSizeMB = file.length() / (1024 * 1024)
        val readTimeoutSec = (30 + fileSizeMB * 10).coerceIn(60, 600).toInt()
        val adaptiveClient = client.newBuilder()
            .readTimeout(readTimeoutSec.toLong(), TimeUnit.SECONDS)
            .build()
        android.util.Log.i("Deepgram", "Adaptive timeout: ${readTimeoutSec}s for ${fileSizeMB}MB file")

        val startTime = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            try {
                retryWithBackoff(maxAttempts = 3, baseDelayMs = 1000) {
                    val call = adaptiveClient.newCall(request)
                    val parsed = call.execute().use { response ->
                        val elapsed = System.currentTimeMillis() - startTime
                        android.util.Log.i("Deepgram", "Response: HTTP ${response.code} (${elapsed}ms)")
                        if (!response.isSuccessful) {
                            val errorBody = response.body?.string() ?: "no body"
                            com.noteflowai.app.util.SafeLogger.e("Deepgram", "Error body: ${errorBody.take(500)}")
                            val code = response.code
                            if (code in 400..499 && code != 429) {
                                throw java.io.IOException("HTTP $code: ${response.message} (not retriable)")
                            }
                            throw java.io.IOException("HTTP ${response.code}: ${response.message}")
                        }
                        val json = response.body?.string() ?: ""
                        android.util.Log.i("Deepgram", "Response body: ${json.length} chars")
                        parseDetailedResponse(json, language)
                    }
                    val totalElapsed = System.currentTimeMillis() - startTime
                    val transcript = parsed.formattedText
                    val wpm = if (totalElapsed > 0 && transcript.isNotBlank()) String.format("%.0f", transcript.split(Regex("\\s+")).size * 60000.0 / totalElapsed) else "N/A"
                    android.util.Log.i("Deepgram", "Transcript length: ${transcript.length} chars, ${parsed.segments.size} utterances, ${totalElapsed}ms, ~${wpm} wpm equivalent")
                    if (transcript.isNotBlank()) {
                        synchronized(fileTranscriptionCache) {
                            fileTranscriptionCache[cacheKey] = parsed
                        }
                    }
                    parsed
                }
            } finally {
                // Clean up preprocessed temp file ONLY after all retries complete.
                if (fileToSend != file && fileToSend.exists()) {
                    fileToSend.delete()
                }
            }
        }
    }

    companion object {
        private const val MAX_PREPROCESS_WAV_BYTES = 100L * 1024L * 1024L
        private const val STREAM_BUFFER_BYTES = 64 * 1024 // 64 KB even-aligned PCM buffer
    }

    internal fun preprocessWav(file: File): File? {
        var preprocessedFile: File? = null
        try {
            val fileLen = file.length()
            if (fileLen < 44L || fileLen > MAX_PREPROCESS_WAV_BYTES) return null

            java.io.RandomAccessFile(file, "r").use { raf ->
                val riff = ByteArray(12)
                raf.readFully(riff)
                if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                    String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") {
                    return null
                }

                var channels = 0
                var sampleRate = 0
                var bitsPerSample = 0
                var dataOffset = -1L
                var dataSize = 0L
                var offset = 12L
                val chunkHeader = ByteArray(8)
                while (offset <= fileLen - 8L) {
                    raf.seek(offset)
                    raf.readFully(chunkHeader)
                    val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                    val chunkSize = java.nio.ByteBuffer.wrap(chunkHeader, 4, 4)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    if (chunkId == "fmt " && chunkSize >= 16L) {
                        val fmt = ByteArray(16)
                        raf.readFully(fmt)
                        val fmtBuf = java.nio.ByteBuffer.wrap(fmt).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        channels = fmtBuf.getShort(2).toInt()
                        sampleRate = fmtBuf.getInt(4)
                        bitsPerSample = fmtBuf.getShort(14).toInt()
                    } else if (chunkId == "data") {
                        dataOffset = offset + 8L
                        val remaining = (fileLen - dataOffset).coerceAtLeast(0L)
                        dataSize = (minOf(chunkSize, remaining) / 2L) * 2L
                        break
                    }
                    val nextOffset = offset + 8L + chunkSize
                    if (nextOffset <= offset || nextOffset > fileLen) break
                    offset = nextOffset
                }

                if (channels != 1 || sampleRate != 16000 || bitsPerSample != 16) {
                    android.util.Log.d("Deepgram", "Preprocessing skipped: ${sampleRate}Hz ${channels}ch ${bitsPerSample}bit (need 16kHz mono 16-bit)")
                    return null
                }
                if (dataOffset < 0L || dataSize <= 0L) return null

                val totalSamples = dataSize / 2L
                val buf = ByteArray(STREAM_BUFFER_BYTES)

                // Pass 1: find peak amplitude with ~64 KB heap.
                var maxAmp = 0
                var remainingBytes = dataSize
                raf.seek(dataOffset)
                while (remainingBytes > 0L) {
                    val toRead = minOf(buf.size.toLong(), remainingBytes).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 1) break
                    val evenRead = (read / 2) * 2
                    val sb = java.nio.ByteBuffer.wrap(buf, 0, evenRead).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until evenRead step 2) {
                        val s = sb.getShort(i).toInt()
                        val abs = kotlin.math.abs(s)
                        if (abs > maxAmp) maxAmp = abs
                    }
                    remainingBytes -= evenRead
                }

                val targetLevel = (32767 * 0.89).toInt() // -1 dBFS
                val scale = if (maxAmp > 0 && maxAmp < targetLevel) {
                    targetLevel.toFloat() / maxAmp
                } else {
                    1f
                }

                // Pass 2: locate first and last speech sample (VAD).
                val silenceThreshold = 500
                val minSpeechSamples = (0.05f * sampleRate).toLong()
                var firstSpeech = -1L
                var lastSpeech = -1L
                var sampleCursor = 0L
                remainingBytes = dataSize
                raf.seek(dataOffset)
                while (remainingBytes > 0L) {
                    val toRead = minOf(buf.size.toLong(), remainingBytes).toInt()
                    val read = raf.read(buf, 0, toRead)
                    if (read <= 1) break
                    val evenRead = (read / 2) * 2
                    val sb = java.nio.ByteBuffer.wrap(buf, 0, evenRead).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val count = evenRead / 2
                    for (i in 0 until count) {
                        val scaled = (sb.getShort(i * 2).toFloat() * scale).toInt().coerceIn(-32768, 32767)
                        if (kotlin.math.abs(scaled) > silenceThreshold) {
                            val idx = sampleCursor + i
                            if (firstSpeech < 0L) firstSpeech = idx
                            lastSpeech = idx
                        }
                    }
                    sampleCursor += count
                    remainingBytes -= evenRead
                }

                if (firstSpeech < 0L) {
                    android.util.Log.d("Deepgram", "Audio is all silence, skipping preprocess")
                    return null
                }

                val startSample = (firstSpeech - minSpeechSamples).coerceAtLeast(0L)
                val endSample = (lastSpeech + 1L + minSpeechSamples).coerceAtMost(totalSamples)
                if (startSample == 0L && endSample == totalSamples) {
                    android.util.Log.d("Deepgram", "No trimming needed")
                    return null
                }

                val trimmedSamples = endSample - startSample
                if (trimmedSamples <= 0L) return null
                val outDataBytes = trimmedSamples * 2L
                val outFile = File(file.parent, "preprocessed_${file.name}")
                preprocessedFile = outFile

                // Pass 3: stream normalized & trimmed PCM to output WAV.
                java.io.FileOutputStream(outFile).use { fos ->
                    fos.write(AudioRecorderHelper.buildWavHeaderBytes(sampleRate, outDataBytes))
                    val outBuf = ByteArray(STREAM_BUFFER_BYTES)
                    var bytesLeft = outDataBytes
                    raf.seek(dataOffset + startSample * 2L)
                    while (bytesLeft > 0L) {
                        val toRead = minOf(buf.size.toLong(), bytesLeft).toInt()
                        val read = raf.read(buf, 0, toRead)
                        if (read <= 1) break
                        val evenRead = (read / 2) * 2
                        if (scale == 1f) {
                            fos.write(buf, 0, evenRead)
                        } else {
                            val inBb = java.nio.ByteBuffer.wrap(buf, 0, evenRead).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            val outBb = java.nio.ByteBuffer.wrap(outBuf, 0, evenRead).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            val count = evenRead / 2
                            for (i in 0 until count) {
                                val v = (inBb.getShort(i * 2).toFloat() * scale).toInt().coerceIn(-32768, 32767).toShort()
                                outBb.putShort(i * 2, v)
                            }
                            fos.write(outBuf, 0, evenRead)
                        }
                        bytesLeft -= evenRead
                    }
                }
                android.util.Log.i(
                    "Deepgram",
                    "Preprocessed (streaming): trimmed $startSample samples from start, ${totalSamples - endSample} from end, normalized $maxAmp/$targetLevel"
                )
                return outFile
            }
        } catch (e: Exception) {
            preprocessedFile?.delete()
            android.util.Log.w("Deepgram", "Audio preprocessing failed: ${e.message}")
            return null
        }
    }

    private suspend fun <T> retryWithBackoff(maxAttempts: Int, baseDelayMs: Long, block: suspend () -> T): T {
        var lastException: Exception? = null
        repeat(maxAttempts) { attempt ->
            try {
                return block()
            } catch (e: Exception) {
                if (e.message?.contains("not retriable") == true) {
                    throw e
                }
                lastException = e
                if (attempt < maxAttempts - 1) {
                    val delayMs = baseDelayMs * (2.0).pow(attempt).toLong()
                    val jitter = (0..500).random()
                    delay(delayMs + jitter)
                }
            }
        }
        throw lastException ?: RuntimeException("Unknown error")
    }

    fun startRealTime(apiKey: String, language: String = "multi") {
        lastApiKey = apiKey
        lastLanguage = language
        reconnectAttempts = 0
        _connectionState.value = ConnectionState.Connecting
        isWebSocketActive = true
        startAudioDrain()

        try {
            val wssUrl = buildListenUrl(language, streaming = true).toString().replace("https://", "wss://")

            val request = Request.Builder()
                .url(wssUrl)
                .addHeader("Authorization", "Token $apiKey")
                .build()

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    reconnectAttempts = 0
                    _connectionState.value = ConnectionState.Connected
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val response = gson.fromJson(text, DeepgramStreamResponse::class.java)
                        val transcript = response.channel?.alternatives?.firstOrNull()?.transcript
                        if (!transcript.isNullOrEmpty()) {
                            _transcriptFlow.tryEmit(DeepgramResult(transcript, response.isFinal == true))
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("Deepgram", "Parse error: ${e.message}")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val errorBody = try { response?.body?.string() } catch (_: Exception) { null }
                    val errorMsg = response?.let { "HTTP ${it.code}: ${it.message}" } ?: t.message
                    val fullError = if (!errorBody.isNullOrBlank()) "$errorMsg — $errorBody" else errorMsg
                    android.util.Log.e("Deepgram", "WebSocket failed: $fullError")
                    _transcriptFlow.tryEmit(DeepgramResult("Error: $fullError", true))
                    _connectionState.value = ConnectionState.Error

                    if (isWebSocketActive) {
                        scheduleReconnect()
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (isWebSocketActive && code != 1000) {
                        _connectionState.value = ConnectionState.Reconnecting
                        scheduleReconnect()
                    } else {
                        isWebSocketActive = false
                        _connectionState.value = ConnectionState.Disconnected
                    }
                }
            })
        } catch (e: Exception) {
            _transcriptFlow.tryEmit(DeepgramResult("Setup Error: ${e.message}", true))
            _connectionState.value = ConnectionState.Error
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        if (reconnectAttempts >= maxReconnectAttempts) {
            _transcriptFlow.tryEmit(DeepgramResult("Error: Max reconnection attempts reached", true))
            _connectionState.value = ConnectionState.Error
            isWebSocketActive = false
            return
        }
        
        reconnectAttempts++
        _connectionState.value = ConnectionState.Reconnecting
        
        val delay = (2.0 * reconnectAttempts).coerceAtMost(30.0).toLong()
        reconnectJob = scope.launch {
            delay(delay * 1000)
            if (isWebSocketActive) {
                lastApiKey?.let { startRealTime(it, lastLanguage) }
            }
        }
    }

    // Audio batch buffer: fixed-size buffer avoids reallocation on every chunk
    private val AUDIO_BATCH_SIZE_BYTES = 6400 // Send every 200ms at 16kHz 16-bit mono (6400 bytes)
    private val audioBatchBuffer = ByteArray(AUDIO_BATCH_SIZE_BYTES)
    private var audioBatchPos = 0

    // Non-blocking audio send channel: audio callback enqueues here, background coroutine drains to WebSocket.
    // Prevents webSocket.send() from blocking the audio recorder thread.
    // Buffer of 64 batches (~400KB) handles burst without backpressure on audio thread.
    // Recreated on each startAudioDrain() because Channel.close() is one-shot.
    @Volatile private var audioSendChannel = Channel<ByteArray>(64)
    @Volatile private var audioDrainJob: kotlinx.coroutines.Job? = null

    private fun startAudioDrain() {
        audioDrainJob?.cancel()
        audioSendChannel.close() // close previous channel if any
        audioSendChannel = Channel(64)
        audioDrainJob = scope.launch {
            for (batch in audioSendChannel) {
                try {
                    webSocket?.send(batch.toByteString())
                } catch (e: Exception) {
                    android.util.Log.w("Deepgram", "Audio drain send error: ${e.message}")
                }
            }
        }
    }

    private fun stopAudioDrain() {
        audioDrainJob?.cancel()
        audioDrainJob = null
    }

    fun sendAudioChunk(data: ByteArray) {
        if (data.isEmpty()) return

        // Batching still happens here (cheap arraycopy on audio thread).
        // Only the WebSocket send is moved to the background drain coroutine.
        synchronized(audioBatchBuffer) {
            var offset = 0
            var remaining = data.size
            while (remaining > 0) {
                val space = AUDIO_BATCH_SIZE_BYTES - audioBatchPos
                val copyLen = minOf(space, remaining)
                if (copyLen > 0) {
                    System.arraycopy(data, offset, audioBatchBuffer, audioBatchPos, copyLen)
                    audioBatchPos += copyLen
                    offset += copyLen
                    remaining -= copyLen
                }
                if (audioBatchPos >= AUDIO_BATCH_SIZE_BYTES) {
                    audioSendChannel.trySend(audioBatchBuffer.copyOf())
                    audioBatchPos = 0
                }
            }
        }
    }

    fun flushAudioBatch() {
        synchronized(audioBatchBuffer) {
            if (audioBatchPos > 0) {
                audioSendChannel.trySend(audioBatchBuffer.copyOf(audioBatchPos))
                audioBatchPos = 0
            }
        }
    }

    fun stopRealTime() {
        isWebSocketActive = false
        reconnectJob?.cancel()
        flushAudioBatch()
        // Cancel drain immediately — remaining channel data is stale audio
        // from a stopped recording, not worth blocking the main thread to send.
        stopAudioDrain()
        audioSendChannel.close()
        webSocket?.close(1000, "Done")
        webSocket = null
        _connectionState.value = ConnectionState.Disconnected
    }

    fun getConnectionState(): ConnectionState = _connectionState.value
}

data class DeepgramResult(val text: String, val isFinal: Boolean)

data class DeepgramResponse(val results: DeepgramResults)
data class DeepgramResults(
    val channels: List<DeepgramChannel> = emptyList(),
    val utterances: List<DeepgramUtterance>? = null
)
data class DeepgramUtterance(
    val start: Double = 0.0,
    val end: Double = 0.0,
    val confidence: Float? = null,
    val speaker: Int? = null,
    val transcript: String = ""
)
data class DeepgramChannel(val alternatives: List<DeepgramAlternative>)
data class DeepgramAlternative(
    val transcript: String,
    val paragraphs: DeepgramParagraphs? = null
)

data class DeepgramParagraphs(
    val transcript: String? = null
)

data class DeepgramStreamResponse(
    val channel: DeepgramChannel? = null,
    @SerializedName("is_final") val isFinal: Boolean? = false
)