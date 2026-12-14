package com.github.devapro.pttdroid.server.delivery

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.routing.*
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID

/** Guests never enter the ordinary radio API. Only the assigned contact can exchange audio. */
internal fun Route.guestDirectRoutes(config: ServerConfig, authority: TenantStore, store: DeliveryStore, hub: DirectLiveHub) {
    fun ApplicationCall.credential() = request.headers[GUEST_HEADER].orEmpty()
    fun ApplicationCall.messageId() = parameters["messageId"].orEmpty().also {
        require(UUID.fromString(it).toString() == it)
    }
    suspend fun ApplicationCall.checked(block: suspend () -> Unit) {
        guestHeaders()
        try { block() }
        catch (_: TenantDenied) { respond(HttpStatusCode.Forbidden) }
        catch (_: IllegalArgumentException) { respond(HttpStatusCode.BadRequest) }
    }
    fun eligible(g: GuestInvite, devices: List<RadioDevice>,opus:Boolean=false): List<PendingDelivery> =
        store.pending(g.tenantId, g.id, System.currentTimeMillis(),opus=opus)
            .filter { it.kind == "DIRECT" && it.slot == "DESKTOP" && it.senderId in devices.map { d -> d.id } }
    route("/guest/api/direct") {
        get("/pending") { call.checked {
            call.respond(withContext(Dispatchers.IO) {
                authority.guestDeliveryAuthorized(call.credential()) { g, devices -> eligible(g, devices,call.request.headers[DELIVERY_OPUS_HEADER]=="1") }
            })
        } }
        get("/messages/{messageId}/audio") { call.checked {
            val id = call.messageId()
            val pcm = withContext(Dispatchers.IO) {
                authority.guestDeliveryAuthorized(call.credential()) { g, devices ->
                    if (eligible(g, devices).none { it.id == id }) throw TenantDenied()
                    store.payload(g.tenantId, g.id, id, "DESKTOP", System.currentTimeMillis(),opus=call.request.headers[DELIVERY_OPUS_HEADER]=="1")
                }
            }
            if (pcm == null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(pcm, ContentType.Application.OctetStream)
        } }
        post("/messages/{messageId}/ack") { call.checked {
            val id = call.messageId()
            val hash = call.request.headers["X-PTT-SHA256"].orEmpty()
            require(hash.matches(Regex("[0-9a-f]{64}")))
            val ok = withContext(Dispatchers.IO) {
                authority.guestDeliveryAuthorized(call.credential()) { g, devices ->
                    if (eligible(g, devices).none { it.id == id }) throw TenantDenied()
                    store.acknowledge(g.tenantId, g.id, id, "DESKTOP", hash, System.currentTimeMillis())
                }
            }
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        } }
        post("/messages/{messageId}/listened") { call.checked {
            val id = call.messageId()
            val ok = withContext(Dispatchers.IO) {
                authority.guestDeliveryAuthorized(call.credential()) { g, _ ->
                    store.listened(g.tenantId, g.id, id, "DESKTOP", System.currentTimeMillis())
                }
            }
            call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        } }
    }
    webSocket("/guest/direct") {
        val hello = readGuestHello()
        if (hello == null) { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Access denied")); return@webSocket }
        val scope = try { authority.guestDeliveryAuthorized(hello.token) { g, _ -> g } }
        catch (_: TenantDenied) { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Access denied")); return@webSocket }
        val peer = try { authority.guestDeliveryAuthorized(hello.token) { g, _ -> hub.attach(g.tenantId, g.id,hello.opus,hello.alerts) } }
        catch (_: TenantDenied) { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Access denied")); return@webSocket }
        var active: DeliveryMessage? = null
        var pcm = ByteArrayOutputStream()
        var sequence = 0
        var codec = PCM_CODEC
        try {
            withTimeoutOrNull((scope.expiresAt - System.currentTimeMillis()).coerceAtLeast(1L)) {
                coroutineScope {
                    val parent = coroutineContext[Job]
                    val writer = launch {
                        try {
                            for (packet in peer.queue) outgoing.send(Frame.Text(guestJson.encodeToString(DirectLivePacket.serializer(), packet)))
                        } finally { parent?.cancel() }
                    }
                    val guard = launch {
                        while (isActive) {
                            delay(500L)
                            try { authority.guestDeliveryAuthorized(hello.token) { _, _ -> Unit } }
                            catch (_: TenantDenied) { parent?.cancel(); break }
                        }
                    }
                    try {
                        peer.queue.trySend(DirectLivePacket("ready",codec=if(peer.opus) OPUS_CODEC else PCM_CODEC,alerts=peer.alerts))
                        for (frame in incoming) {
                            if (frame !is Frame.Text || frame.data.size > 4096) break
                            val packet = guestJson.decodeFromString(DirectLivePacket.serializer(), frame.readText())
                            when (packet.type) {
                                "call_alert" -> {
                                    require(UUID.fromString(packet.id).toString()==packet.id && packet.tone in 0..5)
                                    val count=authority.guestDeliveryAuthorized(hello.token) { g,devices ->
                                        val targets=RecipientPolicy.direct(devices,g.id,g.destination).flatMap { it.candidates }.toSet()
                                        hub.alert(peer,packet.id,packet.tone,g.id,g.name,g.id,targets,System.currentTimeMillis())
                                    }
                                    if(!peer.queue.trySend(DirectLivePacket("call_result",packet.id,recipients=count)).isSuccess) break
                                }
                                "start" -> {
                                    require(active == null && packet.codec in setOf(PCM_CODEC,OPUS_CODEC) && (packet.codec==PCM_CODEC || hello.opus))
                                    require(UUID.fromString(packet.id).toString() == packet.id)
                                    val count = withContext(Dispatchers.IO) {
                                        authority.guestDeliveryAuthorized(hello.token) { g, devices ->
                                            val now = System.currentTimeMillis()
                                            val dest = RecipientPolicy.normalize(g.destination)
                                            val message = DeliveryMessage(packet.id, g.tenantId, g.id, DestinationKind.DIRECT, dest, now, g.name)
                                            val slots = RecipientPolicy.direct(devices, g.id, dest)
                                            if (slots.isEmpty() || !store.reserveDirect(message, slots, now)) -1
                                            else {
                                                val n = hub.start(peer, message, slots,packet.codec)
                                                if (n >= 0) {
                                                    active = message; pcm = ByteArrayOutputStream(); sequence = 0;codec=packet.codec
                                                    if (n > 0) store.preferDirectPreview(message, hub.preferred(peer, slots), now)
                                                }
                                                n
                                            }
                                        }
                                    }
                                    if (!peer.queue.trySend(DirectLivePacket("started", packet.id, recipients = count)).isSuccess) break
                                }
                                "frame" -> {
                                    val message = active ?: break
                                    require(packet.id == message.id && packet.sequence == sequence && packet.pcm.length <= 1720)
                                    val bytes = Base64.getDecoder().decode(packet.pcm)
                                    require(packet.codec==codec)
                                    val payload=if(codec==OPUS_CODEC) DeliveryAudio.framed(bytes) else bytes.also { require(it.size==1280) }
                                    val ok = authority.guestDeliveryAuthorized(hello.token) { _, devices ->
                                        hub.frame(peer, DirectLivePacket("frame", message.id, pcm = packet.pcm, sequence = sequence,codec=codec),
                                            devices.map { it.id }.toSet(), store.limits(config).deliveryMaxSeconds * 25)
                                    }
                                    if (!ok) break
                                    pcm.write(payload); sequence++
                                }
                                "end" -> {
                                    val message = active ?: continue
                                    require(packet.id == message.id)
                                    val ok = withContext(Dispatchers.IO) {
                                        authority.guestDeliveryAuthorized(hello.token) { g, devices ->
                                            val now = System.currentTimeMillis()
                                            hub.end(peer)
                                            val slots = RecipientPolicy.direct(devices, g.id, g.destination)
                                            if (pcm.size() == 0 || slots.isEmpty()) false
                                            else store.accept(message, pcm.toByteArray(), slots, now, authority.deliveryArchiveLocked(message),codec) in
                                                setOf(AcceptResult.ACCEPTED, AcceptResult.ALREADY_ACCEPTED)
                                        }
                                    }
                                    active = null; pcm.reset()
                                    if (!peer.queue.trySend(DirectLivePacket(if (ok) "accepted" else "failed", message.id)).isSuccess) break
                                }
                                else -> break
                            }
                        }
                    } finally { guard.cancel(); writer.cancel() }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Deny malformed or expired sessions without reflecting credentials. */ }
        finally { hub.detach(peer) }
        close(CloseReason(CloseReason.Codes.NORMAL, "Guest session ended"))
    }
}
