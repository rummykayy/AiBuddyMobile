package com.buddy.mobile.ai.scheduler

import com.buddy.mobile.ai.inference.InferenceRequest
import com.buddy.mobile.ai.inference.InferenceTokenEvent
import com.buddy.mobile.ai.inference.LocalInferenceEngine
import com.buddy.mobile.core.common.BuddyLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates local GGUF generation across multiple robots while enforcing:
 * - At most 1 active local generation ([BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS])
 * - At most 3 queued requests ([BuddyLimits.MAX_QUEUED_CONVERSATION_REQUESTS])
 * - Per-robot isolated queues with round-robin fairness and targeted cancellation
 */
interface InferenceScheduler {
    val snapshot: StateFlow<SchedulerSnapshot>

    fun submitStreaming(request: ScheduledInferenceRequest): Flow<ScheduledInferenceEvent>

    suspend fun submit(request: ScheduledInferenceRequest): Result<String>

    suspend fun cancelRequest(requestId: String): Boolean

    suspend fun cancelRobot(robotId: String): Int

    suspend fun cancelAll(): Int

    fun queuedCountForRobot(robotId: String): Int

    fun activeRobotId(): String?
}

@Singleton
class LocalInferenceScheduler internal constructor(
    private val inferenceEngine: LocalInferenceEngine,
    private val maxActiveGenerations: Int,
    private val maxQueuedRequests: Int
) : InferenceScheduler {

    @Inject
    constructor(inferenceEngine: LocalInferenceEngine) : this(
        inferenceEngine = inferenceEngine,
        maxActiveGenerations = BuddyLimits.MAX_ACTIVE_LOCAL_GENERATIONS,
        maxQueuedRequests = BuddyLimits.MAX_QUEUED_CONVERSATION_REQUESTS
    )

    init {
        require(maxActiveGenerations == 1) {
            "LocalInferenceScheduler only supports maxActiveGenerations=1, got $maxActiveGenerations"
        }
        require(maxQueuedRequests >= 0) {
            "maxQueuedRequests must be non-negative"
        }
    }

    private class PendingEntry(
        val request: ScheduledInferenceRequest,
        val sequenceNumber: Long,
        val startSignal: CompletableDeferred<Boolean> = CompletableDeferred(),
        val cancelledWhileQueued: AtomicBoolean = AtomicBoolean(false)
    )

    private val queueMutex = Mutex()
    private val robotQueues = LinkedHashMap<String, ArrayDeque<PendingEntry>>()
    private val robotRoundRobinOrder = ArrayDeque<String>()
    private var activeEntry: PendingEntry? = null
    private var nextSequence = 0L

    private val _snapshot = MutableStateFlow(SchedulerSnapshot())
    override val snapshot: StateFlow<SchedulerSnapshot> = _snapshot.asStateFlow()

    override fun submitStreaming(request: ScheduledInferenceRequest): Flow<ScheduledInferenceEvent> = flow {
        val entry = PendingEntry(request = request, sequenceNumber = nextSequence++)
        var promotedImmediately = false
        var rejectedQueueFull = false
        var queuePosition = 0

        queueMutex.withLock {
            if (activeEntry == null && totalQueuedLocked() == 0) {
                activeEntry = entry
                promotedImmediately = true
                updateSnapshotLocked()
            } else if (totalQueuedLocked() >= maxQueuedRequests) {
                rejectedQueueFull = true
            } else {
                enqueueLocked(entry)
                queuePosition = totalQueuedLocked()
                updateSnapshotLocked()
            }
        }

        if (rejectedQueueFull) {
            emit(
                ScheduledInferenceEvent.Rejected(
                    requestId = request.requestId,
                    robotId = request.robotId,
                    reason = RejectionReason.QUEUE_FULL,
                    detail = "Inference queue full ($maxQueuedRequests queued requests)"
                )
            )
            return@flow
        }

        try {
            if (!promotedImmediately) {
                emit(
                    ScheduledInferenceEvent.Queued(
                        requestId = request.requestId,
                        robotId = request.robotId,
                        queuePosition = queuePosition
                    )
                )
                val shouldRun = entry.startSignal.await()
                if (!shouldRun || entry.cancelledWhileQueued.get()) {
                    emit(
                        ScheduledInferenceEvent.Failed(
                            requestId = request.requestId,
                            robotId = request.robotId,
                            errorMessage = "Request ${request.requestId} cancelled while queued"
                        )
                    )
                    return@flow
                }
            }

            emit(
                ScheduledInferenceEvent.Dispatched(
                    requestId = request.requestId,
                    robotId = request.robotId
                )
            )

            inferenceEngine.generateStream(
                InferenceRequest(
                    requestId = request.requestId,
                    prompt = request.prompt,
                    maxTokens = request.maxTokens,
                    robotId = request.robotId
                )
            ).collect { event ->
                when (event) {
                    is InferenceTokenEvent.Started -> Unit
                    is InferenceTokenEvent.Token -> emit(
                        ScheduledInferenceEvent.Token(
                            requestId = request.requestId,
                            robotId = request.robotId,
                            text = event.text,
                            tokenIndex = event.tokenIndex
                        )
                    )
                    is InferenceTokenEvent.Completed -> emit(
                        ScheduledInferenceEvent.Completed(
                            requestId = request.requestId,
                            robotId = request.robotId,
                            fullText = event.fullText,
                            tokenCount = event.tokenCount,
                            durationMs = event.durationMs,
                            cancelled = event.cancelled
                        )
                    )
                    is InferenceTokenEvent.Failed -> emit(
                        ScheduledInferenceEvent.Failed(
                            requestId = request.requestId,
                            robotId = request.robotId,
                            errorMessage = event.errorMessage
                        )
                    )
                }
            }
        } finally {
            withContext(NonCancellable) {
                queueMutex.withLock {
                    if (activeEntry === entry) {
                        val next = dequeueNextLocked()
                        activeEntry = next
                        updateSnapshotLocked()
                        next?.startSignal?.complete(true)
                    } else {
                        removeFromQueueLocked(entry)
                        updateSnapshotLocked()
                    }
                }
            }
        }
    }

    override suspend fun submit(request: ScheduledInferenceRequest): Result<String> {
        var output: String? = null
        var failure: Throwable? = null
        var cancelled = false

        submitStreaming(request).collect { event ->
            when (event) {
                is ScheduledInferenceEvent.Completed -> {
                    output = event.fullText
                    cancelled = event.cancelled
                }
                is ScheduledInferenceEvent.Rejected -> {
                    failure = SchedulerRejectedException(event.reason, event.detail)
                }
                is ScheduledInferenceEvent.Failed -> {
                    failure = IllegalStateException(event.errorMessage)
                }
                else -> Unit
            }
        }

        return when {
            failure != null -> Result.failure(failure!!)
            cancelled -> Result.failure(IllegalStateException("Inference cancelled for request=${request.requestId}"))
            output != null -> Result.success(output!!)
            else -> Result.failure(IllegalStateException("No completion received for request=${request.requestId}"))
        }
    }

    override suspend fun cancelRequest(requestId: String): Boolean {
        return queueMutex.withLock {
            val active = activeEntry
            if (active != null && active.request.requestId == requestId) {
                inferenceEngine.cancelGeneration(requestId)
                return@withLock true
            }

            for ((robotId, queue) in robotQueues) {
                val iter = queue.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.request.requestId == requestId) {
                        iter.remove()
                        entry.cancelledWhileQueued.set(true)
                        entry.startSignal.complete(false)
                        if (queue.isEmpty()) {
                            robotQueues.remove(robotId)
                            robotRoundRobinOrder.remove(robotId)
                        }
                        updateSnapshotLocked()
                        return@withLock true
                    }
                }
            }
            false
        }
    }

    override suspend fun cancelRobot(robotId: String): Int {
        return queueMutex.withLock {
            var cancelledCount = 0

            val queued = robotQueues.remove(robotId)
            robotRoundRobinOrder.remove(robotId)
            if (queued != null) {
                for (entry in queued) {
                    entry.cancelledWhileQueued.set(true)
                    entry.startSignal.complete(false)
                    cancelledCount++
                }
            }

            val active = activeEntry
            if (active != null && active.request.robotId == robotId) {
                inferenceEngine.cancelGeneration(active.request.requestId)
                cancelledCount++
            }

            updateSnapshotLocked()
            cancelledCount
        }
    }

    override suspend fun cancelAll(): Int {
        return queueMutex.withLock {
            var cancelledCount = 0
            for (queue in robotQueues.values) {
                for (entry in queue) {
                    entry.cancelledWhileQueued.set(true)
                    entry.startSignal.complete(false)
                    cancelledCount++
                }
            }
            robotQueues.clear()
            robotRoundRobinOrder.clear()

            val active = activeEntry
            if (active != null) {
                inferenceEngine.cancelGeneration(active.request.requestId)
                cancelledCount++
            }

            updateSnapshotLocked()
            cancelledCount
        }
    }

    override fun queuedCountForRobot(robotId: String): Int =
        _snapshot.value.queuedByRobot[robotId] ?: 0

    override fun activeRobotId(): String? = _snapshot.value.activeRobotId

    private fun totalQueuedLocked(): Int = robotQueues.values.sumOf { it.size }

    private fun enqueueLocked(entry: PendingEntry) {
        val robotId = entry.request.robotId
        val queue = robotQueues.getOrPut(robotId) { ArrayDeque() }
        // Insert preserving priority ordering within this robot's isolated queue (FIFO on ties)
        if (queue.isEmpty() || queue.last().request.priority.weight >= entry.request.priority.weight) {
            queue.addLast(entry)
        } else {
            val temp = ArrayDeque<PendingEntry>(queue.size + 1)
            var inserted = false
            for (existing in queue) {
                if (!inserted && entry.request.priority.weight > existing.request.priority.weight) {
                    temp.addLast(entry)
                    inserted = true
                }
                temp.addLast(existing)
            }
            if (!inserted) temp.addLast(entry)
            queue.clear()
            queue.addAll(temp)
        }
        if (!robotRoundRobinOrder.contains(robotId)) {
            robotRoundRobinOrder.addLast(robotId)
        }
    }

    private fun dequeueNextLocked(): PendingEntry? {
        if (robotRoundRobinOrder.isEmpty()) return null

        val maxPriorityWeight = robotQueues.values
            .filter { it.isNotEmpty() }
            .maxOfOrNull { it.first().request.priority.weight }
            ?: return null

        var selectedRobot: String? = null
        for (robotId in robotRoundRobinOrder) {
            val head = robotQueues[robotId]?.firstOrNull()
            if (head != null && head.request.priority.weight == maxPriorityWeight) {
                selectedRobot = robotId
                break
            }
        }
        val robotId = selectedRobot ?: return null
        val queue = robotQueues[robotId] ?: return null
        val entry = queue.removeFirst()

        robotRoundRobinOrder.remove(robotId)
        if (queue.isEmpty()) {
            robotQueues.remove(robotId)
        } else {
            robotRoundRobinOrder.addLast(robotId)
        }
        return entry
    }

    private fun removeFromQueueLocked(entry: PendingEntry) {
        val robotId = entry.request.robotId
        val queue = robotQueues[robotId] ?: return
        if (queue.remove(entry) && queue.isEmpty()) {
            robotQueues.remove(robotId)
            robotRoundRobinOrder.remove(robotId)
        }
    }

    private fun updateSnapshotLocked() {
        val counts = LinkedHashMap<String, Int>(robotQueues.size)
        for ((robotId, queue) in robotQueues) {
            if (queue.isNotEmpty()) {
                counts[robotId] = queue.size
            }
        }
        _snapshot.value = SchedulerSnapshot(
            activeRequestId = activeEntry?.request?.requestId,
            activeRobotId = activeEntry?.request?.robotId,
            totalQueued = counts.values.sum(),
            queuedByRobot = counts
        )
    }
}
