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
        val rawLower = rawInput.trim().lowercase()
        if (rawLower.isEmpty()) return null

        // Check native Tamil movement & safety commands before ASCII normalization
        parseTamilMovement(rawLower)?.let { return it }

        val normalized = rawLower
            .replace(Regex("[^a-z0-9\\s_]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isEmpty()) return null

        // Safety STOP always takes highest priority.
        if (SAFETY_STOP_PHRASES.any { phrase ->
                normalized == phrase ||
                    normalized.startsWith("$phrase ") ||
                    normalized == "please $phrase" ||
                    normalized == "car $phrase" ||
                    normalized == "robot $phrase"
            }) {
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

        // Strip polite / robot prefixes ("please", "buddy", "car", "robot") for short command utterances
        val commandCore = normalized
            .removePrefix("please ")
            .removePrefix("mavi ").removePrefix("buddy ")
            .removePrefix("please ")
            .removePrefix("car ")
            .removePrefix("robot ")
            .trim()

        val matchedAction = when (commandCore) {
            "forward", "move forward", "go forward", "drive forward", "go straight",
            "move ahead", "go ahead", "come here", "come forward", "come",
            "munnadi", "munnadi po", "munnal", "munnal sel" -> AllowlistedRobotAction.FORWARD

            "backward", "backwards", "move backward", "move back", "go back", "go backward",
            "drive back", "reverse", "back up", "backup",
            "pinnadi", "pinnadi po", "pinnadi va" -> AllowlistedRobotAction.BACKWARD

            "turn left", "left", "rotate left", "go left", "move left", "steer left",
            "idathu", "idathu pakkam", "idathu thirumbu" -> AllowlistedRobotAction.TURN_LEFT

            "turn right", "right", "rotate right", "go right", "move right", "steer right", "spin",
            "valathu", "valathu pakkam", "valathu thirumbu" -> AllowlistedRobotAction.TURN_RIGHT

            "nod", "nod head", "yes nod" -> AllowlistedRobotAction.NOD
            "shake head", "shake", "dance", "wiggle" -> AllowlistedRobotAction.SHAKE_HEAD
            "idle", "standby", "rest" -> AllowlistedRobotAction.IDLE
            else -> null
        } ?: return null

        val isLongerMove = commandCore == "come here" || commandCore == "come" || commandCore == "spin" || commandCore == "dance"
        val speed = when (matchedAction) {
            AllowlistedRobotAction.FORWARD,
            AllowlistedRobotAction.BACKWARD -> 0.65f
            AllowlistedRobotAction.TURN_LEFT,
            AllowlistedRobotAction.TURN_RIGHT -> 0.7f
            else -> 0.0f
        }
        val durationMs = when {
            commandCore == "come here" || commandCore == "come" -> 1500
            commandCore == "spin" -> 1400
            commandCore == "dance" -> 1200
            matchedAction == AllowlistedRobotAction.FORWARD ||
                matchedAction == AllowlistedRobotAction.BACKWARD -> if (isLongerMove) 1500 else 900
            matchedAction == AllowlistedRobotAction.TURN_LEFT ||
                matchedAction == AllowlistedRobotAction.TURN_RIGHT -> 600
            matchedAction == AllowlistedRobotAction.NOD ||
                matchedAction == AllowlistedRobotAction.SHAKE_HEAD -> 800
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

    private fun parseTamilMovement(rawLower: String): ParsedRobotCommand? {
        val cleaned = rawLower.replace(Regex("[.,!?]"), " ").replace(Regex("\\s+"), " ").trim()
        if (cleaned in TAMIL_STOP_PHRASES) {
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
        val action = when (cleaned) {
            "முன்னாடி", "முன்னாடி போ", "முன்னால் போ", "முன்னே செல்", "இங்கே வா" -> AllowlistedRobotAction.FORWARD
            "பின்னாடி", "பின்னாடி போ", "பின்னால் போ", "பின்னாடி வா" -> AllowlistedRobotAction.BACKWARD
            "இடது", "இடது பக்கம்", "இடது பக்கம் திரும்பு", "இடது திரும்பு" -> AllowlistedRobotAction.TURN_LEFT
            "வலது", "வலது பக்கம்", "வலது பக்கம் திரும்பு", "வலது திரும்பு" -> AllowlistedRobotAction.TURN_RIGHT
            "நடனம்", "ஆடு" -> AllowlistedRobotAction.SHAKE_HEAD
            else -> null
        } ?: return null

        val dur = if (action == AllowlistedRobotAction.TURN_LEFT || action == AllowlistedRobotAction.TURN_RIGHT) 600 else 900
        return ParsedRobotCommand(
            action = action,
            isSafetyCritical = false,
            payload = RobotCommandPayload(
                action = action.wireName,
                durationMs = dur,
                speed = 0.65f,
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
            "buddy stop",
            "nillu",
            "niruthu"
        )

        private val TAMIL_STOP_PHRASES = setOf(
            "நில்",
            "நில்லு",
            "நிறுத்து",
            "கார் நிறுத்து"
        )
    }
}
