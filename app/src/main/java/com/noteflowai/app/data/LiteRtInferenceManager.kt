package com.noteflowai.app.data

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo as LiteRtModelInfo
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.noteflowai.app.data.chat.OfflineRagPromptBuilder
import com.noteflowai.app.data.llm.AvailableModels
import com.noteflowai.app.data.llm.DeviceRamTier
import com.noteflowai.app.data.llm.LlmConfig
import com.noteflowai.app.data.llm.LocalMediaAttachment
import com.noteflowai.app.data.llm.LocalMultimodalHelper
import com.noteflowai.app.data.llm.ModelId
import com.noteflowai.app.data.llm.ModelInfo
import com.noteflowai.app.data.settings.SettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap

/**
 * High-performance on-device LLM inference manager powered by Google AI Edge (LiteRT-LM).
 *
 * Key Architectural Properties:
 * 1. Hardware Acceleration with Automatic Safe Fallback:
 *    - Primary: Backend.GPU() leveraging mobile GPU/NPU delegates.
 *    - Fallback: Backend.CPU() via XNNPACK if device drivers or shader compilation fail.
 * 2. Context Window Clamped to 4,096 tokens to bound KV-cache memory (~120 MB),
 *    preventing Android Low Memory Killer (LMKD) terminations on 4GB RAM devices.
 * 3. Real-time token delta streaming Flow<String> with coroutine cancellation support.
 */
class LiteRtInferenceManager(private val context: Context) {

    companion object {
        private const val TAG = "LiteRtInference"
        private const val MODEL_DIR = "llm_models"
        private const val MAX_NUM_TOKENS = 4096 // Bounded KV-cache

        @Volatile
        private var INSTANCE: LiteRtInferenceManager? = null

        fun getInstance(context: Context): LiteRtInferenceManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: LiteRtInferenceManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val modelsDir = File(context.filesDir, MODEL_DIR).also { it.mkdirs() }
    private val settingsManager = SettingsManager.getInstance(context)
    private val mutex = Mutex()
    private val loadMutex = Mutex()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isModelReady = MutableStateFlow(false)
    val isModelReady: StateFlow<Boolean> = _isModelReady.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _downloadingModelId = MutableStateFlow<String?>(null)
    val downloadingModelId: StateFlow<String?> = _downloadingModelId.asStateFlow()

    private val _downloadedModels = MutableStateFlow<Set<String>>(emptySet())
    val downloadedModels: StateFlow<Set<String>> = _downloadedModels.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _activeBackend = MutableStateFlow("None")
    val activeBackend: StateFlow<String> = _activeBackend.asStateFlow()

    @Volatile
    private var engine: Engine? = null

    private data class CachedConversation(
        val sessionKey: String,
        val modelId: String,
        val systemHash: String,
        val topK: Int,
        val topP: Float,
        val temperature: Float,
        val conversation: Conversation,
        val committedTurns: List<OfflineRagPromptBuilder.LocalChatTurn>,
        val cumulativeChars: Int
    )

    @Volatile
    private var activeConversation: Conversation? = null

    @Volatile
    private var cachedConversation: CachedConversation? = null

    fun resetSession(sessionKey: String? = null) {
        val cached = cachedConversation ?: return
        if (sessionKey == null || cached.sessionKey == sessionKey) {
            cachedConversation = null
            runCatching { cached.conversation.close() }
            if (activeConversation === cached.conversation) {
                activeConversation = null
            }
        }
    }

    private fun hashSystem(text: String?): String {
        val src = text.orEmpty()
        val md = MessageDigest.getInstance("MD5")
        return md.digest(src.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Volatile
    private var currentlyLoadedModelId: String? = null

    @Volatile
    private var gpuDisabledByRuntimeError: Boolean = false

    @Volatile
    private var loadedModelSupportsThinking: Boolean = false

    @Volatile
    private var loadedModelSupportsVision: Boolean = false

    @Volatile
    private var loadedModelSupportsAudio: Boolean = false

    val activeModelSupportsVision: Boolean
        get() = loadedModelSupportsVision

    val activeModelSupportsAudio: Boolean
        get() = loadedModelSupportsAudio

    private val litertCacheDir: File by lazy {
        File(context.cacheDir, "litert_lm_cache").also { it.mkdirs() }
    }

    // Response cache: MD5(prompt+params) -> result (LRU, 50 entries)
    private val responseCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > 50
        }
    }

    init {
        Thread { refreshDownloadedModels() }.start()
    }

    fun refreshDownloadedModels() {
        val downloaded = mutableSetOf<String>()
        for (model in AvailableModels.ALL) {
            val file = File(modelsDir, model.fileName)
            if (file.exists() && file.length() > 1_000_000) {
                downloaded.add(model.id.id)
            }
        }
        _downloadedModels.value = downloaded
        val activeId = settingsManager.localLlmModelIdBlocking
        _isModelReady.value = isModelDownloaded(ModelId.fromId(activeId))
    }

    fun isModelDownloaded(modelId: ModelId): Boolean {
        val info = AvailableModels.get(modelId)
        val file = File(modelsDir, info.fileName)
        return file.exists() && file.length() > 1_000_000
    }

    fun getModelPath(modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking)): String? {
        val info = AvailableModels.get(modelId)
        val file = File(modelsDir, info.fileName)
        return if (file.exists() && file.length() > 1_000_000) file.absolutePath else null
    }

