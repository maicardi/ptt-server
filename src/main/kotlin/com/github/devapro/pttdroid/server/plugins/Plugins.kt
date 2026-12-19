package com.github.devapro.pttdroid.server.plugins

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.archive.ArchiveService
import io.ktor.server.application.ApplicationStopped
import com.github.devapro.pttdroid.server.delivery.DeliveryStore
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.routing.get
import io.ktor.server.response.header
import com.github.devapro.pttdroid.server.domain.ChannelRegistry
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import com.github.devapro.pttdroid.server.routing.channelRoutes
import com.github.devapro.pttdroid.server.routing.tenantRoutes
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.http.HttpStatusCode
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("Plugins")

/**
 * Wires the whole application. Kept as one entry point so tests can spin up an identical
 * server with a custom [config].
 */
fun Application.pttModule(
    config: ServerConfig,
    registry: ChannelRegistry = ChannelRegistry(),
) {
    install(ContentNegotiation) {
        json(ProtocolJson)
    }

    // Behind ngrok or any reverse proxy every connection appears to come from the proxy, so
    // logs name the tunnel instead of the peer. Opt-in, because a client can forge these
    // headers when nothing in front of us is overwriting them.
    if (config.trustForwardedHeaders) {
        install(XForwardedHeaders)
    }

    install(WebSockets) {
        // Ktor 3 exposes these as millisecond Longs; the java.time.Duration properties the
        // 2.x code used are gone.
        pingPeriodMillis = config.pingSeconds.seconds.inWholeMilliseconds
        timeoutMillis = config.pingTimeoutSeconds.seconds.inWholeMilliseconds
        masking = false
        // The old server used Long.MAX_VALUE, which let a single frame allocate without
        // bound. Cap it a little above the audio limit to leave room for control text.
        maxFrameSize = (config.maxAudioFrameBytes * 2L).coerceAtLeast(16_384L)
    }

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            log.error("Unhandled failure on {}", call.request.local.uri, cause)
            call.respondText(
                text = """{"error":"internal_error"}""",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.InternalServerError,
            )
        }
    }

    val policy=com.github.devapro.pttdroid.server.RuntimePolicy(config,if(config.multiTenantEnabled) Path.of(config.tenantDataDir).resolve("delivery-archive-policy.json") else null)
    val archive = if (config.multiTenantEnabled && config.archiveEnabled && config.archiveUsersInformed) {
        try { ArchiveService(config,policy) } catch (e: Exception) { log.error("Archive initialization failed; radio remains available", e); null }
    } else null
    if (config.archiveEnabled && archive == null) log.warn("Archive not active: verify explicit user-information confirmation and persistent storage")
    if (archive != null) {
        install(PartialContent)
        // Closed after the delivery archive worker has been stopped below.
    }
    val delivery = if (config.multiTenantEnabled && config.deliveryEnabled && config.deliveryUsersInformed) {
        val root = Path.of(config.tenantDataDir).toAbsolutePath()
        Files.createDirectories(root)
        DeliveryStore(root.resolve("delivery.db"), config.deliveryMaxBytes,
            config.deliveryRetentionDays * 86400000L, config.deliveryMaxSeconds * 1000L,policy)
    } else null
    if (delivery != null) {
        val cleanup = launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val now=System.currentTimeMillis()
                    delivery.expireAudio(now)
                    // Retain admission evidence for all configured delivery lifetimes.
                    delivery.prunePresence(now-31L*86400000L)
                }
                catch (e: Exception) { log.error("Delivery expiry failed", e) }
                delay(60_000)
            }
        }
        val archiveWorker=archive?.let { service -> launch(Dispatchers.IO) {
            var lastExpiry=0L
            while(isActive) {
                var worked=false
                try {
                    val now=System.currentTimeMillis()
                    if(now-lastExpiry>=60_000) { service.expire(now);lastExpiry=now }
                    for(kind in com.github.devapro.pttdroid.server.delivery.DestinationKind.entries) {
                        if(kind==com.github.devapro.pttdroid.server.delivery.DestinationKind.DIRECT && !service.directEnabled) continue
                        val item=delivery.nextArchive(kind,now) ?: continue
                        if(service.importCanonical(item.record,item.pcm)) { delivery.archiveImported(item.record.id);worked=true }
                        else {
                             log.warn("ARCHIVE IMPORT RETRY | id={} | kind={}",item.record.id,item.record.kind)
                             delivery.archiveRetry(item.record.id,now+30_000)
                         }
                    }
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) { log.error("Archive import failed",e) }
                delay(if(worked) 100 else 2000)
            }
        } }
        monitor.subscribe(ApplicationStopped) { runBlocking { archiveWorker?.cancelAndJoin();cleanup.cancelAndJoin() };archive?.close();delivery.close() }
    }
    if(delivery==null && archive!=null) {
        val expiry=launch(Dispatchers.IO) { while(isActive) { try { archive.expire(System.currentTimeMillis()) } catch(e:Exception) { log.error("Archive expiry failed",e) };delay(60_000) } }
        monitor.subscribe(ApplicationStopped) { runBlocking { expiry.cancelAndJoin() };archive.close() }
    }
    routing {
        if (config.multiTenantEnabled) {
            get("/archive/recording-status") {
                call.response.header("Cache-Control", "no-store")
                call.respondText("{\"recordingEnabled\":" + (archive != null) + "}", ContentType.Application.Json)
            }
            tenantRoutes(config, archive, delivery,policy)
        } else channelRoutes(config, registry)
    }
}
