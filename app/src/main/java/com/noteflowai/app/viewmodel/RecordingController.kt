package com.noteflowai.app.viewmodel

import android.app.Application
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.noteflowai.app.data.AudioConverter
import com.noteflowai.app.data.AudioRecorderHelper
import com.noteflowai.app.data.AudioRecording
import com.noteflowai.app.data.DeepgramRepository
import com.noteflowai.app.data.NoteRepository
import com.noteflowai.app.data.RecordingAudioFocusManager
import com.noteflowai.app.data.RecordingRepository
import com.noteflowai.app.data.TranscriptSidecar
import com.noteflowai.app.data.TranscriptSidecarStore
import com.noteflowai.app.data.TranscriptionResult
import com.noteflowai.app.data.TranscriptionSegment
import com.noteflowai.app.data.memory.repository.SourceSegmentManager
import com.noteflowai.app.data.settings.SettingsManager
import com.noteflowai.app.service.RecordingService
import com.noteflowai.app.whisper.WhisperBridge
import com.noteflowai.app.whisper.WhisperChunkOrchestrator
import com.noteflowai.app.whisper.WhisperNpuEngine
import com.noteflowai.app.widget.NoteFlowWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Coordinates audio recording (crash-safe durable staging, audio focus/call auto-pause),
 * playback, import, chunked Whisper/Deepgram transcription with progress and cancellation,
 * and encrypted transcript sidecars.
 */
