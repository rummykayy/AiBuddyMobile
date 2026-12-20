package com.buddy.mobile.ai.conversation

import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.core.common.AiExecutionMode
import com.buddy.mobile.core.common.AllowlistedRobotAction
import com.buddy.mobile.core.common.BuddyLimits
import com.buddy.mobile.core.database.MemoryCategory
import com.buddy.mobile.core.database.MemoryRecord
import com.buddy.mobile.core.database.MemoryRepository
import com.buddy.mobile.core.database.MemorySyncQueueEntity
import com.buddy.mobile.core.database.PersistedRobotRecord
import com.buddy.mobile.core.database.PersistedTurnRecord
import com.buddy.mobile.core.database.RemoteMemoryChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RobotManagerAndRouterTest {

    private class FakeDispatcher : RobotCommandDispatcher {
        val safetyStops = mutableListOf<String>()
        val commands = mutableListOf<Pair<String, RobotCommandPayload>>()

        override fun sendSafetyStopImmediate(robotId: String): Boolean {
            safetyStops.add(robotId)
            return true
        }

        override suspend fun dispatchCommand(
            robotId: String,
            command: RobotCommandPayload
        ): Result<Unit> {
            commands.add(robotId to command)
            return Result.success(Unit)
        }
    }

    private class FakeLocalGateway(
        override var isLocalModelReady: Boolean = true,
        var shouldFail: Boolean = false,
        var blockOnGate: CompletableDeferred<String>? = null
    ) : LocalInferenceGateway {
        var generateCalls = 0
        val capturedContexts = mutableListOf<Pair<String, List<ConversationTurn>>>()
        val cancelledRobots = mutableListOf<String>()

        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> {
            generateCalls++
            capturedContexts.add(robotId to contextTurns)
            blockOnGate?.let { return Result.success(it.await()) }
            return if (shouldFail) {
                Result.failure(IllegalStateException("Local model OOM"))
            } else {
                Result.success("local-qwen:$prompt")
            }
        }

        override fun cancelRobotGeneration(robotId: String) {
            cancelledRobots.add(robotId)
        }
    }

    private class FakeCloudGateway(
        var shouldFail: Boolean = false
    ) : CloudLiveAiGateway {
        var generateCalls = 0
        val cancelledRobots = mutableListOf<String>()

        override suspend fun generate(
            robotId: String,
            prompt: String,
            contextTurns: List<ConversationTurn>
        ): Result<String> {
            generateCalls++
            return if (shouldFail) {
                Result.failure(IllegalStateException("Gemini network error"))
            } else {
                Result.success("gemini-live:$prompt")
            }
        }

        override fun cancelRobotGeneration(robotId: String) {
            cancelledRobots.add(robotId)
        }
    }

    private class FakeEsp32Fallback(
        var shouldFail: Boolean = false
    ) : Esp32OfflineFallbackGateway {
        var calls = 0
        override suspend fun triggerOfflineFallback(robotId: String, prompt: String): Result<String> {
            calls++
            return if (shouldFail) {
                Result.failure(IllegalStateException("ESP32 offline unreachable"))
            } else {
                Result.success("esp32-offline:$prompt")
            }
        }
    }

    private fun createRouter(
        robotManager: RobotManager = RobotManager(),
        dispatcher: FakeDispatcher = FakeDispatcher(),
        local: FakeLocalGateway = FakeLocalGateway(),
        cloud: FakeCloudGateway = FakeCloudGateway(),
        online: Boolean = true,
        authorizedQuota: Boolean = true,
        esp32: FakeEsp32Fallback = FakeEsp32Fallback()
    ): ConversationRouter {
        return ConversationRouter(
            robotManager = robotManager,
            commandParser = SafetyAndAllowlistCommandParser(),
            commandDispatcher = dispatcher,
            localInferenceGateway = local,
            cloudLiveGateway = cloud,
            networkStatusProvider = object : NetworkStatusProvider {
                override fun isOnline(): Boolean = online
            },
            cloudQuotaAuthorizer = object : CloudQuotaAuthorizer {
                override suspend fun isAuthorizedAndQuotaAvailable(accountId: String): Boolean = authorizedQuota
            },
            complexityClassifier = DefaultQueryComplexityClassifier(),
            esp32OfflineGateway = esp32
        )
    }

    @Test
    fun robotManager_enforcesMaxFivePairedRobotsAndNamespaceIsolation() {
        val manager = RobotManager()
        for (i in 1..BuddyLimits.MAX_PAIRED_ROBOTS) {
            val res = manager.pairRobot("robot-$i", "Buddy $i", accountId = "acct-1")
            assertTrue("Expected robot-$i to pair", res.isSuccess)
        }
        assertEquals(5, manager.robots.value.size)

        // 6th robot must fail
        val sixth = manager.pairRobot("robot-6", "Buddy 6", accountId = "acct-1")
        assertTrue(sixth.isFailure)
        assertEquals(5, manager.robots.value.size)

        // Re-pairing existing robot updates name without exceeding limit
        val update = manager.pairRobot("robot-1", "Buddy Alpha", accountId = "acct-1")
        assertTrue(update.isSuccess)
        assertEquals("Buddy Alpha", manager.getSessionState("robot-1")?.displayName)

        // Namespaces must differ
        assertNotEquals(
            manager.getSessionState("robot-1")?.memoryNamespace,
            manager.getSessionState("robot-2")?.memoryNamespace
        )
    }

    @Test
    fun conversationRouter_isolatesRobotAContextFromRobotB() = runTest {
        val manager = RobotManager()
        manager.pairRobot("robot-A", "Buddy A", "acct-1")
        manager.pairRobot("robot-B", "Buddy B", "acct-1")

        manager.appendContextTurn("robot-B", TurnRole.USER, "Secret Robot B hobby is origami")
        manager.appendContextTurn("robot-B", TurnRole.ASSISTANT, "Noted Robot B origami")
        manager.appendContextTurn("robot-A", TurnRole.USER, "Hello from Robot A")

        val local = FakeLocalGateway()
        val router = createRouter(robotManager = manager, local = local, online = false)

        val result = router.route(ConversationInput("robot-A", "What is my greeting?"))
        assertTrue(result is ConversationRouteResult.AiReply)

        assertEquals(1, local.capturedContexts.size)
        val (routedRobotId, passedTurns) = local.capturedContexts.first()
        assertEquals("robot-A", routedRobotId)
        assertTrue(passedTurns.all { it.robotId == "robot-A" })
        assertFalse(passedTurns.any { it.text.contains("origami") || it.text.contains("Robot B") })
    }

    @Test
    fun conversationRouter_safetyStopBypassesLlmQueueAndCancelsGeneration() = runTest {
        val manager = RobotManager()
        manager.pairRobot("robot-A", "Buddy A")

        val dispatcher = FakeDispatcher()
        // Even if local LLM would block indefinitely on a queued request, STOP must bypass it
        val blockedGate = CompletableDeferred<String>()
        val local = FakeLocalGateway(blockOnGate = blockedGate)
        val cloud = FakeCloudGateway()
        val router = createRouter(
            robotManager = manager,
            dispatcher = dispatcher,
            local = local,
            cloud = cloud,
            online = true
        )

        val res = router.route(ConversationInput("robot-A", "STOP"))
        assertTrue(res is ConversationRouteResult.SafetyCommandExecuted)
        val stopRes = res as ConversationRouteResult.SafetyCommandExecuted
        assertEquals(AllowlistedRobotAction.STOP, stopRes.action)
        assertTrue(stopRes.bypassedLlmQueue)
        assertTrue(stopRes.dispatched)

        assertEquals(0, local.generateCalls)
        assertEquals(0, cloud.generateCalls)
        assertEquals(listOf("robot-A"), dispatcher.safetyStops)
        assertTrue(local.cancelledRobots.contains("robot-A"))
        assertTrue(cloud.cancelledRobots.contains("robot-A"))
        assertTrue(manager.getSessionState("robot-A")?.safetyStopActive == true)
    }

    @Test
    fun conversationRouter_dispatchesAllowlistedMovementDirectly() = runTest {
        val manager = RobotManager()
        manager.pairRobot("robot-A", "Buddy A")
        val dispatcher = FakeDispatcher()
        val local = FakeLocalGateway()
        val router = createRouter(robotManager = manager, dispatcher = dispatcher, local = local)

        val res = router.route(ConversationInput("robot-A", "turn left"))
        assertTrue(res is ConversationRouteResult.AllowlistedCommandExecuted)
        val cmdRes = res as ConversationRouteResult.AllowlistedCommandExecuted
        assertEquals(AllowlistedRobotAction.TURN_LEFT, cmdRes.action)
        assertTrue(cmdRes.dispatched)
        assertEquals(0, local.generateCalls)
        assertEquals("turn_left", dispatcher.commands.first().second.action)

        // Verify natural English & Tamil car voice commands also dispatch directly
        val fwdRes = router.route(ConversationInput("robot-A", "come here")) as ConversationRouteResult.AllowlistedCommandExecuted
        assertEquals(AllowlistedRobotAction.FORWARD, fwdRes.action)

        val tamilFwd = router.route(ConversationInput("robot-A", "முன்னாடி போ")) as ConversationRouteResult.AllowlistedCommandExecuted
        assertEquals(AllowlistedRobotAction.FORWARD, tamilFwd.action)

        val tamilStop = router.route(ConversationInput("robot-A", "நிறுத்து")) as ConversationRouteResult.SafetyCommandExecuted
        assertEquals(AllowlistedRobotAction.STOP, tamilStop.action)
    }

    @Test
    fun conversationRouter_routesComplexOnlineToGeminiAndFallsBackCleanly() = runTest {
        val manager = RobotManager()
        manager.pairRobot("robot-A", "Buddy A")

        // 1) Online + Complex + Authorized -> Gemini Live
        val local1 = FakeLocalGateway()
        val cloud1 = FakeCloudGateway()
        val router1 = createRouter(
            robotManager = manager,
            local = local1,
            cloud = cloud1,
            online = true,
            authorizedQuota = true
        )
        val r1 = router1.route(
            ConversationInput("robot-A", "Explain in detail how photosynthesis works")
        ) as ConversationRouteResult.AiReply
        assertEquals(AiExecutionMode.CLOUD_GEMINI_LIVE, r1.executionMode)
        assertFalse(r1.fallbackUsed)

        // 2) Online + Complex + Unauthorized/No Quota -> Fallback to Local Qwen
        val local2 = FakeLocalGateway()
        val cloud2 = FakeCloudGateway()
        val router2 = createRouter(
            robotManager = manager,
            local = local2,
            cloud = cloud2,
            online = true,
            authorizedQuota = false
        )
        val r2 = router2.route(
            ConversationInput("robot-A", "Explain in detail how quantum computing works")
        ) as ConversationRouteResult.AiReply
        assertEquals(AiExecutionMode.LOCAL_QWEN, r2.executionMode)
        assertTrue(r2.fallbackUsed)
        assertEquals(0, cloud2.generateCalls)

        // 3) Cloud error + Local unavailable -> Fallback to ESP32 Offline
        val local3 = FakeLocalGateway(isLocalModelReady = false)
        val cloud3 = FakeCloudGateway(shouldFail = true)
        val esp32 = FakeEsp32Fallback()
        val router3 = createRouter(
            robotManager = manager,
            local = local3,
            cloud = cloud3,
            online = true,
            authorizedQuota = true,
            esp32 = esp32
        )
        val r3 = router3.route(
            ConversationInput("robot-A", "Explain in detail why the sky is blue")
        ) as ConversationRouteResult.AiReply
        assertEquals(AiExecutionMode.ESP32_OFFLINE_FALLBACK, r3.executionMode)
        assertTrue(r3.fallbackUsed)
        assertEquals(1, esp32.calls)
    }

    @Test
    fun sentenceChunker_splitsOnSentenceAndClauseBoundariesAfterThreshold() {
        val chunker = SentenceChunker()
        val out = mutableListOf<String>()
        listOf("Hello", " there,", " I", " am", " Buddy.", " How", " are", " you", " today?").forEach { tok ->
            out += chunker.appendToken(tok)
        }
        chunker.flush()?.let { out += it }
        assertEquals(listOf("Hello there, I am Buddy.", "How are you today?"), out)
    }

    @Test
    fun routeStreaming_emitsSentenceChunksBeforeCompletion() = runTest {
        val manager = RobotManager()
        manager.pairRobot("robot-A", "Buddy A")
        val streamingGateway = object : LocalInferenceGateway {
            override val isLocalModelReady: Boolean = true
            override suspend fun generate(robotId: String, prompt: String, contextTurns: List<ConversationTurn>) =
                Result.success("First part here. Second part here!")
            override fun generateStream(robotId: String, prompt: String, contextTurns: List<ConversationTurn>) = flow {
                listOf("First", " part", " here.", " Second", " part", " here!").forEach {
                    emit(LocalGenerationEvent.Token(it))
                }
                emit(LocalGenerationEvent.Completed("First part here. Second part here!"))
            }
            override fun cancelRobotGeneration(robotId: String) = Unit
        }
        val router = createRouter(robotManager = manager, local = FakeLocalGateway())
        val customRouter = ConversationRouter(
            robotManager = manager,
            commandParser = SafetyAndAllowlistCommandParser(),
            commandDispatcher = FakeDispatcher(),
            localInferenceGateway = streamingGateway,
            cloudLiveGateway = FakeCloudGateway(),
            networkStatusProvider = object : NetworkStatusProvider { override fun isOnline() = false },
            cloudQuotaAuthorizer = object : CloudQuotaAuthorizer { override suspend fun isAuthorizedAndQuotaAvailable(accountId: String) = false },
            complexityClassifier = DefaultQueryComplexityClassifier(),
            esp32OfflineGateway = FakeEsp32Fallback()
        )
        assertNotEquals(router, customRouter)

        val chunks = mutableListOf<String>()
        var completed: ConversationRouteResult? = null
        customRouter.routeStreaming(ConversationInput("robot-A", "Tell me two things")).collect { ev ->
            when (ev) {
                is ConversationStreamEvent.SentenceChunk -> chunks.add(ev.sentence)
                is ConversationStreamEvent.Completed -> completed = ev.result
            }
        }
        assertEquals(listOf("First part here.", "Second part here!"), chunks)
        assertTrue(completed is ConversationRouteResult.AiReply)
    }

    @Test
    fun robotManager_hydratesPersistedRobotsAndTurnsFromMemoryRepository() = runTest {
        val persistedRobots = mutableListOf(
            PersistedRobotRecord(
                robotId = "buddy-persisted-1",
                displayName = "Desk Buddy",
                accountId = "local",
                sessionId = "sess-saved-1",
                aiMode = AiExecutionMode.LOCAL_QWEN.name,
                preferredAudioSource = "ROBOT_MIC_WIFI",
                preferredAudioSink = "ROBOT_SPEAKER_WIFI",
                lastSeenEpochMs = 1000L
            )
        )
        val persistedTurns = mutableListOf(
            PersistedTurnRecord("m1", "buddy-persisted-1", "local", "sess-saved-1", TurnRole.USER.name, "Hi", AiExecutionMode.LOCAL_QWEN.name, 1001L),
            PersistedTurnRecord("m2", "buddy-persisted-1", "local", "sess-saved-1", TurnRole.ASSISTANT.name, "Hello!", AiExecutionMode.LOCAL_QWEN.name, 1002L)
        )
        val fakeRepo = object : MemoryRepository {
            override fun observeRobotMemories(accountId: String, robotId: String): Flow<List<MemoryRecord>> = flowOf(emptyList())
            override suspend fun getRobotMemories(accountId: String, robotId: String): List<MemoryRecord> = emptyList()
            override fun observeAccountPreferences(accountId: String): Flow<List<MemoryRecord>> = flowOf(emptyList())
            override fun observePendingSyncCount(accountId: String): Flow<Int> = flowOf(0)
            override suspend fun saveMemory(accountId: String, robotId: String?, category: MemoryCategory, content: String, memoryId: String?, sourceSummary: String?) = error("unused")
            override suspend fun deleteMemory(accountId: String, robotId: String?, memoryId: String) = error("unused")
            override suspend fun deleteAllRobotMemories(accountId: String, robotId: String) = Result.success(0)
            override suspend fun deleteAllAccountMemories(accountId: String) = Result.success(0)
            override suspend fun applyRemoteChange(accountId: String, remote: RemoteMemoryChange) = error("unused")
            override suspend fun getPendingSyncEvents(accountId: String, limit: Int): List<MemorySyncQueueEntity> = emptyList()
            override suspend fun markSyncEventCompleted(accountId: String, eventId: String, syncedMemoryVersion: Long?) {}
            override suspend fun markSyncEventFailed(accountId: String, eventId: String, error: String, backoffMs: Long) {}
            override suspend fun purgeSyncedTombstones(olderThanEpochMs: Long): Int = 0
            override suspend fun getPairedRobots(accountId: String): List<PersistedRobotRecord> =
                if (accountId == "local") persistedRobots else emptyList()
            override suspend fun getRecentConversationTurns(accountId: String, robotId: String, limit: Int): List<PersistedTurnRecord> =
                persistedTurns.filter { it.robotId == robotId && it.accountId == accountId }
        }

        val manager = RobotManager(fakeRepo)
        manager.hydrateFromDatabase()

        val restored = manager.getSessionState("buddy-persisted-1")
        assertTrue(restored != null)
        assertEquals("Desk Buddy", restored?.displayName)
        assertEquals(2, manager.getContextTurns("buddy-persisted-1").size)
    }
}
