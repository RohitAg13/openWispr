package com.voicerewriter

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SttKeyTest {
    @Test fun customProviderAllowsAnEmptyKey() {
        assertTrue(Settings(sttProvider = "custom", sttKey = "").isSttConfigured)
    }

    @Test fun hostedProvidersStillRequireAKey() {
        for (provider in listOf("groq", "openai")) {
            assertFalse(Settings(sttProvider = provider, sttKey = " ").isSttConfigured)
            assertTrue(Settings(sttProvider = provider, sttKey = "test-key").isSttConfigured)
        }
    }
}
