package com.buddy.mobile.ai.conversation

/**
 * Incrementally groups streaming LLM token pieces into natural spoken sentence/clause chunks
 * so TTS can synthesize and stream sentence 1 while the LLM is still generating sentence 2.
 */
class SentenceChunker(
    private val minSentenceTokens: Int = 3,
    private val minClauseTokens: Int = 10,
    private val maxClauseChars: Int = 72
) {
    private val buffer = StringBuilder()
    private var tokensInCurrentChunk = 0

    fun appendToken(tokenPiece: String): List<String> {
        if (tokenPiece.isEmpty()) return emptyList()
        buffer.append(tokenPiece)
        tokensInCurrentChunk++

        val emitted = mutableListOf<String>()
        while (true) {
            val splitIndex = findSplitIndex()
            if (splitIndex < 0) break

            val chunk = buffer.substring(0, splitIndex).trim()
            buffer.delete(0, splitIndex)
            if (chunk.isNotEmpty()) {
                emitted.add(chunk)
                tokensInCurrentChunk = estimateRemainingTokens(buffer)
            }
        }
        return emitted
    }

    fun flush(): String? {
        val remaining = buffer.toString().trim()
        buffer.setLength(0)
        tokensInCurrentChunk = 0
        return remaining.takeIf { it.isNotEmpty() }
    }

    private fun findSplitIndex(): Int {
        val len = buffer.length
        if (len == 0) return -1

        for (i in 0 until len) {
            val c = buffer[i]
            val next = if (i + 1 < len) buffer[i + 1] else '\u0000'
            val prev = if (i > 0) buffer[i - 1] else '\u0000'

            // 1) Hard sentence boundaries: '.', '!', '?', '\n'
            if (c == '\n') {
                if (tokensInCurrentChunk >= minSentenceTokens || i >= 12) {
                    return i + 1
                }
            } else if (c == '!' || c == '?') {
                val atBoundary = next == '\u0000' || next.isWhitespace() || next == '\"' || next == '\''
                if (atBoundary && (tokensInCurrentChunk >= minSentenceTokens || i >= 8)) {
                    return i + 1
                }
            } else if (c == '.') {
                val isDecimal = prev.isDigit() && next.isDigit()
                val atBoundary = next == '\u0000' || next.isWhitespace() || next == '\"' || next == '\''
                if (!isDecimal && atBoundary && !isAbbreviationBeforeDot(i) &&
                    (tokensInCurrentChunk >= minSentenceTokens || i >= 10)
                ) {
                    return i + 1
                }
            } else if (c == ',' || c == ';' || c == ':' || c == '\u2014') {
                // 2) Natural clause boundaries once enough tokens/chars are buffered
                val atBoundary = next == '\u0000' || next.isWhitespace()
                if (atBoundary && (tokensInCurrentChunk >= minClauseTokens || i >= maxClauseChars)) {
                    return i + 1
                }
            }
        }
        return -1
    }

    private fun isAbbreviationBeforeDot(dotIdx: Int): Boolean {
        var start = dotIdx - 1
        while (start >= 0 && (buffer[start].isLetterOrDigit() || buffer[start] == '.')) {
            start--
        }
        val token = buffer.substring(start + 1, dotIdx).lowercase()
        return token in ABBREVIATIONS || (token.length <= 2 && token.all { it.isDigit() })
    }

    private fun estimateRemainingTokens(sb: CharSequence): Int {
        if (sb.isBlank()) return 0
        var count = 1
        var inSpace = false
        for (i in 0 until sb.length) {
            if (sb[i].isWhitespace()) {
                if (!inSpace) inSpace = true
            } else {
                if (inSpace) count++
                inSpace = false
            }
        }
        return count
    }

    private companion object {
        private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "u.s", "e.g", "i.e", "etc")
    }
}
