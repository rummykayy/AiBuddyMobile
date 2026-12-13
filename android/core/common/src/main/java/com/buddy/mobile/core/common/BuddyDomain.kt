package com.buddy.mobile.core.common

/**
 * Configurable product concurrency and safety limits (initial defaults, not hardware guarantees).
 */
object BuddyLimits {
    const val MAX_PAIRED_ROBOTS: Int = 5
    const val MAX_ACTIVE_LOCAL_GENERATIONS: Int = 1
    const val MAX_QUEUED_CONVERSATION_REQUESTS: Int = 3
    const val MAX_ACTIVE_AUDIO_STREAMS: Int = 1
}

/**
 * Safety-first allowlisted robot actions.
 * LLM output must never directly drive motors; commands must map through this schema
 * and be independently bounded by ESP32-S3 firmware safety rules.
 */
enum class AllowlistedRobotAction(val wireName: String) {
    STOP("stop"),
    FORWARD("forward"),
    BACKWARD("backward"),
    TURN_LEFT("turn_left"),
    TURN_RIGHT("turn_right"),
    NOD("nod"),
    SHAKE_HEAD("shake_head"),
    IDLE("idle")
}

enum class AiExecutionMode {
    LOCAL_QWEN,
    CLOUD_GEMINI_LIVE,
    ESP32_OFFLINE_FALLBACK
}
