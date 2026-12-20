package com.buddy.mobile.core.common

/**
 * Pure parser for voice-triggered local memory capture phrases (e.g., "remember that my cat is Milo").
 */
object MemoryFactParser {
    private val prefixes = listOf(
        "remember that ",
        "remember ",
        "memorize that ",
        "memorize ",
        "save this ",
        "save that ",
        "note that ",
        "நினைவில் கொள் "
    )

    fun extract(rawQuery: String): String? {
        val trimmed = rawQuery.trim()
        val matched = prefixes.firstOrNull { trimmed.startsWith(it, ignoreCase = true) } ?: return null
        return trimmed.substring(matched.length).trim().takeIf { it.length >= 3 }
    }
}
