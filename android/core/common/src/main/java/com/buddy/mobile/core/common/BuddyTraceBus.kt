package com.buddy.mobile.core.common

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class TraceCategory {
    BLE,
    WS,
    AUDIO_MIC,
    AUDIO_SPK,
    STT,
    TTS,
    AI_WEB,
    CMD,
    SYSTEM
}

enum class TraceLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR
}

data class BuddyTraceEvent(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val category: TraceCategory,
    val level: TraceLevel = TraceLevel.INFO,
    val robotId: String? = null,
    val title: String,
    val detail: String = "",
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Process-wide in-memory ring buffer + stream of structured ESP32/Phone/AI telemetry traces.
 * Safe in JVM unit tests (no Android runtime dependencies).
 */
object BuddyTraceBus {
    private const val MAX_BUFFER = 300

    private val lock = Any()
    private val ring = ArrayDeque<BuddyTraceEvent>(MAX_BUFFER)

    private val _events = MutableSharedFlow<BuddyTraceEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<BuddyTraceEvent> = _events.asSharedFlow()

    private val _history = MutableStateFlow<List<BuddyTraceEvent>>(emptyList())
    val history: StateFlow<List<BuddyTraceEvent>> = _history.asStateFlow()

    fun record(
        category: TraceCategory,
        title: String,
        detail: String = "",
        level: TraceLevel = TraceLevel.INFO,
        robotId: String? = null,
        metadata: Map<String, String> = emptyMap()
    ): BuddyTraceEvent {
        val event = BuddyTraceEvent(
            category = category,
            level = level,
            robotId = robotId,
            title = title,
            detail = detail,
            metadata = metadata
        )
        synchronized(lock) {
            if (ring.size >= MAX_BUFFER) {
                ring.removeFirst()
            }
            ring.addLast(event)
            _history.value = ring.toList()
        }
        _events.tryEmit(event)
        return event
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _history.value = emptyList()
        }
    }
}
