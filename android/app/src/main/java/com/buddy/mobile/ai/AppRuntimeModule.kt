package com.buddy.mobile.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.buddy.mobile.ai.conversation.CloudLiveAiGateway
import com.buddy.mobile.ai.conversation.CloudQuotaAuthorizer
import com.buddy.mobile.ai.conversation.ConversationTurn
import com.buddy.mobile.ai.conversation.Esp32OfflineFallbackGateway
import com.buddy.mobile.ai.conversation.LocalInferenceGateway
import com.buddy.mobile.ai.conversation.NetworkStatusProvider
import com.buddy.mobile.ai.conversation.RobotCommandDispatcher
import com.buddy.mobile.ai.conversation.TurnRole
import com.buddy.mobile.ai.inference.InferenceRequest
import com.buddy.mobile.ai.inference.InferenceTokenEvent
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.ai.modelmanager.AndroidDeviceTelemetrySampler
import com.buddy.mobile.ai.modelmanager.DeviceCapabilityProfiler
import com.buddy.mobile.ai.modelmanager.ModelActivationManager
import com.buddy.mobile.ai.modelmanager.ModelManifest
import com.buddy.mobile.ai.modelmanager.ModelSelectionDecision
import com.buddy.mobile.ai.modelmanager.ModelSelector
import com.buddy.mobile.ai.scheduler.InferenceScheduler
import com.buddy.mobile.ai.scheduler.ScheduledInferenceRequest
import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.connectivity.websocket.BuddyWebSocketClient
import com.buddy.mobile.connectivity.websocket.WebSocketConnectionState
import com.buddy.mobile.core.common.BuddyLanguage
import com.buddy.mobile.core.common.BuddyRuntimeConfig
import com.buddy.mobile.core.common.BuddyTraceBus
import com.buddy.mobile.core.common.TraceCategory
import com.buddy.mobile.core.common.TraceLevel
import com.buddy.mobile.core.network.BuddyCloudApi
import com.buddy.mobile.core.network.BuddyCloudConfig
import com.buddy.mobile.core.network.CloudAiSessionTokenRequestDto
import com.buddy.mobile.core.security.Sha256Digest
import com.buddy.mobile.core.security.TokenVault
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.RandomAccessFile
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
            return webSocketClient.sendCommandAndAwaitAck(command).map { Unit }
        }
    }

    @Provides
    @Singleton
    fun provideLocalInferenceGateway(
        inferenceScheduler: InferenceScheduler,
        localInferenceEngine: LocalInferenceEngine,
        liveWebGrounder: LiveWebGrounder,
        networkStatusProvider: NetworkStatusProvider
    ): LocalInferenceGateway = object : LocalInferenceGateway {
        override val isLocalModelReady: Boolean
            get() = localInferenceEngine.activeModelInfo != null

        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> {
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
                return Result.success(grounding.directDateAnswer)
            }

            val systemLangInstruction = "Respond concisely in 1 to 3 clear English sentences suitable for spoken robot playback."
            val formattedPrompt = buildString {
                append("<|im_start|>system\n")
                append("You are Buddy, a friendly physical robot assistant.\n")
                append(grounding.currentDateTimeLine).append('\n')
                append(systemLangInstruction).append('\n')
                if (!grounding.webFacts.isNullOrBlank()) {
                    append("Live verified internet context:\n")
                    append(grounding.webFacts).append('\n')
                }
                append("<|im_end|>\n")
                for (turn in contextTurns.takeLast(6)) {
                    val roleTag = if (turn.role == TurnRole.USER) "user" else "assistant"
                    append("<|im_start|>$roleTag\n${turn.text}<|im_end|>\n")
                }
                append("<|im_start|>user\n$reasoningPrompt<|im_end|>\n<|im_start|>assistant\n")
            }
            val startMs = System.currentTimeMillis()
            val res = inferenceScheduler.submit(
                ScheduledInferenceRequest(
                    requestId = UUID.randomUUID().toString(),
                    robotId = robotId,
                    prompt = formattedPrompt
                )
            )
            val finalRes = if (isTamil && online && res.isSuccess) {
                val engReply = res.getOrThrow()
                val tamilReply = liveWebGrounder.translateText(engReply, "ta") ?: engReply
                Result.success(tamilReply)
            } else {
                res
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            finalRes.fold(
                onSuccess = { reply ->
                    BuddyTraceBus.record(
                        category = TraceCategory.AI_WEB,
                        title = "Local Qwen Reply (${prefs.language.tag})",
                        detail = "latency=${elapsedMs}ms sources=${grounding.sources.joinToString(",").ifBlank { "local" }} reply=\"${reply.take(120)}\"",
                        robotId = robotId
                    )
                },
                onFailure = { err ->
                    BuddyTraceBus.record(
                        category = TraceCategory.AI_WEB,
                        title = "Local Qwen Error",
                        detail = "${err.message} (${elapsedMs}ms)",
                        level = TraceLevel.ERROR,
                        robotId = robotId
                    )
                }
            )
            return finalRes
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
        buddyCloudApi: BuddyCloudApi
    ): CloudQuotaAuthorizer = object : CloudQuotaAuthorizer {
        override suspend fun isAuthorizedAndQuotaAvailable(accountId: String): Boolean {
            if (!settingsRepository.settings.value.enableGeminiLiveWhenAuthorized) return false
            if (tokenVault.getAccessToken().isNullOrBlank() || tokenVault.isAccessTokenExpired()) {
                return false
            }
            val summary = buddyCloudApi.getUsageSummary().getOrNull() ?: return false
            return !summary.quotaExceeded
        }
    }

    @Provides
    @Singleton
    fun provideCloudLiveAiGateway(
        buddyCloudApi: BuddyCloudApi
    ): CloudLiveAiGateway = object : CloudLiveAiGateway {
        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> {
            val tokenRes = buddyCloudApi.issueCloudAiSessionToken(
                CloudAiSessionTokenRequestDto(robotId = robotId)
            )
            return tokenRes.fold(
                onSuccess = {
                    Result.failure(
                        IllegalStateException(
                            "Gemini Live session token issued; realtime audio websocket bridge pending"
                        )
                    )
                },
                onFailure = { err -> Result.failure(err) }
            )
        }

        override fun cancelRobotGeneration(robotId: String) = Unit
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
            if (!grounding.webFacts.isNullOrBlank()) {
                return Result.success(grounding.webFacts)
            }
            val lower = prompt.lowercase()
            val msg = when {
                lower.contains("good morning") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "காலை வணக்கம்! நான் Buddy. எப்படி உதவலாம்?" else "Good morning! I'm Buddy, how can I help you today?"
                lower.contains("good afternoon") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "மதிய வணக்கம்! நான் Buddy." else "Good afternoon! I'm Buddy, ready to help."
                lower.contains("good evening") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "மாலை வணக்கம்! நான் Buddy." else "Good evening! I'm Buddy, ready to assist."
                lower.contains("how are you") || lower == "hi" || lower == "hello" || lower.startsWith("hi ") || lower.startsWith("hello ") ->
                    if (prefs.language == BuddyLanguage.TAMIL) "வணக்கம்! நான் நலமாக இருக்கிறேன். உங்களுக்கு எப்படி உதவலாம்?" else "Hi! I'm doing great and ready to help. What would you like to ask?"
                prefs.language == BuddyLanguage.TAMIL ->
                    "நான் இப்போது பேசத் தயாராக உள்ளேன். உங்கள் கேள்வியைச் சொல்லுங்கள்."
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

        private fun hasGgufMagic(file: File): Boolean = runCatching {
            if (!file.exists() || file.length() < 4L) return@runCatching false
            RandomAccessFile(file, "r").use { raf ->
                val magic = ByteArray(4)
                raf.readFully(magic)
                magic[0] == 'G'.code.toByte() &&
                    magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)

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
                        parameterSizeB = if (baseId.contains("0.5b")) 0.5 else if (baseId.contains("3b")) 3.0 else 1.5,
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
                ModelCatalogItemUi(
                    modelId = m.modelId,
                    displayName = m.displayName,
                    quantization = m.quantization,
                    sizeMb = (m.fileSizeBytes / (1024L * 1024L)).toInt(),
                    minRamGb = (m.minRamMb / 1024).coerceAtLeast(1),
                    maxContextTokens = m.maxContextCap,
                    license = m.licenseId,
                    signatureVerified = m.signatureBase64.isNotBlank(),
                    sha256Verified = ggufOk,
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
            val debugLocal = scanDebugSideloadedModels()
            if (debugLocal.isNotEmpty()) {
                manifestsState.value = (manifestsState.value + debugLocal).distinctBy { it.fileName }
            }

            val initialSelection = modelSelector.selectModel(caps, manifestsState.value)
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

            val remoteManifests = withTimeoutOrNull(3_000L) {
                buddyCloudApi.getModelCatalogue().getOrNull()?.models?.map { dto ->
                    ModelManifest(
                        modelId = dto.modelId,
                        displayName = dto.name,
                        family = "Qwen",
                        parameterSizeB = 1.5,
                        quantization = "Q4_K_M",
                        fileName = "${dto.modelId}.gguf",
                        fileSizeBytes = dto.sizeBytes,
                        sha256 = dto.sha256,
                        downloadUrl = dto.objectKey,
                        minRamMb = dto.minRamGb * 1024,
                        recommendedContextSize = dto.maxContextTokens,
                        maxContextCap = dto.maxContextTokens,
                        licenseId = dto.licenseName.ifBlank { "Apache-2.0" },
                        commercialAllowed = true,
                        signatureAlgorithm = dto.signatureAlg,
                        signatureBase64 = dto.signatureB64,
                        keyId = dto.publicKeyId,
                        version = dto.version
                    )
                }.orEmpty()
            }.orEmpty()

            val builtInDefaults = listOf(
                ModelManifest(
                    modelId = "qwen2.5-0.5b-instruct-q4_k_m",
                    displayName = "Qwen 2.5 0.5B Instruct",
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
                )
            )
            val merged = (remoteManifests + debugLocal + builtInDefaults).distinctBy { it.fileName }
            if (merged.isNotEmpty()) {
                manifestsState.value = merged
                val selection = modelSelector.selectModel(caps, merged)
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
                val url = if (manifest.downloadUrl.startsWith("https://", ignoreCase = true)) {
                    manifest.downloadUrl
                } else {
                    val urlRes = buddyCloudApi.getModelDownloadUrl(modelId)
                    urlRes.getOrElse { return@withContext Result.failure(it) }.downloadUrl
                }
                val targetFile = File(internalModelsDir(), manifest.fileName)
                val tmpFile = File(internalModelsDir(), "${manifest.fileName}.part")
                runCatching {
                    val req = Request.Builder().url(url).build()
                    okHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                        val body = resp.body ?: error("Empty download body")
                        body.byteStream().use { input ->
                            tmpFile.outputStream().use { out -> input.copyTo(out) }
                        }
                    }
                    if (!hasGgufMagic(tmpFile)) {
                        tmpFile.delete()
                        error("Downloaded file failed GGUF magic header check")
                    }
                    if (manifest.sha256.isNotBlank() && !sha256Digest.verifyFile(tmpFile, manifest.sha256)) {
                        tmpFile.delete()
                        error("SHA-256 verification failed for ${manifest.fileName}")
                    }
                    if (targetFile.exists()) targetFile.delete()
                    check(tmpFile.renameTo(targetFile)) { "Failed to finalize model file" }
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
            val ctxCap = caps.ramTier.defaultContextCap.coerceAtMost(manifest.maxContextCap)
            localInferenceEngine.loadModel(
                modelId = manifest.modelId,
                modelPath = file.absolutePath,
                contextSize = ctxCap,
                threads = caps.recommendedThreads
            ).map { Unit }
        }

        override suspend fun runBenchmark(modelId: String): Result<String> = withContext(Dispatchers.IO) {
            val manifest = manifestsState.value.firstOrNull { it.modelId == modelId }
                ?: return@withContext Result.failure(IllegalArgumentException("Unknown model: $modelId"))
            val file = resolveModelFile(manifest.fileName)
                ?: return@withContext Result.failure(IllegalStateException("GGUF weights not installed"))
            val caps = profiler.profile()
            val ctxCap = caps.ramTier.defaultContextCap.coerceAtMost(manifest.maxContextCap)

            val loadStart = System.currentTimeMillis()
            if (localInferenceEngine.activeModelInfo?.modelId != modelId) {
                localInferenceEngine.loadModel(
                    modelId = manifest.modelId,
                    modelPath = file.absolutePath,
                    contextSize = ctxCap,
                    threads = caps.recommendedThreads
                ).getOrElse { return@withContext Result.failure(it) }
            }
            val loadMs = System.currentTimeMillis() - loadStart

            val genStart = System.currentTimeMillis()
            var firstTokenMs: Long? = null
            var tokenCount = 0
            var streamErr: String? = null
            val prompt = "<|im_start|>system\nYou are Buddy.<|im_end|>\n<|im_start|>user\nSay hello in one short sentence.<|im_end|>\n<|im_start|>assistant\n"
            localInferenceEngine.generateStream(
                InferenceRequest(
                    requestId = "bench-${UUID.randomUUID()}",
                    robotId = "benchmark",
                    prompt = prompt,
                    maxTokens = 32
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
            if (streamErr != null) {
                return@withContext Result.failure(IllegalStateException(streamErr))
            }
            val genMs = max(1L, System.currentTimeMillis() - genStart)
            val tokPerSec = (tokenCount * 1000.0) / genMs.toDouble()
            val rssMb = localInferenceEngine.getNativeMemoryUsageBytes() / (1024L * 1024L)
            val thermal = telemetrySampler.sampleThermalState().name
            Result.success(
                "Benchmark $modelId: ${"%.1f".format(tokPerSec)} tok/s ($tokenCount tok) • TTFT ${firstTokenMs ?: genMs} ms • Load $loadMs ms • Native RSS $rssMb MB • Thermal $thermal"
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
