package com.github.devapro.pttdroid.server.admin

import java.util.Properties
import kotlinx.serialization.Serializable

@Serializable
internal data class ServerBuildInfo(val version: String, val revision: String)

/** Read build metadata bundled into the tested runtime, not deployment configuration. */
internal object ServerBuild {
    val info: ServerBuildInfo by lazy {
        val props = Properties()
        ServerBuild::class.java.getResourceAsStream("/server-build.properties")?.use { props.load(it) }
        ServerBuildInfo(
            props.getProperty("version")?.takeIf { it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")) } ?: "unknown",
            props.getProperty("revision")?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: "unknown",
        )
    }
}
