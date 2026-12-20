package com.buddy.mobile.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MemoryFactParserTest {

    @Test
    fun extractsFactsFromSupportedEnglishPrefixes() {
        assertEquals("my cat is Milo", MemoryFactParser.extract("remember that my cat is Milo"))
        assertEquals("my Wi-Fi password is blue", MemoryFactParser.extract("Remember my Wi-Fi password is blue"))
        assertEquals("turn off lights at 10", MemoryFactParser.extract("memorize that turn off lights at 10"))
        assertEquals("I like filter coffee", MemoryFactParser.extract("save this I like filter coffee"))
        assertEquals("meeting is Friday", MemoryFactParser.extract("note that meeting is Friday"))
    }

    @Test
    fun extractsFactsFromTamilPrefix() {
        assertEquals("என் பெயர் கார்த்திக்", MemoryFactParser.extract("நினைவில் கொள் என் பெயர் கார்த்திக்"))
    }

    @Test
    fun ignoresNonMemoryOrTooShortQueries() {
        assertNull(MemoryFactParser.extract("what is the weather today"))
        assertNull(MemoryFactParser.extract("remember it"))
        assertNull(MemoryFactParser.extract("save this   "))
    }
}