    /**
     * Wait for model loading to finish with a timeout.
     * Returns true if the model is ready, false if timed out or failed.
     */
    suspend fun awaitReady(timeoutMs: Long = 30_000L): Boolean {
        if (!_isLoading.value) return _isModelReady.value
        return try {
            withTimeoutOrNull(timeoutMs) {
                _isLoading.first { !it }
                _isModelReady.value
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun loadModel(
        modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking)
    ): Boolean = loadMutex.withLock {
        withContext(Dispatchers.IO) {
            val path = getModelPath(modelId)
            if (path == null) {
                Log.e(TAG, "Model file not found for ${modelId.id}")
                return@withContext false
            }

            if (currentlyLoadedModelId == modelId.id && engine?.isInitialized() == true) {
                return@withContext true
            }

            _isLoading.value = true
            try {
                freeInternal()

                var candidateEngine: Engine? = null
                var initializedBackend = "None"

                val modelInfo = AvailableModels.get(modelId)
                val deviceTier = DeviceRamTier.detect(context)
                val llmConfig = LlmConfig.forDevice(modelId, deviceTier)
                val engineMaxNumTokens = llmConfig.contextSize.coerceIn(1024, MAX_NUM_TOKENS)

                // Probe compiled modalities and supported backends before EngineConfig creation
                var probedVision = modelInfo.supportsVision
                var probedAudio = modelInfo.supportsAudio
                var visionBackends: List<BackendType> = emptyList()
                var audioBackends: List<BackendType> = emptyList()
                var probedThinking = false
                runCatching {
                    LiteRtModelInfo.from(path).use { info ->
                        val mods = info.inputModalities()
                        probedVision = mods.vision
                        probedAudio = mods.audio
                        if (probedVision) visionBackends = info.supportedBackends(Modality.VISION)
                        if (probedAudio) audioBackends = info.supportedBackends(Modality.AUDIO)
                        probedThinking = (info as? LiteRtModelInfo.Llm)?.supportsThinking() == true
                    }
                }
                var effVision = false
                var effAudio = false

                // Stage 1: Try GPU / NPU hardware acceleration unless model requires CPU
                // (e.g. Qwen 3.5 GatedDeltaNet overflows in mobile OpenCL FP16)
                if (!modelInfo.preferCpuBackend && !gpuDisabledByRuntimeError) {
                    var gpuEngine: Engine? = null
                    try {
                        val (gpuVision, gpuAudio) = LocalMultimodalHelper.resolveModalityBackends(
                            useGpuForText = true,
                            supportsVision = probedVision,
                            supportsAudio = probedAudio,
                            visionBackends = visionBackends,
                            audioBackends = audioBackends
                        )
                        Log.i(
                            TAG,
                            "Attempting LiteRT-LM GPU backend initialization (maxNumTokens=$engineMaxNumTokens, " +
                                "vision=${gpuVision != null}, audio=${gpuAudio != null}): $path"
                        )
                        val gpuConfig = EngineConfig(
                            modelPath = path,
                            backend = Backend.GPU(),
                            visionBackend = gpuVision,
                            audioBackend = gpuAudio,
                            maxNumTokens = engineMaxNumTokens,
                            maxNumImages = if (gpuVision != null) 1 else null,
                            cacheDir = litertCacheDir.absolutePath
                        )
                        gpuEngine = Engine(gpuConfig)
                        gpuEngine.initialize()
                        candidateEngine = gpuEngine
                        initializedBackend = "GPU (Accelerated)"
                        effVision = gpuVision != null
                        effAudio = gpuAudio != null
                        Log.i(TAG, "LiteRT-LM GPU backend initialized successfully")
                    } catch (gpuError: Throwable) {
                        try { gpuEngine?.close() } catch (_: Throwable) {}
                        gpuDisabledByRuntimeError = true
                        Log.w(
                            TAG,
                            "GPU backend initialization failed (${gpuError.message}). Initiating fallback to CPU (XNNPACK)..."
                        )
                    }
                }

                // Stage 2: Fallback to universal CPU (XNNPACK) with multimodal backends if supported
                if (candidateEngine == null) {
                    val (cpuVision, cpuAudio) = LocalMultimodalHelper.resolveModalityBackends(
                        useGpuForText = false,
                        supportsVision = probedVision,
                        supportsAudio = probedAudio,
                        visionBackends = visionBackends,
                        audioBackends = audioBackends
                    )
                    var cpuEngine: Engine? = null
                    try {
                        Log.i(
                            TAG,
                            "Attempting LiteRT-LM CPU backend initialization (maxNumTokens=$engineMaxNumTokens, " +
                                "vision=${cpuVision != null}, audio=${cpuAudio != null}): $path"
                        )
                        val cpuConfig = EngineConfig(
                            modelPath = path,
                            backend = Backend.CPU(),
                            visionBackend = cpuVision,
                            audioBackend = cpuAudio,
                            maxNumTokens = engineMaxNumTokens,
                            maxNumImages = if (cpuVision != null) 1 else null,
                            cacheDir = litertCacheDir.absolutePath
                        )
                        cpuEngine = Engine(cpuConfig)
                        cpuEngine.initialize()
                        candidateEngine = cpuEngine
                        initializedBackend = "CPU (XNNPACK)"
                        effVision = cpuVision != null
                        effAudio = cpuAudio != null
                        Log.i(TAG, "LiteRT-LM CPU backend initialized successfully")
                    } catch (cpuError: Throwable) {
                        try { cpuEngine?.close() } catch (_: Throwable) {}
                        if (cpuVision != null || cpuAudio != null) {
                            // Stage 3: Text-only CPU safety net so chat never breaks if multimodal delegate fails
                            var textOnlyEngine: Engine? = null
                            try {
                                Log.w(
                                    TAG,
                                    "CPU multimodal init failed (${cpuError.message}). Retrying text-only CPU..."
                                )
                                val textOnlyConfig = EngineConfig(
                                    modelPath = path,
                                    backend = Backend.CPU(),
                                    maxNumTokens = engineMaxNumTokens,
                                    cacheDir = litertCacheDir.absolutePath
                                )
                                textOnlyEngine = Engine(textOnlyConfig)
                                textOnlyEngine.initialize()
                                candidateEngine = textOnlyEngine
                                initializedBackend = "CPU (XNNPACK)"
                                effVision = false
                                effAudio = false
                            } catch (textOnlyError: Throwable) {
                                try { textOnlyEngine?.close() } catch (_: Throwable) {}
                                Log.e(TAG, "LiteRT-LM CPU backend initialization failed: ${textOnlyError.message}", textOnlyError)
                                _activeBackend.value = "Failed"
                                return@withContext false
                            }
                        } else {
                            Log.e(TAG, "LiteRT-LM CPU backend initialization failed: ${cpuError.message}", cpuError)
                            _activeBackend.value = "Failed"
                            return@withContext false
                        }
                    }
                }

                loadedModelSupportsThinking = probedThinking
                loadedModelSupportsVision = effVision
                loadedModelSupportsAudio = effAudio

                engine = candidateEngine
                _activeBackend.value = initializedBackend
                currentlyLoadedModelId = modelId.id
                _isModelReady.value = true
                Log.i(
                    TAG,
                    "LiteRT-LM loaded model ${modelId.id} with backend $initializedBackend " +
                        "(ramTier=${deviceTier.label}, maxNumTokens=$engineMaxNumTokens, " +
                        "supportsThinking=$loadedModelSupportsThinking, vision=$effVision, audio=$effAudio, " +
                        "forceDisableThinking=${modelInfo.forceDisableThinking})"
                )
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Unexpected error loading model: ${e.message}", e)
                false
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * Safely streams conversation output via MessageCallback, forwarding LiteRT-LM 0.20+
     * repetition penalty, output token cap, and optional thinking mode configuration.
     */
    private fun streamConversation(
        conv: Conversation,
        prompt: String,
        maxTokens: Int,
        repeatPenalty: Float,
        frequencyPenalty: Float,
        presencePenalty: Float,
        enableThinking: Boolean?,
        forceDisableThinking: Boolean = false,
        mediaAttachment: LocalMediaAttachment? = null
    ): Flow<String> = callbackFlow {
        try {
            val penaltyConfig = RepetitionPenaltyConfig(
                repetitionPenalty = repeatPenalty,
                presencePenalty = presencePenalty,
                frequencyPenalty = frequencyPenalty
            )
            val resolvedEnableThinking = if (forceDisableThinking) false else enableThinking
            val thinkingConfig = when {
                forceDisableThinking -> ThinkingConfig(enableThinking = false)
                loadedModelSupportsThinking && resolvedEnableThinking != null ->
                    ThinkingConfig(enableThinking = resolvedEnableThinking)
                else -> null
            }
            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    val chunk = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                    if (chunk.isNotEmpty()) {
                        trySend(chunk)
                    }
                }

                override fun onDone() {
                    close(null)
                }

                override fun onError(throwable: Throwable) {
                    close(throwable)
                }
            }
            if (mediaAttachment != null) {
                val contents = LocalMultimodalHelper.buildContents(
                    prompt = LocalMultimodalHelper.defaultPromptForAttachment(prompt, mediaAttachment),
                    attachment = mediaAttachment
                )
                conv.sendMessageAsync(
                    contents,
                    callback,
                    repetitionPenaltyConfig = penaltyConfig,
                    maxOutputToken = maxTokens.takeIf { it > 0 },
                    thinkingConfig = thinkingConfig
                )
            } else {
                conv.sendMessageAsync(
                    prompt,
                    callback,
                    repetitionPenaltyConfig = penaltyConfig,
                    maxOutputToken = maxTokens.takeIf { it > 0 },
                    thinkingConfig = thinkingConfig
                )
            }
        } catch (e: Throwable) {
            close(e)
        }
        awaitClose {
            // Lifetime managed by caller
        }
    }

    private fun buildConversationConfig(
        samplerConfig: SamplerConfig,
        systemInstruction: String?,
        history: List<OfflineRagPromptBuilder.LocalChatTurn>
    ): ConversationConfig {
        val sysContents = systemInstruction?.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
        val initialMessages = history.mapNotNull { turn ->
            val text = turn.content.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (turn.isModel) Message.model(text) else Message.user(text)
        }
        return ConversationConfig(
            systemInstruction = sysContents,
            initialMessages = initialMessages,
            samplerConfig = samplerConfig
        )
    }

    /**
     * Real-time streaming generation emitting token deltas as they are decoded.
     * Pass [systemInstruction] and [history] so LiteRT-LM applies the active model's
     * native chat template (Gemma, Qwen, Llama) without manual `<start_of_turn>` tags.
     */
    fun generateFlow(
        prompt: String,
        maxTokens: Int = 1280,
        temperature: Float = 0.3f,
        topP: Float = 0.8f,
        topK: Int = 20,
        repeatPenalty: Float = 1.08f,
        frequencyPenalty: Float = 0.0f,
        presencePenalty: Float = 0.0f,
        enableThinking: Boolean? = null,
        modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking),
        systemInstruction: String? = null,
        history: List<OfflineRagPromptBuilder.LocalChatTurn> = emptyList(),
        sessionKey: String? = null,
        mediaAttachment: LocalMediaAttachment? = null
    ): Flow<String> = flow {
        val baseMaxPromptChars = LlmConfig.forContext(modelId, context).maxPromptChars
        val modelMaxPromptChars = if (mediaAttachment != null) {
            (baseMaxPromptChars * 0.65f).toInt().coerceAtLeast(1500)
        } else {
            baseMaxPromptChars
        }
        val safePayload = OfflineRagPromptBuilder.clampConversationPayload(
            OfflineRagPromptBuilder.LocalConversationPayload(
                systemInstruction = systemInstruction,
                history = history,
                prompt = prompt
            ),
            maxChars = modelMaxPromptChars
        )
        val safePrompt = safePayload.prompt
        val safeSystem = safePayload.systemInstruction
        val safeHistory = safePayload.history
        mutex.withLock {
            if (engine == null || currentlyLoadedModelId != modelId.id) {
                val loaded = loadModel(modelId)
                if (!loaded) {
                    emit("Error: Could not load LiteRT-LM model")
                    return@flow
                }
            }

            val currentEngine = engine ?: run {
                emit("Error: Engine not available")
                return@flow
            }

            val activeModelInfo = AvailableModels.get(modelId)
            val forceNoThink = activeModelInfo.forceDisableThinking
            _isGenerating.value = true
            var conv: Conversation? = null
            var reusingCached = false
            var canKeepForReuse = false
            var shouldRetryOnCpu = false
            var samplerConfig: SamplerConfig? = null
            val emittedBuilder = StringBuilder()
            val resolvedTopK = topK.coerceAtLeast(1)
            val resolvedTopP = topP.coerceIn(0.01f, 1.0f)
            val resolvedTemp = temperature.coerceAtLeast(0.01f)
            val sysHash = hashSystem(safeSystem)
            try {
                val resolvedSampler = SamplerConfig(
                    topK = resolvedTopK,
                    topP = resolvedTopP.toDouble(),
                    temperature = resolvedTemp.toDouble(),
                    seed = 0
                )
                samplerConfig = resolvedSampler

                val existingCache = cachedConversation
                if (mediaAttachment == null &&
                    sessionKey != null &&
                    existingCache != null &&
                    existingCache.sessionKey == sessionKey &&
                    existingCache.modelId == modelId.id &&
                    existingCache.systemHash == sysHash &&
                    existingCache.topK == resolvedTopK &&
                    existingCache.topP == resolvedTopP &&
                    existingCache.temperature == resolvedTemp &&
                    existingCache.committedTurns == safeHistory &&
                    (existingCache.cumulativeChars + safePrompt.length) < (modelMaxPromptChars * 0.85f).toInt()
                ) {
                    conv = existingCache.conversation
                    reusingCached = true
                    Log.d(TAG, "Reusing KV-cached LiteRT-LM Conversation for session=$sessionKey (${safeHistory.size} turns)")
                } else {
                    if (existingCache != null && (sessionKey != null || mediaAttachment != null)) {
                        resetSession()
                    }
                    val conversationConfig = buildConversationConfig(
                        samplerConfig = resolvedSampler,
                        systemInstruction = safeSystem,
                        history = safeHistory
                    )
                    conv = currentEngine.createConversation(conversationConfig)
                }
                activeConversation = conv

                var emittedChars = 0
                streamConversation(
                    conv = conv,
                    prompt = safePrompt,
                    maxTokens = maxTokens,
                    repeatPenalty = repeatPenalty,
                    frequencyPenalty = frequencyPenalty,
                    presencePenalty = presencePenalty,
                    enableThinking = enableThinking,
                    forceDisableThinking = forceNoThink,
                    mediaAttachment = mediaAttachment
                ).collect { delta ->
                    emittedChars += delta.length
                    if (sessionKey != null && mediaAttachment == null) emittedBuilder.append(delta)
                    emit(delta)
                }
                if (emittedChars == 0 && _activeBackend.value.contains("GPU")) {
                    Log.w(TAG, "GPU backend emitted 0 chars (possible FP16 NaN collapse). Falling back to CPU (XNNPACK)...")
                    shouldRetryOnCpu = true
                } else if (mediaAttachment == null && sessionKey != null && emittedChars > 0) {
                    val updatedTurns = safeHistory + listOf(
                        OfflineRagPromptBuilder.LocalChatTurn(isModel = false, content = safePrompt),
                        OfflineRagPromptBuilder.LocalChatTurn(isModel = true, content = emittedBuilder.toString())
                    )
                    val prevChars = if (reusingCached) existingCache?.cumulativeChars ?: 0 else (safeSystem?.length ?: 0) + safeHistory.sumOf { it.content.length }
                    cachedConversation = CachedConversation(
                        sessionKey = sessionKey,
                        modelId = modelId.id,
                        systemHash = sysHash,
                        topK = resolvedTopK,
                        topP = resolvedTopP,
                        temperature = resolvedTemp,
                        conversation = conv!!,
                        committedTurns = updatedTurns,
                        cumulativeChars = prevChars + safePrompt.length + emittedChars
                    )
                    canKeepForReuse = true
                }
            } catch (e: CancellationException) {
                Log.d(TAG, "LiteRT-LM stream generation cancelled")
                if (reusingCached) resetSession()
                throw e
            } catch (e: Throwable) {
                if (reusingCached) resetSession()
                Log.e(TAG, "LiteRT-LM stream generation error: ${e.message}", e)
                val errMsg = e.message.orEmpty()
                if (errMsg.contains("Input token ids are too long", ignoreCase = true) ||
                    errMsg.contains("Exceeding the maximum number of tokens", ignoreCase = true)) {
                    Log.w(TAG, "Prompt tokens exceeded LiteRT-LM capacity: $errMsg. Performing emergency clamp retry...")
                    try {
                        val emergencyPayload = OfflineRagPromptBuilder.clampConversationPayload(
                            OfflineRagPromptBuilder.LocalConversationPayload(
                                systemInstruction = safeSystem,
                                history = emptyList(),
                                prompt = safePrompt
                            ),
                            maxChars = if (mediaAttachment != null) 3_000 else 5_000
                        )
                        val emergencyConfig = samplerConfig?.let {
                            buildConversationConfig(it, emergencyPayload.systemInstruction, emptyList())
                        } ?: ConversationConfig(
                            systemInstruction = emergencyPayload.systemInstruction?.let { Contents.of(it) }
                        )
                        val retryConv = currentEngine.createConversation(emergencyConfig)
                        activeConversation = retryConv
                        try {
                            streamConversation(
                                conv = retryConv,
                                prompt = emergencyPayload.prompt,
                                maxTokens = maxTokens,
                                repeatPenalty = repeatPenalty,
                                frequencyPenalty = frequencyPenalty,
                                presencePenalty = presencePenalty,
                                enableThinking = enableThinking,
                                forceDisableThinking = forceNoThink,
                                mediaAttachment = mediaAttachment
                            ).collect { delta ->
                                emit(delta)
                            }
                        } finally {
                            try { retryConv.close() } catch (_: Throwable) {}
                            if (activeConversation === retryConv) activeConversation = null
                        }
                    } catch (retryEx: Throwable) {
                        Log.e(TAG, "Emergency clamp retry failed: ${retryEx.message}", retryEx)
                        emit("Error: Note context was too large for on-device memory. Please ask a more specific question.")
                    }
                } else if (_activeBackend.value.contains("GPU") && (errMsg.contains("OpenCL", ignoreCase = true) || errMsg.contains("backend", ignoreCase = true) || e.javaClass.name.contains("LiteRtLmJniException"))) {
                    Log.w(TAG, "GPU execution failed at runtime (${e.message}). Falling back to CPU (XNNPACK)...")
                    shouldRetryOnCpu = true
                } else {
                    emit("Error: ${e.message}")
                }
            } finally {
                if (!canKeepForReuse) {
                    try {
                        conv?.close()
                    } catch (_: Throwable) {}
                    if (cachedConversation?.conversation === conv) {
                        cachedConversation = null
                    }
                }
                if (activeConversation == conv) {
                    activeConversation = null
                }
            }

            if (shouldRetryOnCpu) {
                gpuDisabledByRuntimeError = true
                freeInternal()
                val loaded = loadModel(modelId)
                if (loaded && engine != null) {
                    var cpuConv: Conversation? = null
                    try {
                        val cpuSampler = SamplerConfig(
                            topK = topK.coerceAtLeast(1),
                            topP = topP.toDouble().coerceIn(0.01, 1.0),
                            temperature = temperature.toDouble().coerceAtLeast(0.01),
                            seed = 0
                        )
                        cpuConv = engine!!.createConversation(
                            buildConversationConfig(cpuSampler, safeSystem, safeHistory)
                        )
                        activeConversation = cpuConv
                        streamConversation(
                            conv = cpuConv,
                            prompt = safePrompt,
                            maxTokens = maxTokens,
                            repeatPenalty = repeatPenalty,
                            frequencyPenalty = frequencyPenalty,
                            presencePenalty = presencePenalty,
                            enableThinking = enableThinking,
                            forceDisableThinking = forceNoThink,
                            mediaAttachment = mediaAttachment
                        ).collect { delta ->
                            emit(delta)
                        }
                    } catch (cpuEx: CancellationException) {
                        throw cpuEx
                    } catch (cpuEx: Throwable) {
                        Log.e(TAG, "CPU fallback generation error: ${cpuEx.message}", cpuEx)
                        emit("Error: ${cpuEx.message}")
                    } finally {
                        try {
                            cpuConv?.close()
                        } catch (_: Throwable) {}
                        if (activeConversation == cpuConv) {
                            activeConversation = null
                        }
                        _isGenerating.value = false
                    }
                } else {
                    emit("Error: CPU fallback failed to initialize")
                    _isGenerating.value = false
                }
            } else {
                _isGenerating.value = false
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun generate(
        prompt: String,
        maxTokens: Int = 1280,
        temperature: Float = 0.3f,
        topP: Float = 0.8f,
        topK: Int = 20,
        repeatPenalty: Float = 1.08f,
        frequencyPenalty: Float = 0.0f,
        presencePenalty: Float = 0.0f,
        enableThinking: Boolean? = null,
        modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking),
        systemInstruction: String? = null,
        history: List<OfflineRagPromptBuilder.LocalChatTurn> = emptyList()
    ): String = withContext(Dispatchers.IO) {
        val cacheKey = if (temperature <= 0.1f) {
            computeCacheKey(
                prompt = prompt,
                systemInstruction = systemInstruction,
                history = history,
                maxTokens = maxTokens,
                temperature = temperature,
                topP = topP,
                topK = topK,
                repeatPenalty = repeatPenalty,
                frequencyPenalty = frequencyPenalty,
                presencePenalty = presencePenalty,
                enableThinking = enableThinking
            )
        } else null

        if (cacheKey != null) {
            val cached = synchronized(responseCache) { responseCache[cacheKey] }
            if (cached != null) {
                Log.i(TAG, "Response cache HIT for prompt (${prompt.length} chars)")
                return@withContext cached
            }
        }

        val sb = StringBuilder()
        val startTime = System.currentTimeMillis()
        try {
            generateFlow(
                prompt = prompt,
                maxTokens = maxTokens,
                temperature = temperature,
                topP = topP,
                topK = topK,
                repeatPenalty = repeatPenalty,
                frequencyPenalty = frequencyPenalty,
                presencePenalty = presencePenalty,
                enableThinking = enableThinking,
                modelId = modelId,
                systemInstruction = systemInstruction,
                history = history
            ).collect { delta ->
                sb.append(delta)
            }

            val result = sb.toString()
            val elapsed = System.currentTimeMillis() - startTime
            val wordCount = result.split(Regex("\\s+")).size
            val wps = if (elapsed > 0 && wordCount > 0) String.format("%.1f", wordCount * 1000.0 / elapsed) else "N/A"
            Log.i(TAG, "LiteRT-LM generated ${result.length} chars, ~$wordCount words in ${elapsed}ms (~$wps wps)")

            if (cacheKey != null && !result.startsWith("Error:") && result.isNotBlank()) {
                synchronized(responseCache) { responseCache[cacheKey] = result }
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "LiteRT-LM generation failed: ${e.message}", e)
            "Error: ${e.message}"
        }
    }

    /**
     * Convenience wrapper for single-turn on-device summarization tasks using current sampling settings.
     */
    suspend fun generateSummaryTurn(
        systemPrompt: String,
        userContent: String,
        maxChars: Int = 6000,
        maxTokens: Int = 1024
    ): String? {
        val clamped = if (userContent.length > maxChars) {
            userContent.take(maxChars) + "\n\n[Truncated]"
        } else {
            userContent
        }
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(150_000L) {
                generate(
                    prompt = clamped,
                    systemInstruction = systemPrompt.takeIf { it.isNotBlank() },
                    maxTokens = maxTokens,
                    temperature = settingsManager.aiTemperature.first(),
                    topP = settingsManager.aiTopP.first(),
                    topK = 40,
                    repeatPenalty = 1.08f,
                    frequencyPenalty = 0.0f,
                    presencePenalty = settingsManager.aiPresencePenalty.first()
                )
            }
        }
    }

    suspend fun downloadModel(
        modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking)
    ) {
        if (_isDownloading.value) return
        _isDownloading.value = true
        _downloadingModelId.value = modelId.id
        _downloadProgress.value = 0f

        val info = AvailableModels.get(modelId)
        withContext(Dispatchers.IO) {
            try {
                val destFile = File(modelsDir, info.fileName)
                val expectedSize = ModelDownloader.getContentLength(info.hfUrl)
                ModelDownloader.download(info.hfUrl, destFile) { bytesRead ->
                    if (expectedSize > 0) {
                        _downloadProgress.value = (bytesRead.toFloat() / expectedSize).coerceIn(0f, 1f)
                    }
                }
                refreshDownloadedModels()
                Log.i(TAG, "Model downloaded: ${destFile.absolutePath} (${destFile.length()} bytes)")
            } catch (e: Exception) {
                Log.e(TAG, "Model download failed for ${modelId.id}", e)
            } finally {
                _isDownloading.value = false
                _downloadingModelId.value = null
            }
        }
    }

    fun deleteModel(modelId: ModelId = ModelId.fromId(settingsManager.localLlmModelIdBlocking)) {
        if (_isGenerating.value) {
            Log.w(TAG, "deleteModel() refused: generation is in progress")
            return
        }
        val info = AvailableModels.get(modelId)
        val modelFile = File(modelsDir, info.fileName)
        if (modelFile.exists()) modelFile.delete()

        if (currentlyLoadedModelId == modelId.id) {
            freeInternal()
        }
        refreshDownloadedModels()
        synchronized(responseCache) { responseCache.clear() }
    }

    fun stop() {
        try {
            activeConversation?.close()
        } catch (_: Throwable) {}
        activeConversation = null
        resetSession()
        _isGenerating.value = false
    }

    fun isEngineLoaded(): Boolean = engine != null

    /**
     * Releases the native LiteRT-LM engine only when no load or generation is active.
     * Safe to invoke from Android onTrimMemory / onLowMemory callbacks.
     */
    fun unloadIfIdle(): Boolean {
        if (_isGenerating.value || _isLoading.value || engine == null) return false
        Log.w(TAG, "Unloading idle LiteRT-LM engine ($currentlyLoadedModelId) due to system memory pressure")
        freeInternal()
        return true
    }

    fun free() {
        freeInternal()
    }

    private fun freeInternal() {
        stop()
        currentlyLoadedModelId = null
        loadedModelSupportsThinking = false
        try {
            engine?.close()
        } catch (_: Throwable) {}
        engine = null
        _activeBackend.value = "None"
        _isModelReady.value = isModelDownloaded(ModelId.fromId(settingsManager.localLlmModelIdBlocking))
    }

    private fun computeCacheKey(
        prompt: String,
        systemInstruction: String?,
        history: List<OfflineRagPromptBuilder.LocalChatTurn>,
        maxTokens: Int, temperature: Float,
        topP: Float, topK: Int, repeatPenalty: Float,
        frequencyPenalty: Float, presencePenalty: Float, enableThinking: Boolean?
    ): String {
        val historyKey = history.joinToString("\u001e") { "${if (it.isModel) "m" else "u"}:${it.content}" }
        val key = "${systemInstruction.orEmpty()}|$historyKey|$prompt|$maxTokens|$temperature|$topP|$topK|$repeatPenalty|$frequencyPenalty|$presencePenalty|$enableThinking"
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(key.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
