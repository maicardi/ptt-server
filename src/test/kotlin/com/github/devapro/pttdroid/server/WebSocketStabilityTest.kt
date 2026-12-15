package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.routing.isWebSocketPingTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class WebSocketStabilityTest {
    @Test fun defaultsAndIndependentOverrides() {
        val defaults = ServerConfig.fromEnv { null }
        assertEquals(15L, defaults.pingSeconds)
        assertEquals(45L, defaults.pingTimeoutSeconds)
        val overrides = mapOf("PTT_PING_SECONDS" to "20", "PTT_PING_TIMEOUT_SECONDS" to "60")
        val config = ServerConfig.fromEnv { overrides[it] }
        assertEquals(20L, config.pingSeconds)
        assertEquals(60L, config.pingTimeoutSeconds)
        assertEquals(45L, ServerConfig.fromEnv { if(it=="PTT_PING_TIMEOUT_SECONDS") "0" else null }.pingTimeoutSeconds)
    }

    @Test fun onlyExpectedPingTimeoutsAreQuiet() {
        assertTrue(isWebSocketPingTimeout(IOException("Ping timeout")))
        assertTrue(isWebSocketPingTimeout(IllegalStateException(IOException("Ping timeout"))))
        assertFalse(isWebSocketPingTimeout(IOException("Disk failure")))
        assertFalse(isWebSocketPingTimeout(IllegalStateException("Ping timeout")))
    }
}
