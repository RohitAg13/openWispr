package com.voicerewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderDefaultsTest {
    @Test fun aiApiNetworkHasItsOwnEndpointAndModel() {
        val p = Defaults.PROVIDERS.getValue("aiapi-network")
        assertEquals("https://api.aiapi.network/v1/chat/completions", p.endpoint)
        assertEquals("glm-5.3-flash", p.defaultModel)
    }

    @Test fun aiApiNetworkNeedsAKey() {
        assertFalse(Settings(provider = "aiapi-network", apiKey = " ").isConfigured)
        assertTrue(Settings(provider = "aiapi-network", apiKey = "test-key").isConfigured)
    }

    @Test fun everyProviderIsFoundUnderItsOwnId() {
        for ((id, p) in Defaults.PROVIDERS) assertEquals(id, p.id)
    }
}