class RecordingController(
    private val application: Application,
    private val scope: CoroutineScope,
    private val recordingRepository: RecordingRepository,
    private val noteRepository: NoteRepository,
    private val settingsManager: SettingsManager,
    private val sourceSegmentManager: SourceSegmentManager,
    private val whisperBridge: WhisperBridge,
    private val whisperNpuEngine: WhisperNpuEngine,
    private val deepgramRepository: DeepgramRepository,
    private val audioRecorder: AudioRecorderHelper,
    private val sidecarStore: TranscriptSidecarStore,
    private val isOnlineMode: StateFlow<Boolean>,
    private val isLocalOnlyMode: StateFlow<Boolean>,
    private val deepgramApiKey: StateFlow<String>,
    private val transcriptionLanguage: StateFlow<String>,
    private val isTranscribeMode: StateFlow<Boolean>,
    private val currentModel: StateFlow<String>,
    private val customModelPath: StateFlow<String?>,
    private val isInitialized: MutableStateFlow<Boolean>,
    private val isModelLoading: MutableStateFlow<Boolean>,
    private val isSpeculativeDecoding: MutableStateFlow<Boolean>,
    private val errorMessage: MutableStateFlow<String>,
    private val useNpuEngine: () -> Boolean,
    private val loadModelSync: suspend (modelName: String, customPath: String?) -> Unit,
    private val getLanguagePrompt: (lang: String) -> String,
    private val whisperInitialPrompt: String,
    private val toWhisperCode: (lang: String) -> String,
    private val toDeepgramCode: (lang: String) -> String,
    private val targetLangCodeForMlKit: (lang: String) -> String,
    private val scheduleAutoSync: () -> Unit
) {
    private val audioFocusManager = RecordingAudioFocusManager(application)
    private val transcriptionExecutor = Executors.newSingleThreadExecutor()

    private var currentAudioFile: File? = null
    private var recordingJob: Job? = null
    private var transcriptionJob: Job? = null
    private var timerJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _recordingSeconds = MutableStateFlow(0)
    val recordingSeconds: StateFlow<Int> = _recordingSeconds.asStateFlow()

    @Volatile
    private var recordingStartedOnline = false

    private val _audioLevels = MutableStateFlow<List<Float>>(emptyList())
    val audioLevels: StateFlow<List<Float>> = _audioLevels.asStateFlow()

    private val audioLevelBuffer = FloatArray(50)
    private var audioLevelWritePos = 0
    private var audioLevelCount = 0

    private val _currentRecordingFileName = MutableStateFlow("")
    val currentRecordingFileName: StateFlow<String> = _currentRecordingFileName.asStateFlow()

    private val _playingRecording = MutableStateFlow<AudioRecording?>(null)
    val playingRecording: StateFlow<AudioRecording?> = _playingRecording.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _playbackPositionMs = MutableStateFlow(0L)
    val playbackPositionMs: StateFlow<Long> = _playbackPositionMs.asStateFlow()

    private val _playbackDurationMs = MutableStateFlow(0L)
    val playbackDurationMs: StateFlow<Long> = _playbackDurationMs.asStateFlow()

    private var playbackProgressJob: Job? = null
    @Volatile private var pendingSeekMs: Long? = null

    private val _transcriptionSegments = MutableStateFlow<List<TranscriptionSegment>>(emptyList())
    val transcriptionSegments: StateFlow<List<TranscriptionSegment>> = _transcriptionSegments.asStateFlow()

    private val _isTranscribing = MutableStateFlow(false)
    val isTranscribing: StateFlow<Boolean> = _isTranscribing.asStateFlow()

    private val _transcriptionProgress = MutableStateFlow(0f)
    val transcriptionProgress: StateFlow<Float> = _transcriptionProgress.asStateFlow()

    private val _transcribedText = MutableStateFlow("")
    val transcribedText: StateFlow<String> = _transcribedText.asStateFlow()

    @Volatile
    private var stableTranscript = ""

    @Volatile
    private var currentInterim = ""

    @Volatile
    private var lastTranscriptionEngine: String = "whisper_cpp"

    @Volatile
    private var lastTranscriptionSegments: List<TranscriptionSegment> = emptyList()

    @Volatile
    private var transcriptionCancelled = false

    private val _activeTranscriptionRecording = MutableStateFlow<AudioRecording?>(null)
    val activeTranscriptionRecording: StateFlow<AudioRecording?> = _activeTranscriptionRecording.asStateFlow()

    fun startCollectors() {
        audioRecorder.setQuality(1)

        scope.launch {
            RecordingService.stopRequests.collect { stopRecording() }
        }
        scope.launch {
            RecordingService.pauseRequests.collect { pauseRecording(notifyService = false) }
        }
        scope.launch {
            RecordingService.resumeRequests.collect { resumeRecording(notifyService = false) }
        }
        scope.launch {
            var lastTranscriptUiUpdate = 0L
            deepgramRepository.transcriptFlow.collect { result ->
                if (_isRecording.value && !_isPaused.value) {
                    if (result.isFinal) {
                        stableTranscript += " " + result.text
                        currentInterim = ""
                        _transcribedText.value = (stableTranscript + " " + currentInterim).trim()
                    } else {
                        currentInterim = result.text
                        val now = System.currentTimeMillis()
                        if (now - lastTranscriptUiUpdate >= 200) {
                            lastTranscriptUiUpdate = now
                            _transcribedText.value = (stableTranscript + " " + currentInterim).trim()
                        }
                    }
                }
            }
        }
    }

    fun startRecording() {
        val started = doStartRecording()
        if (!started) return

        val useOfflineWhisper = !isOnlineMode.value || isLocalOnlyMode.value
        if (!isInitialized.value && useOfflineWhisper) {
            scope.launch {
                isModelLoading.value = true
                loadModelSync(currentModel.value, customModelPath.value)
                isModelLoading.value = false
                if (!isInitialized.value) {
                    Log.w("NoteFlow", "Whisper model failed to load during recording")
                }
            }
        }
    }

    private fun doStartRecording(): Boolean {
        val tentativeUseOnline = isOnlineMode.value && !isLocalOnlyMode.value
        val dgKey = if (tentativeUseOnline) {
            deepgramApiKey.value.ifBlank { settingsManager.deepgramApiKeyBlocking }
        } else {
            ""
        }
        val decision = resolveRecordingStart(isOnlineMode.value, isLocalOnlyMode.value, dgKey)
        if (!decision.shouldStart) {
            errorMessage.value = decision.errorMessage ?: "Unable to start recording."
            return false
        }
        val useOnline = decision.useOnlineDeepgram

        _isRecording.value = true
        _isPaused.value = false
        _transcribedText.value = ""
        stableTranscript = ""
        currentInterim = ""
        _audioLevels.value = emptyList()
        audioLevelWritePos = 0
        audioLevelCount = 0
        _recordingSeconds.value = 0
        recordingStartedOnline = useOnline

        audioFocusManager.requestFocus {
            if (_isRecording.value && !_isPaused.value) {
                Log.i("NoteFlow", "Audio focus lost or mic silenced — auto-pausing recording")
                pauseRecording(notifyService = true)
            }
        }

        timerJob?.cancel()
        timerJob = scope.launch {
            var activeMillis = 0L
            var lastTick = System.currentTimeMillis()
            while (isActive) {
                delay(500)
                val now = System.currentTimeMillis()
                if (!_isPaused.value) {
                    activeMillis += (now - lastTick)
                    _recordingSeconds.value = (activeMillis / 1000).toInt()
                }
                lastTick = now
            }
        }

        val serviceIntent = Intent(application, RecordingService::class.java)
        application.startForegroundService(serviceIntent)

        val dateStr = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())
        _currentRecordingFileName.value = "audio_$dateStr.wav"
        currentAudioFile = File(recordingRepository.getStagingDir(), _currentRecordingFileName.value)

        if (useOnline) {
            val lang = transcriptionLanguage.value
            val dgLang = if (lang == "Auto") "multi" else toDeepgramCode(lang)
            deepgramRepository.startRealTime(dgKey, dgLang)
        }

        recordingJob = scope.launch(Dispatchers.IO) {
            try {
                var lastAudioLevelEmit = 0L
                audioRecorder.setQuality(1)
                audioRecorder.startRecording(currentAudioFile!!) { chunk ->
                    if (useOnline) {
                        deepgramRepository.sendAudioChunk(chunk)
                    }
                    val rms = computePcm16Rms(chunk)
                    if (rms != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastAudioLevelEmit >= 100) {
                            lastAudioLevelEmit = now
                            val idx = audioLevelWritePos % 50
                            audioLevelBuffer[idx] = rms
                            audioLevelWritePos++
                            if (audioLevelCount < 50) audioLevelCount++

                            val snapshot = if (audioLevelCount < 50) {
                                audioLevelBuffer.copyOf(audioLevelCount)
                            } else {
                                FloatArray(50) { i ->
                                    audioLevelBuffer[(audioLevelWritePos - audioLevelCount + i + 100) % 50]
                                }
                            }
                            _audioLevels.value = snapshot.toList()
                        }
                    }
                }
            } catch (e: Exception) {
                audioFocusManager.abandonFocus()
                timerJob?.cancel()
                timerJob = null
                _recordingSeconds.value = 0
                if (useOnline) {
                    runCatching { deepgramRepository.stopRealTime() }
                }
                runCatching {
                    application.stopService(Intent(application, RecordingService::class.java))
                }
                _isRecording.value = false
                _isPaused.value = false
                errorMessage.value = "Recording failed: ${e.message}"
            }
        }
        return true
    }

    fun pauseRecording(notifyService: Boolean = true) {
        if (_isRecording.value && !_isPaused.value) {
            _isPaused.value = true
            audioRecorder.pauseRecording()
            if (notifyService) {
                val pauseIntent = Intent(application, RecordingService::class.java).apply {
                    action = RecordingService.ACTION_PAUSE
                }
                runCatching { application.startService(pauseIntent) }
            }
        }
    }

    fun resumeRecording(notifyService: Boolean = true) {
        if (_isRecording.value && _isPaused.value) {
            _isPaused.value = false
            audioFocusManager.requestFocus {
                if (_isRecording.value && !_isPaused.value) {
                    pauseRecording(notifyService = true)
                }
            }
            audioRecorder.resumeRecording()
            if (notifyService) {
                val resumeIntent = Intent(application, RecordingService::class.java).apply {
                    action = RecordingService.ACTION_RESUME
                }
                runCatching { application.startService(resumeIntent) }
            }
        }
    }

    fun stopRecording() {
        if (!_isRecording.value) return

        _isRecording.value = false
        _isPaused.value = false
        audioFocusManager.abandonFocus()
        timerJob?.cancel()
        timerJob = null
        _recordingSeconds.value = 0
        audioRecorder.stopRecording()

        if (recordingStartedOnline) deepgramRepository.stopRealTime()

        scope.launch(Dispatchers.IO) {
            recordingJob?.join()
            recordingJob = null

            val serviceIntent = Intent(application, RecordingService::class.java)
            application.stopService(serviceIntent)

            currentAudioFile?.let { stagedFile ->
                if (stagedFile.exists() && stagedFile.length() > 44L) {
                    recordingRepository.saveRecording(stagedFile, _currentRecordingFileName.value)
                    stagedFile.delete()
                } else {
                    stagedFile.delete()
                    withContext(Dispatchers.Main) {
                        errorMessage.value = "Recording was too short or empty."
                    }
                }
                scheduleAutoSync()
            }
        }
    }

    fun playRecording(recording: AudioRecording) {
        playRecordingAt(recording, 0L)
    }

    fun playRecordingAt(recording: AudioRecording, positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        if (_playingRecording.value?.fileName == recording.fileName && mediaPlayer != null) {
            seekTo(targetMs)
            runCatching { if (mediaPlayer?.isPlaying == false) mediaPlayer?.start() }
            startPlaybackProgressPolling()
            return
        }
        stopPlayback()
        pendingSeekMs = targetMs.takeIf { it > 0L }
        _playingRecording.value = recording
        mediaPlayer = MediaPlayer().apply {
            try {
                setDataSource(recording.filePath)
                setOnPreparedListener { mp ->
                    runCatching {
                        if (_playbackSpeed.value != 1.0f) {
                            mp.playbackParams = mp.playbackParams.setSpeed(_playbackSpeed.value)
                        }
                    }
                    val dur = runCatching { mp.duration.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                    _playbackDurationMs.value = dur
                    val seekTarget = pendingSeekMs
                    pendingSeekMs = null
                    if (seekTarget != null && dur > 0L) {
                        val clamped = seekTarget.coerceIn(0L, dur)
                        runCatching { mp.seekTo(clamped.toInt()) }
                        _playbackPositionMs.value = clamped
                    } else {
                        _playbackPositionMs.value = 0L
                    }
                    mp.start()
                    startPlaybackProgressPolling()
                }
                setOnErrorListener { _, _, _ ->
                    errorMessage.value = "Playback failed"
                    stopPlayback()
                    true
                }
                setOnCompletionListener { stopPlayback() }
                prepareAsync()
            } catch (e: Exception) {
                errorMessage.value = "Playback failed: ${e.message}"
                stopPlayback()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        val dur = _playbackDurationMs.value.takeIf { it > 0L }
            ?: runCatching { mp.duration.toLong() }.getOrDefault(0L)
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        runCatching { mp.seekTo(clamped.toInt()) }
        _playbackPositionMs.value = clamped
    }

    private fun startPlaybackProgressPolling() {
        playbackProgressJob?.cancel()
        playbackProgressJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val mp = mediaPlayer ?: break
                val isPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                if (isPlaying) {
                    val pos = runCatching { mp.currentPosition.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                    val dur = runCatching { mp.duration.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                    _playbackPositionMs.value = pos
                    if (dur > 0L) _playbackDurationMs.value = dur
                }
                delay(150L)
            }
        }
    }

    fun stopPlayback() {
        playbackProgressJob?.cancel()
        playbackProgressJob = null
        pendingSeekMs = null
        try {
            mediaPlayer?.reset()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        _playingRecording.value = null
        _playbackPositionMs.value = 0L
        _playbackDurationMs.value = 0L
    }

    fun setPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed
        mediaPlayer?.let {
            try {
                val params = it.playbackParams
                it.playbackParams = params.setSpeed(speed)
            } catch (_: Exception) {
            }
        }
    }

    fun importAudioFile(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            try {
                val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val fileName = "imported_$dateStr.wav"
                val tempFile = File(application.cacheDir, "temp_import.wav")
                val rawFile = File(application.cacheDir, "temp_import_raw")

                application.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(rawFile).use { output -> input.copyTo(output) }
                }

                if (!rawFile.exists() || rawFile.length() == 0L) {
                    withContext(Dispatchers.Main) { errorMessage.value = "Import failed: empty file." }
                    return@launch
                }

                val isWav = rawFile.inputStream().use { stream ->
                    val header = ByteArray(4)
                    stream.read(header)
                    String(header) == "RIFF"
                }

                val success = if (isWav) {
                    rawFile.renameTo(tempFile)
                } else {
                    AudioConverter.toWav(rawFile, tempFile)
                }

                rawFile.delete()

                if (success && tempFile.exists() && tempFile.length() > 0) {
                    recordingRepository.saveRecording(tempFile, fileName)
                    tempFile.delete()
                    scheduleAutoSync()
                } else {
                    withContext(Dispatchers.Main) {
                        errorMessage.value = "Failed to convert audio. File may be unsupported."
                    }
                }
            } catch (e: Exception) {
                errorMessage.value = "Import failed: ${e.message}"
            }
        }
    }

    fun loadSavedTranscript(recording: AudioRecording) {
        if (_isTranscribing.value && _activeTranscriptionRecording.value?.fileName == recording.fileName) return
        _activeTranscriptionRecording.value = recording
        scope.launch(Dispatchers.IO) {
            val sidecar = sidecarStore.load(recording.fileName)
            if (sidecar != null && sidecar.formattedText.isNotBlank()) {
                lastTranscriptionEngine = sidecar.engine
                lastTranscriptionSegments = sidecar.segments
                _transcriptionSegments.value = sidecar.segments
                _transcribedText.value = sidecar.formattedText
            } else if (_transcribedText.value.isNotEmpty() && _activeTranscriptionRecording.value?.fileName == recording.fileName) {
                _transcribedText.value = ""
                lastTranscriptionSegments = emptyList()
                _transcriptionSegments.value = emptyList()
            }
        }
    }

    fun transcribeRecording(recording: AudioRecording) {
        transcriptionCancelled = false
        _activeTranscriptionRecording.value = recording
        _transcribedText.value = ""
        _transcriptionProgress.value = 0f
        _isTranscribing.value = true

        transcriptionJob = scope.launch(Dispatchers.Default) {
            val lang = transcriptionLanguage.value
            val deepgramLang = if (lang == "Auto") "multi" else toDeepgramCode(lang)

            if (isOnlineMode.value && !isLocalOnlyMode.value) {
                try {
                    val audioFile = File(recording.filePath)
                    if (!audioFile.exists()) {
                        _transcribedText.value = "Error: Audio file not found. It may have been deleted."
                        return@launch
                    }
                    val dgKey = deepgramApiKey.value.ifBlank { settingsManager.deepgramApiKeyBlocking }
                    val result = withTimeoutOrNull(300_000L) {
                        deepgramRepository.transcribeFileDetailed(audioFile, dgKey, deepgramLang)
                    }
                    if (result != null) {
                        _transcriptionProgress.value = 1f
                        _transcribedText.value = result.formattedText
                        persistTranscriptResult(recording.fileName, result, deepgramLang)
                    } else {
                        _transcribedText.value = "Error: Transcription timed out after 5 minutes"
                    }
                } catch (e: CancellationException) {
                    _transcribedText.value = "[Transcription stopped]"
                } catch (e: Exception) {
                    _transcribedText.value = "Deepgram Error: ${e.message}"
                } finally {
                    _isTranscribing.value = false
                }
                return@launch
            }

            if (!isInitialized.value) {
                loadModelSync(currentModel.value, customModelPath.value)
                if (!isInitialized.value) {
                    _isTranscribing.value = false
                    errorMessage.value = "Engine not initialized."
                    return@launch
                }
            }

            System.gc()
            Thread.sleep(200)
            val freeMB = (Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime()
                .freeMemory()) / (1024 * 1024)
            Log.i("NoteFlow", "Free heap before transcription: ${freeMB}MB")
            if (freeMB < 150) {
                _transcribedText.value =
                    "Error: Insufficient memory (${freeMB}MB free). Close other apps and try again."
                _isTranscribing.value = false
                return@launch
            }

            try {
                val whisperLangCode = if (lang == "Auto") "" else toWhisperCode(lang)
                val prompt = if (lang == "Auto") whisperInitialPrompt else getLanguagePrompt(lang)
                val npuActive = useNpuEngine()

                if (npuActive) {
                    whisperNpuEngine.waitForDraftModel(10_000L)
                    isSpeculativeDecoding.value = whisperNpuEngine.isSpeculativeDecodingEnabled
                    Log.i("NoteFlow", "Speculative decoding active: ${isSpeculativeDecoding.value}")
                }

                val detailedResult: TranscriptionResult = if (npuActive) {
                    Log.i("NoteFlow", "Using NPU engine for transcription")
                    withTimeoutOrNull(600_000L) {
                        whisperNpuEngine.transcribeDetailed(
                            wavPath = recording.filePath,
                            language = whisperLangCode,
                            onProgress = { p -> _transcriptionProgress.value = p }
                        )
                    } ?: TranscriptionResult("Error: NPU transcription timed out", emptyList(), "whisper_npu", whisperLangCode)
                } else {
                    Log.i("NoteFlow", "Using whisper.cpp chunked orchestrator for transcription")
                    val shouldTranscribe = isTranscribeMode.value || lang == "English" || lang == "Auto"
                    val future = transcriptionExecutor.submit<TranscriptionResult> {
                        try {
                            WhisperChunkOrchestrator.transcribeWithBridge(
                                bridge = whisperBridge,
                                audioFilePath = recording.filePath,
                                language = whisperLangCode,
                                transcribe = shouldTranscribe,
                                initialPrompt = prompt,
                                isCancelled = { transcriptionCancelled },
                                onProgress = { p -> _transcriptionProgress.value = p }
                            )
                        } catch (e: Exception) {
                            TranscriptionResult("Error: ${e.message}", emptyList(), "whisper_cpp", whisperLangCode)
                        }
                    }
                    try {
                        future.get(1800, TimeUnit.SECONDS)
                    } catch (e: java.util.concurrent.TimeoutException) {
                        runCatching { whisperBridge.cancelTranscription() }
                        future.cancel(true)
                        TranscriptionResult("Error: Transcription timed out", emptyList(), "whisper_cpp", whisperLangCode)
                    } catch (e: Exception) {
                        TranscriptionResult("Error: ${e.message}", emptyList(), "whisper_cpp", whisperLangCode)
                    }
                }

                val rawText = detailedResult.formattedText
                if (rawText == "[Transcription stopped]" || transcriptionCancelled) {
                    _transcribedText.value = "[Transcription stopped]"
                } else if (rawText.startsWith("Error:") || rawText.startsWith("[Error:")) {
                    _transcribedText.value = rawText
                } else if (rawText.isNotBlank()) {
                    // Track 4B: On-device speaker diarization paired with Whisper timestamps
                    val diarizedResult = if (detailedResult.segments.size >= 2 && !transcriptionCancelled) {
                        val diarizedSegs = runCatching {
                            com.noteflowai.app.whisper.OnDeviceSpeakerDiarizer.diarizeWavFile(
                                wavFile = File(recording.filePath),
                                segments = detailedResult.segments,
                                extractor = com.noteflowai.app.whisper.OnnxSpeakerEmbeddingExtractor(application),
                                isCancelled = { transcriptionCancelled }
                            )
                        }.getOrDefault(detailedResult.segments)
                        val totalDurMs = diarizedSegs.maxOfOrNull { it.endMs }
                            ?: (recording.durationSeconds * 1000L)
                        detailedResult.copy(
                            segments = diarizedSegs,
                            formattedText = WhisperChunkOrchestrator.formatTimestampedText(diarizedSegs, totalDurMs)
                        )
                    } else {
                        detailedResult
                    }
                    val finalResult = if (!isTranscribeMode.value && lang != "English" && lang != "Auto") {
                        val targetLang = targetLangCodeForMlKit(lang)
                        val translatedText = translateTextLocally(diarizedResult.formattedText, TranslateLanguage.ENGLISH, targetLang)
                        diarizedResult.copy(formattedText = translatedText)
                    } else {
                        diarizedResult
                    }
                    _transcribedText.value = finalResult.formattedText
                    persistTranscriptResult(recording.fileName, finalResult, lang)
                } else {
                    val diag = whisperBridge.diagnoseWav(recording.filePath)
                    Log.w("RecordingController", "Whisper no speech. WAV diagnostics:\n$diag")
                    _transcribedText.value = "[No speech detected]\n\nWAV Diagnostics:\n$diag"
                }
            } catch (e: CancellationException) {
                _transcribedText.value = "[Transcription stopped]"
            } catch (e: Exception) {
                _transcribedText.value = "Error: ${e.message}"
            } finally {
                _isTranscribing.value = false
            }
        }
    }

    private fun persistTranscriptResult(
        recordingFileName: String,
        result: TranscriptionResult,
        language: String?
    ) {
        if (result.formattedText.isBlank() ||
            result.formattedText.startsWith("Error:") ||
            result.formattedText.startsWith("[Error:") ||
            result.formattedText == "[Transcription stopped]"
        ) {
            return
        }
        lastTranscriptionEngine = result.engine
        lastTranscriptionSegments = result.segments
        _transcriptionSegments.value = result.segments
        sidecarStore.save(
            TranscriptSidecar(
                recordingFileName = recordingFileName,
                formattedText = result.formattedText,
                segments = result.segments,
                engine = result.engine,
                language = language ?: result.language
            )
        )
        sourceSegmentManager.onTranscriptionSaved(
            sourceId = recordingFileName,
            transcriptText = result.formattedText,
            engine = result.engine,
            language = language ?: result.language,
            segments = result.segments
        )
    }

    fun stopTranscription() {
        transcriptionCancelled = true
        runCatching { whisperBridge.cancelTranscription() }
        transcriptionJob?.cancel()
        _isTranscribing.value = false
    }

    fun saveTranscriptionAsNote() {
        val text = _transcribedText.value
        if (text.isBlank()) return
        val recordingFileName = _activeTranscriptionRecording.value?.fileName
        val lang = transcriptionLanguage.value
        scope.launch(Dispatchers.IO) {
            val sidecar = recordingFileName?.let { sidecarStore.load(it) }
            val engineTag = sidecar?.engine ?: lastTranscriptionEngine
            val fileTag = when (engineTag) {
                "deepgram" -> "deepgram"
                "whisper_npu" -> "whisper_npu"
                else -> "whisper"
            }
            val dateStr = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())
            val fileName = "Note_${fileTag}_$dateStr.txt"
            noteRepository.saveNote(fileName, text)
            // Only index audio segments if the sidecar wasn't already persisted/indexed.
            if (recordingFileName != null && sidecar == null) {
                sourceSegmentManager.onTranscriptionSaved(
                    sourceId = recordingFileName,
                    transcriptText = text,
                    engine = engineTag,
                    language = lang,
                    segments = lastTranscriptionSegments
                )
            }
            _transcribedText.value = ""
            _activeTranscriptionRecording.value = null
            lastTranscriptionSegments = emptyList()
            scheduleAutoSync()
            NoteFlowWidget.notifyNotesChanged(application)
        }
    }

    fun renameRecording(recording: AudioRecording, newTitle: String) {
        scope.launch(Dispatchers.IO) {
            val renamed = recordingRepository.renameRecording(recording.fileName, newTitle)
            if (!renamed) {
                withContext(Dispatchers.Main) {
                    errorMessage.value = "Could not rename recording. Name may already exist or be invalid."
                }
                return@launch
            }
            if (_activeTranscriptionRecording.value?.fileName == recording.fileName) {
                val trimmed = newTitle.trim()
                val newName = if (trimmed.endsWith(".wav")) trimmed else "$trimmed.wav"
                _activeTranscriptionRecording.value = _activeTranscriptionRecording.value?.copy(fileName = newName)
            }
            scheduleAutoSync()
        }
    }

    private suspend fun translateTextLocally(text: String, sourceLangCode: String, targetLangCode: String): String {
        return try {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceLangCode)
                .setTargetLanguage(targetLangCode)
                .build()
            val translator = Translation.getClient(options)
            val conditions = DownloadConditions.Builder().build()
            try {
                translator.downloadModelIfNeeded(conditions).await()
                translator.translate(text).await()
            } catch (e: Exception) {
                "[Translation Error: ${e.message}]"
            } finally {
                translator.close()
            }
        } catch (e: Exception) {
            "[Translation Error: ${e.message}]"
        }
    }

    fun generateExecutiveMinutesAsNote(recording: AudioRecording, onSaved: (String) -> Unit = {}) {
        val text = _transcribedText.value
        if (text.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val sidecar = sidecarStore.load(recording.fileName)
            val segments = sidecar?.segments?.takeIf { it.isNotEmpty() } ?: lastTranscriptionSegments
            val displayDate = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault()).format(Date())
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())
            val minutesMarkdown = com.noteflowai.app.data.export.ExecutiveNoteExporter.formatMeetingMinutes(
                recordingFileName = recording.fileName,
                transcriptText = text,
                segments = segments,
                generatedDate = displayDate
            )
            val stem = recording.fileName.removeSuffix(".wav").replace(Regex("[^A-Za-z0-9_-]"), "_").take(40)
            val fileName = "Minutes_${stem}_$stamp.txt"
            noteRepository.saveNote(fileName, minutesMarkdown, category = "Meetings")
            scheduleAutoSync()
            NoteFlowWidget.notifyNotesChanged(application)
            withContext(Dispatchers.Main) { onSaved(NoteRepository.toJsonNoteFileName(fileName)) }
        }
    }

    fun clearTranscriptionIfMatches(fileName: String) {
        if (_activeTranscriptionRecording.value?.fileName == fileName) {
            _activeTranscriptionRecording.value = null
            _transcribedText.value = ""
            lastTranscriptionSegments = emptyList()
            _transcriptionSegments.value = emptyList()
        }
    }

    fun release() {
        audioFocusManager.abandonFocus()
        recordingJob?.cancel()
        transcriptionCancelled = true
        runCatching { whisperBridge.cancelTranscription() }
        transcriptionJob?.cancel()
        timerJob?.cancel()
        stopPlayback()
        transcriptionExecutor.shutdownNow()
    }
}
