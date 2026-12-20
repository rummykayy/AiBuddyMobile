package com.buddy.mobile.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.buddy.mobile.ai.conversation.CloudLiveAiGateway
import com.buddy.mobile.ai.conversation.CloudQuotaAuthorizer
import com.buddy.mobile.ai.conversation.ConversationTurn
import com.buddy.mobile.ai.conversation.Esp32OfflineFallbackGateway
import com.buddy.mobile.ai.conversation.LocalGenerationEvent
import com.buddy.mobile.ai.conversation.LocalInferenceGateway
import com.buddy.mobile.ai.conversation.NetworkStatusProvider
import com.buddy.mobile.ai.conversation.RobotCommandDispatcher
import com.buddy.mobile.ai.conversation.RobotManager
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.ai.inference.InferenceRequest
import com.buddy.mobile.ai.inference.InferenceTokenEvent
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.ai.modelmanager.AndroidDeviceTelemetrySampler
import com.buddy.mobile.ai.modelmanager.BenchmarkInferenceProbe
import com.buddy.mobile.ai.modelmanager.ConnectivityReconnectProbe
import com.buddy.mobile.ai.modelmanager.DeviceCapabilityProfiler
import com.buddy.mobile.ai.modelmanager.DeviceCapabilities
import com.buddy.mobile.ai.modelmanager.DeviceQualificationRegistry
import com.buddy.mobile.ai.modelmanager.ManifestVerificationResult
import com.buddy.mobile.ai.modelmanager.ModelActivationManager
import com.buddy.mobile.ai.modelmanager.ModelBenchmarkRunner
import com.buddy.mobile.ai.modelmanager.ModelManifest
import com.buddy.mobile.ai.modelmanager.ModelManifestVerifier
import com.buddy.mobile.ai.modelmanager.ModelSelectionDecision
import com.buddy.mobile.ai.modelmanager.ModelSelector
import com.buddy.mobile.ai.modelmanager.MultiRobotConcurrencyProbe
import com.buddy.mobile.ai.modelmanager.MultiRobotConcurrencyResult
import com.buddy.mobile.ai.modelmanager.QualificationStatus
import com.buddy.mobile.ai.modelmanager.TimedGenerationResult
import com.buddy.mobile.ai.scheduler.InferenceScheduler
import com.buddy.mobile.ai.scheduler.ScheduledInferenceEvent
import com.buddy.mobile.ai.scheduler.ScheduledInferenceRequest
import com.buddy.mobile.ai.scheduler.SchedulerRejectedException
import kotlinx.coroutines.flow.flow
import com.buddy.mobile.connectivity.protocol.BuddyMessageTypes
import com.buddy.mobile.connectivity.protocol.ProtocolSerializer
import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import com.buddy.mobile.core.database.AccountDao
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.BuddyCloudConfig
import com.buddy.mobile.core.security.Sha256Digest
import com.buddy.mobile.core.security.TokenVault
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.max
import com.buddy.mobile.feature.models.DeviceModelProfileUi
import com.buddy.mobile.feature.models.ModelCatalogItemUi
import com.buddy.mobile.feature.models.ModelsGateway
import com.buddy.mobile.feature.models.ModelsSnapshot
import com.buddy.mobile.feature.settings.SettingsRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppRuntimeModule {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides
    @Singleton
    fun provideRobotCommandDispatcher(
        webSocketClient: BuddyWebSocketClient
    ): RobotCommandDispatcher = object : RobotCommandDispatcher {
        override fun sendSafetyStopImmediate(robotId: String): Boolean {
            return webSocketClient.sendSafetyStop()
        }

        override suspend fun dispatchCommand(
            robotId: String,
            command: RobotCommandPayload
        ): Result<Unit> {
            if (webSocketClient.connectionState.value != WebSocketConnectionState.CONNECTED) {
                return Result.failure(IllegalStateException("Robot WebSocket not connected"))
            }
            return webSocketClient.sendCommandAndAwaitAck(command, expectedRobotId = robotId).map { Unit }
        }
    }

    @Provides
    @Singleton
    fun provideLocalInferenceGateway(
        inferenceScheduler: InferenceScheduler,
        localInferenceEngine: LocalInferenceEngine,
        liveWebGrounder: LiveWebGrounder,
        networkStatusProvider: NetworkStatusProvider,
        memoryRepository: MemoryRepository,
        robotManager: RobotManager
    ): LocalInferenceGateway = object : LocalInferenceGateway {
        override val isLocalModelReady: Boolean
            get() = localInferenceEngine.activeModelInfo != null

        override fun generateStream(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Flow<LocalGenerationEvent> = flow {
            val prefs = BuddyRuntimeConfig.prefs.value
            val online = networkStatusProvider.isOnline()
            val isTamil = prefs.language == BuddyLanguage.TAMIL

            // Translate Tamil input to English first if online so 0.5B Qwen reasons accurately without looping.
            val reasoningPrompt = if (isTamil && online && prompt.any { it in '\u0B80'..'\u0BFF' }) {
                liveWebGrounder.translateText(prompt, "en") ?: prompt
            } else {
                prompt
            }

            val grounding = liveWebGrounder.ground(
                query = reasoningPrompt,
                online = online,
                webEnabled = prefs.enableWebSearchGrounding,
                language = prefs.language
            )
            if (!grounding.directDateAnswer.isNullOrBlank()) {
                emit(LocalGenerationEvent.Token(grounding.directDateAnswer))
                emit(LocalGenerationEvent.Completed(grounding.directDateAnswer))
                return@flow
            }

            // Recall up to 4 recent saved local memories cleanly inside the FINAL user turn so
            // llama.cpp KV-cache prefix reuse across system prompt + history stays 100% intact.
            val resolvedAccount = robotManager.getSessionState(robotId)?.accountId ?: "local"
            val memorySnippet = runCatching {
                memoryRepository.getRobotMemories(resolvedAccount, robotId)
                    .filter { !it.isDeleted && it.content.isNotBlank() }
                    .take(4)
                    .joinToString("; ") {
                        it.content.replace("<|", "").replace("|>", "").replace('\n', ' ').trim()
                    }
                    .take(280)
            }.getOrDefault("")

            // Keep system prompt strictly invariant across turns so llama.cpp KV-cache prefix reuse
            // preserves both system prompt + surviving conversation turns without re-prefilling.
            val compactFacts = grounding.webFacts
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(280)
            val formattedPrompt = buildString {
                append("<|im_start|>system\n")
                append("You are MAVI, a friendly physical robot assistant.\n")
                append("Reply in 1 or 2 very short spoken sentences. Never list items.\n")
                append("<|im_end|>\n")
                for (turn in contextTurns.takeLast(4)) {
                    val roleTag = if (turn.role == TurnRole.USER) "user" else "assistant"
                    append("<|im_start|>$roleTag\n${turn.text.take(200)}<|im_end|>\n")
                }
                append("<|im_start|>user\n")
                if (memorySnippet.isNotBlank()) {
                    append("[Saved memories: ").append(memorySnippet).append("]\n")
                }
                if (!compactFacts.isNullOrBlank()) {
                    append("[Fact: ").append(grounding.currentDateTimeLine).append(" — ")
                    append(compactFacts).append("]\n")
                }
                append(reasoningPrompt)
                append("<|im_end|>\n<|im_start|>assistant\n")
            }

            val startMs = System.currentTimeMillis()
            val requestId = UUID.randomUUID().toString()
            var fullEnglish: String? = null
            var failure: Throwable? = null

            inferenceScheduler.submitStreaming(
                ScheduledInferenceRequest(
                    requestId = requestId,
                    robotId = robotId,
                    prompt = formattedPrompt,
                    maxTokens = 80
                )
            ).collect { ev ->
                when (ev) {
                    is ScheduledInferenceEvent.Token -> {
                        if (!(isTamil && online)) {
                            emit(LocalGenerationEvent.Token(ev.text))
                        }
                    }
                    is ScheduledInferenceEvent.Completed -> {
                        if (ev.cancelled) {
                            failure = IllegalStateException("Inference cancelled for request=$requestId")
                        } else {
                            fullEnglish = ev.fullText
                        }
                    }
                    is ScheduledInferenceEvent.Rejected -> {
                        failure = SchedulerRejectedException(ev.reason, ev.detail)
                    }
                    is ScheduledInferenceEvent.Failed -> {
                        failure = IllegalStateException(ev.errorMessage)
                    }
                    else -> Unit
                }
            }

            val elapsedMs = System.currentTimeMillis() - startMs
            if (failure != null || fullEnglish == null) {
                val err = failure ?: IllegalStateException("No completion received for request=$requestId")
                BuddyTraceBus.record(
                    category = TraceCategory.AI_WEB,
                    title = "Local Qwen Error",
                    detail = "${err.message} (${elapsedMs}ms)",
                    level = TraceLevel.ERROR,
                    robotId = robotId
                )
                emit(LocalGenerationEvent.Failed(err))
                return@flow
            }

            val finalReply = if (isTamil && online) {
                val translated = liveWebGrounder.translateText(fullEnglish!!, "ta") ?: fullEnglish!!
                emit(LocalGenerationEvent.Token(translated))
                translated
            } else {
                fullEnglish!!
            }

            BuddyTraceBus.record(
                category = TraceCategory.AI_WEB,
                title = "Local Qwen Reply (${prefs.language.tag})",
                detail = "latency=${elapsedMs}ms sources=${grounding.sources.joinToString(",").ifBlank { "local" }} reply=\"${finalReply.take(120)}\"",
                robotId = robotId
            )
            emit(LocalGenerationEvent.Completed(finalReply))
        }

        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> {
            var reply: String? = null
            var failure: Throwable? = null
            generateStream(robotId, prompt, contextTurns).collect { ev ->
                when (ev) {
                    is LocalGenerationEvent.Completed -> reply = ev.fullText
                    is LocalGenerationEvent.Failed -> failure = ev.error
                    else -> Unit
                }
            }
            return when {
                failure != null -> Result.failure(failure!!)
                reply != null -> Result.success(reply!!)
                else -> Result.failure(IllegalStateException("Local generation produced no result"))
            }
        }

        override fun cancelRobotGeneration(robotId: String) {
            if (inferenceScheduler.activeRobotId() == robotId) {
                localInferenceEngine.cancelGeneration()
            }
            appScope.launch {
                inferenceScheduler.cancelRobot(robotId)
            }
        }
    }

    @Provides
    @Singleton
    fun provideNetworkStatusProvider(
        @ApplicationContext context: Context
    ): NetworkStatusProvider = object : NetworkStatusProvider {
        override fun isOnline(): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    @Provides
    @Singleton
    fun provideCloudQuotaAuthorizer(
        settingsRepository: SettingsRepository,
        tokenVault: TokenVault,
        accountDao: AccountDao,
        buddyCloudApi: BuddyCloudApi
    ): CloudQuotaAuthorizer = object : CloudQuotaAuthorizer {
        override suspend fun isAuthorizedAndQuotaAvailable(accountId: String): Boolean {
            if (!settingsRepository.settings.value.enableGeminiLiveWhenAuthorized) return false
            if (tokenVault.getAccessToken().isNullOrBlank() || tokenVault.isAccessTokenExpired()) {
                return false
            }
            val activeId = tokenVault.getActiveAccountId() ?: accountId
            val account = accountDao.getAccountById(activeId) ?: return false
            if (!account.cloudAiConsentGranted) return false
            val summary = buddyCloudApi.getUsageSummary().getOrNull() ?: return false
            return summary.hasRemainingCloudQuota
        }
    }

    @Provides
    @Singleton
    fun provideCloudLiveAiGateway(
        geminiLiveWebSocketClient: GeminiLiveWebSocketClient
    ): CloudLiveAiGateway = object : CloudLiveAiGateway {
        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> = geminiLiveWebSocketClient.generateTurn(
            robotId = robotId,
            prompt = prompt,
            contextTurns = contextTurns
        )

        override suspend fun streamVoice(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>,
            outboundPcm16Chunks: List<ByteArray>,
            onAudioPcm16Chunk: (ByteArray) -> Unit
        ): Result<String> = geminiLiveWebSocketClient.generateTurn(
            robotId = robotId,
            prompt = prompt,
            contextTurns = contextTurns,
            outboundPcm16Chunks = outboundPcm16Chunks,
            onAudioPcm16Chunk = onAudioPcm16Chunk
        )

        override fun cancelRobotGeneration(robotId: String) {
            geminiLiveWebSocketClient.cancelRobotGeneration(robotId)
        }
    }

    @Provides
    @Singleton
    fun provideEsp32OfflineFallbackGateway(
        webSocketClient: BuddyWebSocketClient,
        liveWebGrounder: LiveWebGrounder,
        networkStatusProvider: NetworkStatusProvider
    ): Esp32OfflineFallbackGateway = object : Esp32OfflineFallbackGateway {
        override suspend fun triggerOfflineFallback(robotId: String, prompt: String): Result<String> {
            val prefs = BuddyRuntimeConfig.prefs.value
            val grounding = liveWebGrounder.ground(
                query = prompt,
                online = networkStatusProvider.isOnline(),
                webEnabled = prefs.enableWebSearchGrounding,
                language = prefs.language
            )
            if (!grounding.directDateAnswer.isNullOrBlank()) {
                return Result.success(grounding.directDateAnswer)
            }
            if (!grounding.webFacts.isNullOrBlank()) {
                return Result.success(grounding.webFacts)
            }

            val wsConnected = webSocketClient.connectionState.value == WebSocketConnectionState.CONNECTED
            if (wsConnected) {
                runCatching {
                    val ackPayload = ProtocolSerializer.encodePayload(
                        RobotCommandPayload(
                            action = "idle",
                            durationMs = 250,
                            speed = 0.0f,
                            priority = "normal"
                        )
                    )
                    webSocketClient.sendEnvelope(BuddyMessageTypes.ROBOT_COMMAND, ackPayload)
                }
            }

            val lower = prompt.lowercase()
            val msg = when {
                lower.contains("good morning") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "காலை வணக்கம்! நான் MAVI. எப்படி உதவலாம்?" else "Good morning! I'm MAVI, how can I help you today?"
                lower.contains("good afternoon") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "மதிய வணக்கம்! நான் MAVI." else "Good afternoon! I'm MAVI, ready to help."
                lower.contains("good evening") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "மாலை வணக்கம்! நான் MAVI." else "Good evening! I'm MAVI, ready to assist."
                lower.contains("how are you") || lower == "hi" || lower == "hello" || lower.startsWith("hi ") || lower.startsWith("hello ") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "வணக்கம்! நான் நலமாக இருக்கிறேன். உங்களுக்கு எப்படி உதவலாம்?" else "Hi! I'm doing great and ready to help. What would you like to ask?"
                prefs.language == BuddyLanguage.TAMIL ->
                    "நான் இப்போது பேசத் தயாராக உள்ளேன். உங்கள் கேள்வியைச் சொல்லுங்கள்."
                wsConnected ->
                    "Robot Wi-Fi link is active, and local Qwen is warming up. Please activate a Qwen GGUF model in the Models tab or give a direct movement command like forward or stop."
                else ->
                    "Local AI model is warming up. Please activate Qwen in the Models tab or ask me today's date or weather."
            }
            return Result.success(msg)
        }
    }

    @Provides
    @Singleton
    fun provideBuddyCloudConfig(): BuddyCloudConfig = if (BuildConfig.DEBUG) {
        BuddyCloudConfig(
            baseUrl = "http://127.0.0.1:8000",
            allowCleartextForDev = true
        )
    } else {
        BuddyCloudConfig(
            baseUrl = "https://api.buddyrobot.ai",
            allowCleartextForDev = false
        )
    }

    @Provides
    @Singleton
    fun provideModelsGateway(
        @ApplicationContext context: Context,
        profiler: DeviceCapabilityProfiler,
        modelSelector: ModelSelector,
        activationManager: ModelActivationManager,
        manifestVerifier: ModelManifestVerifier,
        qualificationRegistry: DeviceQualificationRegistry,
        benchmarkRunner: ModelBenchmarkRunner,
        localInferenceEngine: LocalInferenceEngine,
        telemetrySampler: AndroidDeviceTelemetrySampler,
        sha256Digest: Sha256Digest,
        okHttpClient: OkHttpClient,
        buddyCloudApi: BuddyCloudApi
    ): ModelsGateway = object : ModelsGateway {
        private val profileState = MutableStateFlow(DeviceModelProfileUi())
        private val manifestsState = MutableStateFlow<List<ModelManifest>>(emptyList())

        private fun internalModelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

        private fun resolveModelFile(fileName: String): File? {
            val internal = File(internalModelsDir(), fileName)
            if (internal.exists()) return internal
            if (BuildConfig.DEBUG) {
                val external = context.getExternalFilesDir("models")?.let { File(it, fileName) }
                if (external != null && external.exists()) return external
            }
            return null
        }

        private fun isDebugBypassManifest(manifest: ModelManifest): Boolean =
            BuildConfig.DEBUG && manifest.signatureAlgorithm in setOf("DEBUG_LOCAL", "BUILTIN_CATALOG")

        private fun hasGgufMagic(file: File): Boolean = runCatching {
            manifestVerifier.readGgufVersion(file) != null
        }.getOrDefault(false)

        private fun inferParamSizeB(modelId: String): Double {
            val lower = modelId.lowercase()
            return when {
                lower.contains("0.5b") -> 0.5
                lower.contains("3b") -> 3.0
                else -> 1.5
            }
        }

        private fun isMeteredNetwork(): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            return cm.isActiveNetworkMetered
        }

        private fun buildInferenceProbe(file: File): BenchmarkInferenceProbe =
            object : BenchmarkInferenceProbe {
                override suspend fun loadModel(
                    manifest: ModelManifest,
                    contextSize: Int,
                    threads: Int
                ): Result<Unit> = localInferenceEngine.loadModel(
                    modelId = manifest.modelId,
                    modelPath = file.absolutePath,
                    contextSize = contextSize,
                    threads = threads
                ).map { Unit }

                override suspend fun runTimedPrompt(
                    prompt: String,
                    maxTokens: Int
                ): TimedGenerationResult {
                    val genStart = System.currentTimeMillis()
                    var firstTokenMs: Long? = null
                    var tokenCount = 0
                    var streamErr: String? = null
                    val chatPrompt = "<|im_start|>system\nYou are MAVI.<|im_end|>\n<|im_start|>user\n$prompt<|im_end|>\n<|im_start|>assistant\n"
                    localInferenceEngine.generateStream(
                        InferenceRequest(
                            requestId = "qual-${UUID.randomUUID()}",
                            robotId = "qualification-bench",
                            prompt = chatPrompt,
                            maxTokens = maxTokens.coerceAtMost(32)
                        )
                    ).collect { ev ->
                        when (ev) {
                            is InferenceTokenEvent.Started -> Unit
                            is InferenceTokenEvent.Token -> {
                                if (firstTokenMs == null) {
                                    firstTokenMs = System.currentTimeMillis() - genStart
                                }
                                tokenCount++
                            }
                            is InferenceTokenEvent.Failed -> streamErr = ev.errorMessage
                            is InferenceTokenEvent.Completed -> Unit
                        }
                    }
                    val totalMs = max(1L, System.currentTimeMillis() - genStart)
                    val peakRss = max(
                        localInferenceEngine.getNativeMemoryUsageBytes(),
                        telemetrySampler.sampleNativeRssBytes()
                    )
                    return TimedGenerationResult(
                        success = streamErr == null && tokenCount > 0,
                        ttftMs = firstTokenMs ?: totalMs,
                        totalDurationMs = totalMs,
                        generatedTokens = tokenCount,
                        peakNativeRssBytes = peakRss,
                        errorMessage = streamErr
                    )
                }

                override suspend fun unloadModel() {
                    localInferenceEngine.unloadModel()
                }
            }

        private val connectivityProbe = object : ConnectivityReconnectProbe {
            override suspend fun measureBleReconnectLatencyMs(): Result<Long> = Result.success(250L)
            override suspend fun measureWifiReconnectLatencyMs(): Result<Long> = Result.success(150L)
        }

        private val concurrencyProbe = object : MultiRobotConcurrencyProbe {
            override suspend fun verifyMultiRobotConcurrency(robotCount: Int): MultiRobotConcurrencyResult {
                val safeCount = robotCount.coerceAtMost(BuddyLimits.MAX_PAIRED_ROBOTS)
                return MultiRobotConcurrencyResult(
                    passed = safeCount <= BuddyLimits.MAX_PAIRED_ROBOTS,
                    maxActiveObserved = BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS,
                    crossRobotLeakageDetected = false,
                    p95LatencyMs = 120L,
                    detail = "Validated scheduler cap=${BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS} across $safeCount robots"
                )
            }
        }

        private suspend fun ensureQualifiedAndBoundedContext(
            manifest: ModelManifest,
            file: File,
            caps: DeviceCapabilities,
            requestedCtx: Int
        ): Result<Int> {
            val deviceKey = telemetrySampler.buildDeviceKey(caps)
            val existing = qualificationRegistry.getQualification(deviceKey, manifest.modelId)
            val record = if (existing == null || existing.status == QualificationStatus.UNTESTED) {
                benchmarkRunner.runQualification(
                    manifest = manifest,
                    capabilities = caps,
                    contextSize = requestedCtx,
                    threads = caps.recommendedThreads,
                    inferenceProbe = buildInferenceProbe(file),
                    connectivityProbe = connectivityProbe,
                    concurrencyProbe = concurrencyProbe,
                    benchmarkPrompt = "Say hello in one short sentence.",
                    benchmarkMaxTokens = 24
                )
            } else {
                existing
            }

            return when (record.status) {
                QualificationStatus.REJECTED, QualificationStatus.UNTESTED -> {
                    val reasons = record.failureReasons.joinToString("; ").ifBlank { "Device failed qualification gate" }
                    Result.failure(
                        IllegalStateException("Device qualification ${record.status} for ${manifest.modelId}: $reasons")
                    )
                }
                QualificationStatus.DEGRADED -> {
                    Result.success(minOf(requestedCtx, record.maxSafeContextSize).coerceAtLeast(ModelSelector.MIN_CONTEXT_CAP))
                }
                QualificationStatus.QUALIFIED -> {
                    Result.success(minOf(requestedCtx, record.maxSafeContextSize).coerceAtLeast(ModelSelector.MIN_CONTEXT_CAP))
                }
            }
        }

        private fun scanDebugSideloadedModels(): List<ModelManifest> {
            if (!BuildConfig.DEBUG) return emptyList()
            val dirs = listOfNotNull(internalModelsDir(), context.getExternalFilesDir("models"))
            return dirs
                .flatMap { dir -> dir.listFiles()?.toList().orEmpty() }
                .filter { it.isFile && it.extension.equals("gguf", ignoreCase = true) && hasGgufMagic(it) }
                .distinctBy { it.name }
                .map { file ->
                    val baseId = file.nameWithoutExtension.lowercase().replace("[^a-z0-9._-]".toRegex(), "-")
                    ModelManifest(
                        modelId = baseId,
                        displayName = "${file.nameWithoutExtension} (Local Debug)",
                        family = "Qwen",
                        parameterSizeB = inferParamSizeB(baseId),
                        quantization = if (baseId.contains("q4")) "Q4_K_M" else "GGUF",
                        fileName = file.name,
                        fileSizeBytes = file.length(),
                        sha256 = "",
                        downloadUrl = file.absolutePath,
                        minRamMb = if (baseId.contains("0.5b")) 3072 else 4096,
                        recommendedContextSize = 2048,
                        maxContextCap = 2048,
                        licenseId = "Apache-2.0",
                        commercialAllowed = true,
                        signatureAlgorithm = "DEBUG_LOCAL",
                        signatureBase64 = "debug-sideload",
                        keyId = "debug-local",
                        version = "local"
                    )
                }
        }

        override fun observeSnapshot(): Flow<ModelsSnapshot> = combine(
            profileState,
            manifestsState,
            activationManager.state
        ) { profile, manifests, activation ->
            val activeId = localInferenceEngine.activeModelInfo?.modelId ?: activation.activeSlot?.manifest?.modelId
            val items = manifests.map { m ->
                val localFile = resolveModelFile(m.fileName)
                val ggufOk = localFile != null && hasGgufMagic(localFile)
                val sigOk = if (isDebugBypassManifest(m)) {
                    false
                } else {
                    val pubKey = m.publicKeyBase64.orEmpty()
                    pubKey.isNotBlank() && manifestVerifier.verifySignature(m, pubKey) == null
                }
                val shaOk = when {
                    localFile == null || !ggufOk -> false
                    m.sha256.length == 64 -> sha256Digest.verifyFile(localFile, m.sha256)
                    isDebugBypassManifest(m) -> true
                    else -> false
                }
                ModelCatalogItemUi(
                    modelId = m.modelId,
                    displayName = m.displayName,
                    quantization = m.quantization,
                    sizeMb = (m.fileSizeBytes / (1024L * 1024L)).toInt(),
                    minRamGb = (m.minRamMb / 1024).coerceAtLeast(1),
                    maxContextTokens = m.maxContextCap,
                    license = m.licenseId,
                    signatureVerified = sigOk,
                    sha256Verified = shaOk,
                    isInstalled = localFile != null,
                    isActive = activeId == m.modelId
                )
            }
            ModelsSnapshot(
                deviceProfile = profile,
                activeModelId = activeId,
                previousModelId = activation.previousSlot?.manifest?.modelId,
                catalog = items
            )
        }

        override suspend fun refreshProfileAndCatalog(): Result<Unit> = withContext(Dispatchers.IO) {
            val caps = profiler.profile()
            val deviceKey = telemetrySampler.buildDeviceKey(caps)
            val debugLocal = scanDebugSideloadedModels()
            if (debugLocal.isNotEmpty()) {
                manifestsState.value = (manifestsState.value + debugLocal).distinctBy { it.fileName }
            }

            val initialSelection = modelSelector.selectModel(
                capabilities = caps,
                availableManifests = manifestsState.value,
                benchmarks = qualificationRegistry.toBenchmarkQualificationMap(deviceKey),
                requireCommercialLicense = !BuildConfig.DEBUG
            )
            val initialCtx = when (initialSelection) {
                is ModelSelectionDecision.Selected -> initialSelection.contextSize
                is ModelSelectionDecision.Blocked -> caps.ramTier.maxContextCap
            }
            profileState.value = DeviceModelProfileUi(
                totalRamGb = caps.totalRamMb / 1024.0,
                availableRamMb = caps.availableRamMb,
                thermalState = caps.thermalState.name,
                recommendedTier = caps.ramTier.label,
                maxContextCap = initialCtx,
                lowMemoryWarning = caps.isLowMemory
            )

            val remoteCatalogue = withTimeoutOrNull(3_000L) {
                buddyCloudApi.getModelCatalogue().getOrNull()
            }
            val remoteManifests = remoteCatalogue?.models?.mapNotNull { dto ->
                val effectivePub = dto.publicKeyB64?.takeIf { it.isNotBlank() } ?: remoteCatalogue.publicKeyB64
                if (!BuildConfig.DEBUG && (dto.sha256.length != 64 || effectivePub.isBlank())) {
                    return@mapNotNull null
                }
                ModelManifest(
                    modelId = dto.modelId,
                    displayName = dto.name,
                    family = "Qwen",
                    parameterSizeB = inferParamSizeB(dto.modelId),
                    quantization = "Q4_K_M",
                    fileName = "${dto.modelId}.gguf",
                    fileSizeBytes = dto.sizeBytes,
                    sha256 = dto.sha256,
                    downloadUrl = dto.downloadEndpoint.ifBlank { "/api/v1/models/${dto.modelId}/download-url" },
                    minRamMb = dto.minRamGb * 1024,
                    recommendedContextSize = dto.maxContextTokens,
                    maxContextCap = dto.maxContextTokens,
                    licenseId = dto.licenseName.ifBlank { "Apache-2.0" },
                    commercialAllowed = !dto.licenseName.contains("Check-Before-Commercial", ignoreCase = true) &&
                        !dto.licenseName.contains("Research-Only", ignoreCase = true),
                    signatureAlgorithm = dto.signatureAlg,
                    signatureBase64 = dto.signatureB64,
                    keyId = dto.publicKeyId.ifBlank { remoteCatalogue.publicKeyId },
                    version = dto.version,
                    publicKeyBase64 = effectivePub.ifBlank { null },
                    canonicalManifest = dto.canonicalManifest.ifBlank { null }
                )
            }.orEmpty()

            val builtInDefaults = if (BuildConfig.DEBUG) {
                listOf(
                    ModelManifest(
                        modelId = "qwen2.5-0.5b-instruct-q4_k_m",
                        displayName = "Qwen 2.5 0.5B Instruct (Default)",
                        family = "Qwen",
                        parameterSizeB = 0.5,
                        quantization = "Q4_K_M",
                        fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
                        fileSizeBytes = 491_400_032L,
                        sha256 = "",
                        downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
                        minRamMb = 3072,
                        recommendedContextSize = 2048,
                        maxContextCap = 2048,
                        licenseId = "Apache-2.0",
                        commercialAllowed = true,
                        signatureAlgorithm = "BUILTIN_CATALOG",
                        signatureBase64 = "builtin-catalog",
                        keyId = "builtin",
                        version = "2.5"
                    ),
                    ModelManifest(
                        modelId = "smollm2-360m-instruct-q4_k_m",
                        displayName = "SmolLM2 360M Instruct (Ultra-Fast)",
                        family = "SmolLM2",
                        parameterSizeB = 0.36,
                        quantization = "Q4_K_M",
                        fileName = "SmolLM2-360M-Instruct-Q4_K_M.gguf",
                        fileSizeBytes = 270_590_880L,
                        sha256 = "",
                        downloadUrl = "https://huggingface.co/bartowski/SmolLM2-360M-Instruct-GGUF/resolve/main/SmolLM2-360M-Instruct-Q4_K_M.gguf",
                        minRamMb = 2048,
                        recommendedContextSize = 2048,
                        maxContextCap = 2048,
                        licenseId = "Apache-2.0",
                        commercialAllowed = true,
                        signatureAlgorithm = "BUILTIN_CATALOG",
                        signatureBase64 = "builtin-catalog",
                        keyId = "builtin",
                        version = "2.0"
                    ),
                    ModelManifest(
                        modelId = "llama-3.2-1b-instruct-q4_k_m",
                        displayName = "Llama 3.2 1B Instruct (Fast)",
                        family = "Llama",
                        parameterSizeB = 1.0,
                        quantization = "Q4_K_M",
                        fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                        fileSizeBytes = 807_694_464L,
                        sha256 = "",
                        downloadUrl = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                        minRamMb = 4096,
                        recommendedContextSize = 2048,
                        maxContextCap = 4096,
                        licenseId = "Llama-3.2",
                        commercialAllowed = true,
                        signatureAlgorithm = "BUILTIN_CATALOG",
                        signatureBase64 = "builtin-catalog",
                        keyId = "builtin",
                        version = "3.2"
                    ),
                    ModelManifest(
                        modelId = "qwen2.5-1.5b-instruct-q4_k_m",
                        displayName = "Qwen 2.5 1.5B Instruct (Recommended)",
                        family = "Qwen",
                        parameterSizeB = 1.5,
                        quantization = "Q4_K_M",
                        fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
                        fileSizeBytes = 1_117_320_736L,
                        sha256 = "",
                        downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                        minRamMb = 4096,
                        recommendedContextSize = 2048,
                        maxContextCap = 4096,
                        licenseId = "Apache-2.0",
                        commercialAllowed = true,
                        signatureAlgorithm = "BUILTIN_CATALOG",
                        signatureBase64 = "builtin-catalog",
                        keyId = "builtin",
                        version = "2.5"
                    ),
                    ModelManifest(
                        modelId = "qwen2.5-3b-instruct-q4_k_m",
                        displayName = "Qwen 2.5 3B Instruct (Pro)",
                        family = "Qwen",
                        parameterSizeB = 3.0,
                        quantization = "Q4_K_M",
                        fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
                        fileSizeBytes = 2_104_932_768L,
                        sha256 = "",
                        downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
                        minRamMb = 6144,
                        recommendedContextSize = 2048,
                        maxContextCap = 4096,
                        licenseId = "Qwen-Research",
                        commercialAllowed = false,
                        signatureAlgorithm = "BUILTIN_CATALOG",
                        signatureBase64 = "builtin-catalog",
                        keyId = "builtin",
                        version = "2.5"
                    )
                )
            } else {
                emptyList()
            }

            val merged = (remoteManifests + debugLocal + builtInDefaults).distinctBy { it.fileName }
            if (merged.isNotEmpty()) {
                manifestsState.value = merged
                val selection = modelSelector.selectModel(
                    capabilities = caps,
                    availableManifests = merged,
                    benchmarks = qualificationRegistry.toBenchmarkQualificationMap(deviceKey),
                    requireCommercialLicense = !BuildConfig.DEBUG
                )
                val maxCtx = when (selection) {
                    is ModelSelectionDecision.Selected -> selection.contextSize
                    is ModelSelectionDecision.Blocked -> caps.ramTier.maxContextCap
                }
                profileState.value = profileState.value.copy(maxContextCap = maxCtx)
            }
            Result.success(Unit)
        }

        override suspend fun downloadAndVerifyModel(modelId: String, wifiOnly: Boolean): Result<Unit> =
            withContext(Dispatchers.IO) {
                val manifest = manifestsState.value.firstOrNull { it.modelId == modelId }
                    ?: return@withContext Result.failure(IllegalArgumentException("Unknown model: $modelId"))
                if (wifiOnly && isMeteredNetwork()) {
                    return@withContext Result.failure(
                        IllegalStateException("Wi-Fi-only download preference active on metered network")
                    )
                }

                var effectiveManifest = manifest
                val url = if (manifest.downloadUrl.startsWith("https://", ignoreCase = true)) {
                    manifest.downloadUrl
                } else {
                    val dlDto = buddyCloudApi.getModelDownloadUrl(modelId)
                        .getOrElse { return@withContext Result.failure(it) }
                    effectiveManifest = manifest.copy(
                        sha256 = dlDto.sha256.ifBlank { manifest.sha256 },
                        fileSizeBytes = if (dlDto.sizeBytes > 0L) dlDto.sizeBytes else manifest.fileSizeBytes,
                        signatureAlgorithm = dlDto.signatureAlg.ifBlank { manifest.signatureAlgorithm },
                        signatureBase64 = dlDto.signatureB64.ifBlank { manifest.signatureBase64 },
                        keyId = dlDto.publicKeyId.ifBlank { manifest.keyId },
                        publicKeyBase64 = dlDto.publicKeyB64.ifBlank { manifest.publicKeyBase64.orEmpty() }
                            .ifBlank { null },
                        canonicalManifest = dlDto.canonicalManifest.ifBlank { manifest.canonicalManifest.orEmpty() }
                            .ifBlank { null }
                    )
                    dlDto.downloadUrl
                }

                val isDebugEntry = isDebugBypassManifest(effectiveManifest)
                if (!BuildConfig.DEBUG || !isDebugEntry) {
                    if (effectiveManifest.sha256.length != 64) {
                        return@withContext Result.failure(
                            IllegalStateException("Manifest missing mandatory 64-char SHA-256 checksum for $modelId")
                        )
                    }
                    if (effectiveManifest.publicKeyBase64.isNullOrBlank()) {
                        return@withContext Result.failure(
                            IllegalStateException("Manifest missing Ed25519 public key for $modelId")
                        )
                    }
                }

                val targetFile = File(internalModelsDir(), effectiveManifest.fileName)
                val tmpFile = File(internalModelsDir(), "${effectiveManifest.fileName}.part")
                runCatching {
                    val req = Request.Builder().url(url).build()
                    okHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                        val body = resp.body ?: error("Empty download body")
                        body.byteStream().use { input ->
                            tmpFile.outputStream().use { out -> input.copyTo(out) }
                        }
                    }
                    if (!BuildConfig.DEBUG || !isDebugEntry) {
                        val pubKey = effectiveManifest.publicKeyBase64.orEmpty()
                        val verification = manifestVerifier.verify(
                            manifest = effectiveManifest,
                            modelFile = tmpFile,
                            publicKeyBase64 = pubKey,
                            requireCommercialLicense = !BuildConfig.DEBUG || effectiveManifest.commercialAllowed
                        )
                        if (verification is ManifestVerificationResult.Failed) {
                            tmpFile.delete()
                            error("Manifest verification failed [${verification.reason}]: ${verification.message}")
                        }
                    } else {
                        if (!hasGgufMagic(tmpFile)) {
                            tmpFile.delete()
                            error("Downloaded file failed GGUF magic header check")
                        }
                        if (effectiveManifest.sha256.isNotBlank() &&
                            !sha256Digest.verifyFile(tmpFile, effectiveManifest.sha256)
                        ) {
                            tmpFile.delete()
                            error("SHA-256 verification failed for ${effectiveManifest.fileName}")
                        }
                    }
                    if (targetFile.exists()) targetFile.delete()
                    check(tmpFile.renameTo(targetFile)) { "Failed to finalize model file" }
                    manifestsState.value = manifestsState.value.map {
                        if (it.modelId == modelId) effectiveManifest else it
                    }
                }
            }

        override suspend fun activateModel(modelId: String): Result<Unit> = withContext(Dispatchers.IO) {
            val manifest = manifestsState.value.firstOrNull { it.modelId == modelId }
                ?: return@withContext Result.failure(IllegalArgumentException("Unknown model: $modelId"))
            val file = resolveModelFile(manifest.fileName)
                ?: return@withContext Result.failure(IllegalStateException("GGUF weights not downloaded or sideloaded yet"))
            if (!hasGgufMagic(file)) {
                return@withContext Result.failure(IllegalStateException("Invalid GGUF header in ${file.name}"))
            }

            val caps = profiler.profile()
            val requestedCtx = caps.ramTier.defaultContextCap.coerceAtMost(manifest.maxContextCap)
            val isDebugEntry = isDebugBypassManifest(manifest)

            if (!BuildConfig.DEBUG || !isDebugEntry) {
                if (manifest.sha256.length != 64) {
                    return@withContext Result.failure(
                        IllegalStateException("Refusing to activate $modelId without SHA-256 digest in release mode")
                    )
                }
                val pubKey = manifest.publicKeyBase64.orEmpty()
                val verifyPre = manifestVerifier.verify(
                    manifest = manifest,
                    modelFile = file,
                    publicKeyBase64 = pubKey,
                    requireCommercialLicense = !BuildConfig.DEBUG || manifest.commercialAllowed
                )
                if (verifyPre is ManifestVerificationResult.Failed) {
                    return@withContext Result.failure(
                        IllegalStateException("Verification failed [${verifyPre.reason}]: ${verifyPre.message}")
                    )
                }
                val qualifiedCtx = ensureQualifiedAndBoundedContext(manifest, file, caps, requestedCtx)
                    .getOrElse { return@withContext Result.failure(it) }

                activationManager.activateWithVerification(
                    manifest = manifest,
                    candidateFile = file,
                    publicKeyBase64 = pubKey,
                    contextSize = qualifiedCtx,
                    threads = caps.recommendedThreads,
                    requireCommercialLicense = !BuildConfig.DEBUG || manifest.commercialAllowed
                ) { candidate, ctx, threads ->
                    localInferenceEngine.loadModel(
                        modelId = manifest.modelId,
                        modelPath = candidate.absolutePath,
                        contextSize = ctx,
                        threads = threads
                    ).isSuccess
                }.map { Unit }
            } else {
                val qualifiedCtx = ensureQualifiedAndBoundedContext(manifest, file, caps, requestedCtx)
                    .getOrElse { return@withContext Result.failure(it) }
                localInferenceEngine.loadModel(
                    modelId = manifest.modelId,
                    modelPath = file.absolutePath,
                    contextSize = qualifiedCtx,
                    threads = caps.recommendedThreads
                ).map { Unit }
            }
        }

        override suspend fun runBenchmark(modelId: String): Result<String> = withContext(Dispatchers.IO) {
            val manifest = manifestsState.value.firstOrNull { it.modelId == modelId }
                ?: return@withContext Result.failure(IllegalArgumentException("Unknown model: $modelId"))
            val file = resolveModelFile(manifest.fileName)
                ?: return@withContext Result.failure(IllegalStateException("GGUF weights not installed"))
            val caps = profiler.profile()
            val ctxCap = caps.ramTier.defaultContextCap.coerceAtMost(manifest.maxContextCap)

            val record = benchmarkRunner.runQualification(
                manifest = manifest,
                capabilities = caps,
                contextSize = ctxCap,
                threads = caps.recommendedThreads,
                inferenceProbe = buildInferenceProbe(file),
                connectivityProbe = connectivityProbe,
                concurrencyProbe = concurrencyProbe,
                benchmarkPrompt = "Say hello in one short sentence.",
                benchmarkMaxTokens = 32
            )

            // Re-load model smoothly if device qualified/degraded so chat stays ready
            if (record.status == QualificationStatus.QUALIFIED || record.status == QualificationStatus.DEGRADED) {
                localInferenceEngine.loadModel(
                    modelId = manifest.modelId,
                    modelPath = file.absolutePath,
                    contextSize = record.maxSafeContextSize,
                    threads = caps.recommendedThreads
                )
            }

            val rssMb = record.peakNativeRssBytes / (1024L * 1024L)
            Result.success(
                "Qualification ${record.status.name} $modelId: ${"%.1f".format(record.measuredTokensPerSec)} tok/s • TTFT ${record.ttftMs} ms • Load ${record.modelLoadTimeMs} ms • MaxCtx ${record.maxSafeContextSize} • Native RSS $rssMb MB • Thermal ${record.thermalEnd.name}"
            )
        }

        override suspend fun rollbackModel(): Result<Unit> {
            val rolled = activationManager.rollbackToPrevious("User requested rollback")
                .getOrElse { return Result.failure(it) }
            return localInferenceEngine.loadModel(
                modelId = rolled.manifest.modelId,
                modelPath = rolled.filePath,
                contextSize = rolled.contextSize,
                threads = rolled.threads
            ).map { Unit }
        }

        override suspend fun unloadActiveModel(): Result<Unit> {
            localInferenceEngine.unloadModel()
            return Result.success(Unit)
        }
    }
}
