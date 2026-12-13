package com.buddy.mobile.ai.conversation

import com.buddy.mobile.connectivity.protocol.RobotCommandPayload
import com.buddy.mobile.core.common.AllowlistedRobotAction
import javax.inject.Inject
import javax.inject.Singleton

data class ParsedRobotCommand(
    val action: AllowlistedRobotAction,
    val isSafetyCritical: Boolean,
    val payload: RobotCommandPayload
)

/**
 * Deterministic safety-first command matcher.
 * Maps explicit safety and allowlisted movement intents without waiting on any LLM.
 */
@Singleton
class SafetyAndAllowlistCommandParser @Inject constructor() {

    fun parse(rawInput: String): ParsedRobotCommand? {
        val normalized = rawInput.trim().lowercase().replace(Regex("[^a-z0-9\\s_]"), " ").trim()
        if (normalized.isEmpty()) return null

        // Safety STOP always takes highest priority.
        if (SAFETY_STOP_PHRASES.any { phrase -> normalized == phrase || normalized.startsWith("$phrase ") }) {
            return ParsedRobotCommand(
                action = AllowlistedRobotAction.STOP,
                isSafetyCritical = true,
                payload = RobotCommandPayload(
                    action = AllowlistedRobotAction.STOP.wireName,
                    durationMs = 0,
                    speed = 0.0f,
                    priority = "safety"
                )
            )
        }

        val matchedAction = when (normalized) {
            "forward", "move forward", "go forward" -> AllowlistedRobotAction.FORWARD
            "backward", "move backward", "go back", "reverse" -> AllowlistedRobotAction.BACKWARD
            "turn left", "left", "rotate left" -> AllowlistedRobotAction.TURN_LEFT
            "turn right", "right", "rotate right" -> AllowlistedRobotAction.TURN_RIGHT
            "nod", "nod head" -> AllowlistedRobotAction.NOD
            "shake head", "shake" -> AllowlistedRobotAction.SHAKE_HEAD
            "idle", "standby" -> AllowlistedRobotAction.IDLE
            else -> null
        } ?: return null

        val speed = when (matchedAction) {
            AllowlistedRobotAction.FORWARD,
            AllowlistedRobotAction.BACKWARD,
            AllowlistedRobotAction.TURN_LEFT,
            AllowlistedRobotAction.TURN_RIGHT -> 0.5f
            else -> 0.0f
        }
        val durationMs = when (matchedAction) {
            AllowlistedRobotAction.FORWARD,
            AllowlistedRobotAction.BACKWARD,
            AllowlistedRobotAction.TURN_LEFT,
            AllowlistedRobotAction.TURN_RIGHT,
            AllowlistedRobotAction.NOD,
            AllowlistedRobotAction.SHAKE_HEAD -> 800
            else -> 0
        }

        return ParsedRobotCommand(
            action = matchedAction,
            isSafetyCritical = false,
            payload = RobotCommandPayload(
                action = matchedAction.wireName,
                durationMs = durationMs,
                speed = speed,
                priority = "normal"
            )
        )
    }

    companion object {
        private val SAFETY_STOP_PHRASES = listOf(
            "stop",
            "halt",
            "freeze",
            "emergency stop",
            "e stop",
            "estop",
            "buddy stop"
        )
    }
}
