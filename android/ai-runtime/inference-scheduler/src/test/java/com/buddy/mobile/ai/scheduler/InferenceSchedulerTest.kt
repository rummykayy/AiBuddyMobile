package com.buddy.mobile.ai.scheduler

import com.buddy.mobile.ai.inference.InferenceRequest
import com.buddy.mobile.ai.inference.InferenceState
import com.buddy.mobile.ai.inference.InferenceTokenEvent
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.ai.inference.ModelInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class InferenceSchedulerTest {

    private class FakeControlledInferenceEngine : LocalInferenceEngine {
        private val _state = MutableStateFlow<InferenceState>(
            InferenceState.Ready(ModelInfo(modelId = "qwen", modelPath = "/qwen.gguf"))
        )
        override val state: StateFlow<InferenceState> = _state.asStateFlow()
        override val activeModelInfo: ModelInfo? = null

        val concurrentActive = AtomicInteger(0)
        val maxConcurrentObserved = AtomicInteger(0)
        val executionOrder = mutableListOf<String>()
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val startedSignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val cancelledRequests = ConcurrentHashMap.newKeySet<String>()

        override suspend fun loadModel(
            modelId: String,
            modelPath: String,
            contextSize: Int,
            threads: Int
        ): Result<ModelInfo> = Result.success(ModelInfo(modelId, modelPath))

        override suspend fun unloadModel() {}

        override fun generateStream(request: InferenceRequest): Flow<InferenceTokenEvent> = flow {
            val active = concurrentActive.incrementAndGet()
            maxConcurrentObserved.updateAndGet { maxOf(it, active) }
            synchronized(executionOrder) { executionOrder.add(request.requestId) }
            startedSignals[request.requestId]?.complete(Unit)

            try {
                emit(InferenceTokenEvent.Started(request.requestId, "qwen", 0L))
                gates[request.requestId]?.await()
                val wasCancelled = cancelledRequests.contains(request.requestId)
                if (!wasCancelled) {
                    emit(InferenceTokenEvent.Token(request.requestId, "reply:${request.robotId}", 0))
                }
                emit(
                    InferenceTokenEvent.Completed(
                        requestId = request.requestId,
                        fullText = if (wasCancelled) "" else "reply:${request.robotId}",
                        tokenCount = if (wasCancelled) 0 else 1,
                        durationMs = 5L,
                        cancelled = wasCancelled
                    )
                )
            } finally {
                concurrentActive.decrementAndGet()
            }
        }

        override suspend fun generateResponse(request: InferenceRequest): Result<String> =
            Result.success("reply:${request.robotId}")

        override fun cancelGeneration(requestId: String?) {
            if (requestId != null) {
                cancelledRequests.add(requestId)
                gates[requestId]?.complete(Unit)
            }
        }

        override suspend fun getNativeMemoryUsageBytes(): Long = 0L
    }

    @Test
    fun `enforces max 1 active and max 3 queued requests rejecting 5th`() = runTest {
        val engine = FakeControlledInferenceEngine()
        val gate1 = CompletableDeferred<Unit>()
        val started1 = CompletableDeferred<Unit>()
        engine.gates["r1"] = gate1
        engine.startedSignals["r1"] = started1

        val scheduler = LocalInferenceScheduler(engine)

        val d1 = async { scheduler.submit(ScheduledInferenceRequest("r1", "robot-1", "p1")) }
        started1.await()

        val d2 = async { scheduler.submit(ScheduledInferenceRequest("r2", "robot-2", "p2")) }
        val d3 = async { scheduler.submit(ScheduledInferenceRequest("r3", "robot-1", "p3")) }
        val d4 = async { scheduler.submit(ScheduledInferenceRequest("r4", "robot-3", "p4")) }

        // Wait until all 3 queued requests register in snapshot
        while (scheduler.snapshot.value.totalQueued < 3) {
            delay(5)
        }
        assertEquals("robot-1", scheduler.activeRobotId())
        assertEquals(3, scheduler.snapshot.value.totalQueued)

        // 5th request (4th queued) must be rejected immediately with QUEUE_FULL
        val rejected = scheduler.submit(ScheduledInferenceRequest("r5", "robot-4", "p5"))
        assertTrue(rejected.isFailure)
        val ex = rejected.exceptionOrNull() as SchedulerRejectedException
        assertEquals(RejectionReason.QUEUE_FULL, ex.reason)

        // Release active request and verify remaining 3 complete with max concurrency 1
        gate1.complete(Unit)
        val results = listOf(d1, d2, d3, d4).awaitAll()
        assertTrue(results.all { it.isSuccess })
        assertEquals(1, engine.maxConcurrentObserved.get())
        assertEquals(0, scheduler.snapshot.value.totalQueued)
    }

    @Test
    fun `isolates per-robot queues and schedules round-robin fairly across robots`() = runTest {
        val engine = FakeControlledInferenceEngine()
        val gateActive = CompletableDeferred<Unit>()
        val startedActive = CompletableDeferred<Unit>()
        engine.gates["a1"] = gateActive
        engine.startedSignals["a1"] = startedActive

        val scheduler = LocalInferenceScheduler(engine)

        val dA1 = async { scheduler.submit(ScheduledInferenceRequest("a1", "robot-A", "pA1")) }
        startedActive.await()

        // Robot A queues 2 more, Robot B queues 1
        val dA2 = async { scheduler.submit(ScheduledInferenceRequest("a2", "robot-A", "pA2")) }
        while (scheduler.queuedCountForRobot("robot-A") < 1) delay(5)

        val dA3 = async { scheduler.submit(ScheduledInferenceRequest("a3", "robot-A", "pA3")) }
        while (scheduler.queuedCountForRobot("robot-A") < 2) delay(5)

        val dB1 = async { scheduler.submit(ScheduledInferenceRequest("b1", "robot-B", "pB1")) }
        while (scheduler.queuedCountForRobot("robot-B") < 1) delay(5)

        gateActive.complete(Unit)
        val all = listOf(dA1, dA2, dA3, dB1).awaitAll()
        assertEquals(listOf("reply:robot-A", "reply:robot-A", "reply:robot-A", "reply:robot-B"), all.map { it.getOrThrow() })
        // Round-robin: a1 ran first, then a2 (robot-A head), then b1 (robot-B before robot-A's 2nd queued a3)
        assertEquals(listOf("a1", "a2", "b1", "a3"), engine.executionOrder)
    }

    @Test
    fun `cancelRobot cancels only target robot active and queued requests`() = runTest {
        val engine = FakeControlledInferenceEngine()
        val gateA1 = CompletableDeferred<Unit>()
        val startedA1 = CompletableDeferred<Unit>()
        engine.gates["a1"] = gateA1
        engine.startedSignals["a1"] = startedA1

        val scheduler = LocalInferenceScheduler(engine)

        val dA1 = async { scheduler.submit(ScheduledInferenceRequest("a1", "robot-A", "pA1")) }
        startedA1.await()

        val dA2 = async { scheduler.submit(ScheduledInferenceRequest("a2", "robot-A", "pA2")) }
        val dB1 = async { scheduler.submit(ScheduledInferenceRequest("b1", "robot-B", "pB1")) }
        while (scheduler.snapshot.value.totalQueued < 2) delay(5)

        val cancelledCount = scheduler.cancelRobot("robot-A")
        assertEquals(2, cancelledCount)

        assertTrue(dA1.await().isFailure)
        assertTrue(dA2.await().isFailure)
        assertEquals("reply:robot-B", dB1.await().getOrThrow())
    }

    @Test
    fun `downstream flow cancellation while queued removes entry and frees slot`() = runTest {
        val engine = FakeControlledInferenceEngine()
        val gate1 = CompletableDeferred<Unit>()
        val started1 = CompletableDeferred<Unit>()
        engine.gates["r1"] = gate1
        engine.startedSignals["r1"] = started1

        val scheduler = LocalInferenceScheduler(engine)
        val d1 = async { scheduler.submit(ScheduledInferenceRequest("r1", "robot-1", "p1")) }
        started1.await()

        val queuedChannel = Channel<ScheduledInferenceEvent>(Channel.UNLIMITED)
        val job2 = launch {
            scheduler.submitStreaming(ScheduledInferenceRequest("r2", "robot-2", "p2")).collect {
                queuedChannel.send(it)
            }
        }
        val firstEvent = queuedChannel.receive()
        assertTrue(firstEvent is ScheduledInferenceEvent.Queued)
        assertEquals(1, scheduler.snapshot.value.totalQueued)

        // Cancel downstream collector before r2 is dispatched
        job2.cancel()
        job2.join()
        assertEquals(0, scheduler.snapshot.value.totalQueued)

        gate1.complete(Unit)
        assertEquals("reply:robot-1", d1.await().getOrThrow())
    }
}
