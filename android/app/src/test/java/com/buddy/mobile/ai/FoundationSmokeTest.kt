package com.buddy.mobile.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class FoundationSmokeTest {
    @Test
    fun appNamespace_isConfigured() {
        assertEquals("com.buddy.mobile.ai", BuildConfig.APPLICATION_ID.removeSuffix(".debug"))
    }
}
