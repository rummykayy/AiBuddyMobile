package com.buddy.mobile.connectivity.protocol

import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe outbound sequence generator and inbound duplicate/replay protector.
 */
class SequenceTracker(initialOutbound: Long = 1L) {
    private val outboundSeq = AtomicLong(initialOutbound)

    fun nextSequence(): Long = outboundSeq.getAndIncrement()

    fun reset(startAt: Long = 1L) {
        outboundSeq.set(startAt)
    }
}

/**
 * Bounded LRU duplicate guard rejecting repeated `message_id` values and stale/replayed sequences.
 */
class DuplicateMessageGuard(private val maxRememberedIds: Int = 512) {
    private val seenMessageIds: MutableSet<String> = Collections.synchronizedSet(
        object : LinkedHashMap<String, Boolean>(maxRememberedIds, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean {
                return size > maxRememberedIds
            }
        }.let { Collections.newSetFromMap(it) }
    )

    private var highestSequenceSeen: Long = -1L

    /**
     * Returns true if the message is fresh and accepted; false if duplicate or replayed.
     */
    @Synchronized
    fun accept(messageId: String, sequence: Long, allowOutOfOrderIfFreshId: Boolean = false): Boolean {
        if (messageId.isBlank() || sequence < 0) return false
        if (seenMessageIds.contains(messageId)) return false
        if (!allowOutOfOrderIfFreshId && sequence <= highestSequenceSeen) return false

        seenMessageIds.add(messageId)
        if (sequence > highestSequenceSeen) {
            highestSequenceSeen = sequence
        }
        return true
    }

    @Synchronized
    fun reset() {
        seenMessageIds.clear()
        highestSequenceSeen = -1L
    }
}
