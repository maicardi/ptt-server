package com.github.devapro.pttdroid.server.routing

import java.io.IOException

internal fun isWebSocketPingTimeout(error: Throwable): Boolean {
    var cause: Throwable? = error
    repeat(8) {
        val current = cause ?: return false
        if (current is IOException && current.message == "Ping timeout") return true
        cause = current.cause
    }
    return false
}
