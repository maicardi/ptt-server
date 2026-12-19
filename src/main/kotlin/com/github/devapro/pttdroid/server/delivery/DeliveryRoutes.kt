package com.github.devapro.pttdroid.server.delivery

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.routing.TenantStore
import com.github.devapro.pttdroid.server.routing.TenantDenied
import com.github.devapro.pttdroid.server.routing.TOKEN_HEADER
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID

@Serializable private data class DirectContact(val nickname: String, val mobile: Boolean, val desktop: Boolean,
    val presenceKnown:Boolean,val mobileOnline:Boolean=false,val desktopOnline:Boolean=false,val recentlyOffline:Boolean=false,
    val dndState:String?=null,val dndSinceMs:Long?=null,val directUnheardCount:Int?=null, val recipientId:String?=null)
@Serializable private data class DeliveryCapabilities(val version: Int = 1, val direct: Boolean = true, val group: Boolean = true, val maxSeconds: Int, val retentionDays: Int, val liveDirect:Boolean = true, val opus:Boolean = true)
@Serializable private data class UploadAck(val id: String, val sha256: String)
private val deliveryLog=org.slf4j.LoggerFactory.getLogger("Delivery")
private fun ApplicationCall.logDeliveryFailure(status: HttpStatusCode) {
    // Never log headers, bodies, invitation codes or credentials.
    val id=parameters["messageId"]?.takeIf { runCatching { UUID.fromString(it).toString()==it }.getOrDefault(false) } ?: return
    deliveryLog.warn("DELIVERY REQUEST FAILED | id={} | status={}",id,status.value)
}
private class BodyTooLarge : IllegalArgumentException()

private suspend fun ApplicationCall.deliveryChecked(block: suspend () -> Unit) {
    response.header("Cache-Control", "no-store")
    try { block() }
    catch (_: TenantDenied) { logDeliveryFailure(HttpStatusCode.Forbidden); respond(HttpStatusCode.Forbidden) }
    catch (_: BodyTooLarge) { logDeliveryFailure(HttpStatusCode.PayloadTooLarge); respond(HttpStatusCode.PayloadTooLarge) }
    catch (_: TimeoutCancellationException) { logDeliveryFailure(HttpStatusCode.RequestTimeout); respond(HttpStatusCode.RequestTimeout) }
    catch (_: IllegalArgumentException) { logDeliveryFailure(HttpStatusCode.BadRequest); respond(HttpStatusCode.BadRequest) }
}

private suspend fun ApplicationCall.boundedAudio(max: Int, codec: String): ByteArray = withTimeout(30_000) {
    val channel = receiveChannel()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = channel.readAvailable(buffer,0,buffer.size)
        if(n < 0) break
        if(n == 0) continue
        if(n > max - out.size()) throw BodyTooLarge()
        out.write(buffer,0,n)
    }
    out.toByteArray().also { require(it.isNotEmpty() && (codec==OPUS_CODEC || it.size % 2 == 0)) }
}

/** Store-and-forward API. Live transmission reconciliation is not advertised here. */
internal fun Route.deliveryRoutes(config: ServerConfig, authority: TenantStore, store: DeliveryStore, liveHub: DirectLiveHub = DirectLiveHub()) {
    val permits = Semaphore(2)
    fun ApplicationCall.token() = request.headers[TOKEN_HEADER].orEmpty()
    fun ApplicationCall.tenant() = parameters["tenantId"].orEmpty()
    fun ApplicationCall.messageId() = parameters["messageId"].orEmpty().also { require(UUID.fromString(it).toString()==it) }
    fun ApplicationCall.slot() = parameters["slot"].orEmpty().also { require(it in setOf("MOBILE","DESKTOP") || it.matches(Regex("device:[0-9a-f-]{36}"))) }

    route("/delivery") {
        directLiveSocket(config,authority,store,liveHub)
        get("/capabilities") { call.deliveryChecked {
            authority.deliveryAuthorized(call.token(),call.tenant()) { _,_ -> Unit }
            call.respond(DeliveryCapabilities(maxSeconds=store.limits(config).deliveryMaxSeconds, retentionDays=store.limits(config).deliveryRetentionDays))
        } }
        post("/presence/{sessionId}/withdraw") { call.deliveryChecked {
            val session=call.parameters["sessionId"].orEmpty()
            require(UUID.fromString(session).toString()==session)
            val requested=call.request.headers["X-PTT-Withdrawn-Ms"]?.toLongOrNull() ?: throw IllegalArgumentException()
            require(requested>=0)
            withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                    store.withdrawSession(call.tenant(),actor,session,requested,System.currentTimeMillis(),
                        store.limits(config).deliveryGroupGraceMinutes*60000L)
                }
            }
            // Idempotent, including historical sessions already pruned. Never disclose
            // whether a session belonging to another device exists.
            call.respond(HttpStatusCode.NoContent)
        } }
        // The authenticated device reports only its own state. Legacy clients omit this.
        post("/presence/dnd") { call.deliveryChecked {
            val active=when(call.request.headers["X-PTT-DND"]) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException()
            }
            authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                liveHub.reportDnd(call.tenant(),actor,active,System.currentTimeMillis())
            }
            call.respond(HttpStatusCode.NoContent)
        } }
        get("/contacts") { call.deliveryChecked {
            val contacts = withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,devices ->
                    val now=System.currentTimeMillis()
                    val (directOnline,directRecent)=liveHub.presence(call.tenant(),now)
                    val recent=store.recentPresence(call.tenant(),now-RecipientPolicy.DEFAULT_GRACE_MS)
                    val unheard=store.directUnheard(call.tenant(),now)
                    devices.filter { it.id!=actor && it.deviceClass!=null && (devices.firstOrNull { d -> d.id==actor }?.accountId == null || it.accountId != devices.first { d -> d.id==actor }.accountId) }.groupBy { it.accountId ?: RecipientPolicy.normalize(it.nickname) }.values.map { group ->
                        val online=group.filter { it.listening || it.id in directOnline }
                        val reports=online.map { liveHub.dndReport(call.tenant(),it.id,now) }
                        val active=reports.filterNotNull().filter { it.active }
                        val dnd=when {
                            online.isEmpty() || reports.all { it==null } -> "UNKNOWN"
                            active.isNotEmpty() && reports.any { it?.active==false } -> "PARTIAL"
                            reports.any { it==null } -> "UNKNOWN"
                            active.size==online.size -> "ON"
                            else -> "OFF"
                        }
                        DirectContact(group.first().nickname,group.any { it.deviceClass==DeviceClass.MOBILE },group.any { it.deviceClass==DeviceClass.DESKTOP },
                            presenceKnown=true,mobileOnline=online.any { it.deviceClass==DeviceClass.MOBILE },desktopOnline=online.any { it.deviceClass==DeviceClass.DESKTOP },
                            recentlyOffline=online.isEmpty() && group.any { it.id in recent || it.id in directRecent },
                            dndState=dnd,dndSinceMs=active.mapNotNull { it.since }.minOrNull(),
                            directUnheardCount=group.flatMap { unheard[it.id].orEmpty() }.toSet().size, recipientId=group.first().accountId)
                    }.sortedWith(compareBy<DirectContact>({ if(it.mobileOnline || it.desktopOnline) 0 else if(it.recentlyOffline) 1 else 2 },{RecipientPolicy.normalize(it.nickname)}))
                }
            }
            call.respond(contacts)
        } }
        for(codec in listOf(PCM_CODEC,OPUS_CODEC)) {
        val prefix=if(codec==OPUS_CODEC) "/opus" else ""
        put("$prefix/direct/{messageId}") { call.deliveryChecked {
            val id=call.messageId()
            val encoded=call.request.headers["X-PTT-Recipient-Encoded"]
            require(encoded==null || encoded.length<=512)
            val recipient=if(encoded!=null) java.net.URLDecoder.decode(encoded, Charsets.UTF_8) else call.request.headers["X-PTT-Recipient"].orEmpty()
            val recipientId=call.request.headers["X-PTT-Recipient-Id"]?.also { require(UUID.fromString(it).toString()==it) }
            val dest=RecipientPolicy.normalize(recipient)
            require(dest.length in 1..32 && dest.none { it.isISOControl() })
            val created=call.request.headers["X-PTT-Created-Ms"]?.toLongOrNull() ?: throw IllegalArgumentException()
            val expected=call.request.headers["X-PTT-SHA256"].orEmpty()
            require(expected.matches(Regex("[0-9a-f]{64}")))
            authority.deliveryAuthorized(call.token(),call.tenant()) { _,_ -> Unit }
            if (!permits.tryAcquire()) { call.logDeliveryFailure(HttpStatusCode.ServiceUnavailable); call.respond(HttpStatusCode.ServiceUnavailable); return@deliveryChecked }
            try {
                val pcm=call.boundedAudio(store.limits(config).deliveryMaxSeconds*32000,codec)
                val hash=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it.toInt() and 255) }
                require(hash==expected)
                val result=withContext(Dispatchers.IO) {
                    authority.deliveryAuthorized(call.token(),call.tenant()) { actor,devices ->
                        val now=System.currentTimeMillis()
                        if(store.status(call.tenant(),actor,id)==null)
                            require(created in (now-store.limits(config).deliveryRetentionDays*86400000L).coerceAtLeast(0)..now+300000)
                        val message=DeliveryMessage(id,call.tenant(),actor,DestinationKind.DIRECT,dest,created,devices.first { it.id==actor }.nickname)
                        val slots=RecipientPolicy.direct(devices,actor,dest,recipientId)
                        // A retry must still ACK if the original snapshot exists, even after a nickname change.
                        if (slots.isEmpty() && store.status(call.tenant(),actor,id)==null && !store.hasDirectReservation(id)) null
                        else store.accept(message,pcm,slots,now,authority.deliveryArchiveLocked(message),codec)
                    }
                }
                deliveryLog.info("DELIVERY UPLOAD | kind=DIRECT | id={} | result={} | bytes={}",id,result,pcm.size)
                when(result) {
                    AcceptResult.ACCEPTED, AcceptResult.ALREADY_ACCEPTED -> call.respond(UploadAck(id,hash))
                    AcceptResult.CONFLICT -> call.respond(HttpStatusCode.Conflict)
                    AcceptResult.QUOTA_EXCEEDED -> call.respond(HttpStatusCode.InsufficientStorage)
                    null -> call.respond(HttpStatusCode.NotFound)
                }
            } finally { permits.release() }
        } }
        // Deferred-only group transmissions. Live burst reconciliation will use a separate
        // negotiated message identifier; never silently upload a live burst twice.
        put("$prefix/group/{channel}/{messageId}") { call.deliveryChecked {
            val id=call.messageId()
            val channel=call.parameters["channel"]?.toIntOrNull() ?: throw IllegalArgumentException()
            require(channel in 1..20)
            val created=call.request.headers["X-PTT-Created-Ms"]?.toLongOrNull() ?: throw IllegalArgumentException()
            val expected=call.request.headers["X-PTT-SHA256"].orEmpty()
            require(expected.matches(Regex("[0-9a-f]{64}")))
            authority.deliveryAuthorized(call.token(),call.tenant()) { _,_ -> Unit }
            if(!permits.tryAcquire()) { call.logDeliveryFailure(HttpStatusCode.ServiceUnavailable); call.respond(HttpStatusCode.ServiceUnavailable); return@deliveryChecked }
            try {
                val pcm=call.boundedAudio(store.limits(config).deliveryMaxSeconds*32000,codec)
                val hash=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it.toInt() and 255) }
                require(hash==expected)
                val result=withContext(Dispatchers.IO) {
                    authority.deliveryAuthorized(call.token(),call.tenant()) { actor,devices ->
                        val now=System.currentTimeMillis()
                        require(created in (now-store.limits(config).deliveryRetentionDays*86400000L).coerceAtLeast(0)..now+300000)
                        val epoch=authority.deliveryEpochLocked(call.tenant(),channel) ?: throw TenantDenied()
                        val message=DeliveryMessage(id,call.tenant(),actor,DestinationKind.GROUP,channel.toString(),created,
                            devices.first { it.id==actor }.nickname,epoch)
                        if(store.status(call.tenant(),actor,id)!=null) store.accept(message,pcm,emptyList(),now,codec=codec)
                        else {
                            if(!store.senderTunedAt(call.tenant(),channel,actor,created,epoch)) throw TenantDenied()
                            val at=minOf(created,now)
                            val authorized=devices.map { it.id }.toSet()
                            val present=store.groupPresenceAt(call.tenant(),channel,at,store.limits(config).deliveryGroupGraceMinutes*60000L,epoch)
                                .filter { it.id in authorized }
                            val slots=RecipientPolicy.group(present,actor,message.senderName.orEmpty(),at,store.limits(config).deliveryGroupGraceMinutes*60000L)
                            store.accept(message,pcm,slots,now,authority.deliveryArchiveLocked(message),codec)
                        }
                    }
                }
                deliveryLog.info("DELIVERY UPLOAD | kind=GROUP | id={} | result={} | bytes={}",id,result,pcm.size)
                when(result) {
                    AcceptResult.ACCEPTED, AcceptResult.ALREADY_ACCEPTED -> call.respond(UploadAck(id,hash))
                    AcceptResult.CONFLICT -> call.respond(HttpStatusCode.Conflict)
                    AcceptResult.QUOTA_EXCEEDED -> call.respond(HttpStatusCode.InsufficientStorage)
                }
            } finally { permits.release() }
        } }
        }
        get("/pending") { call.deliveryChecked {
            val pending=withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                    val epochs=buildMap { for(channel in 1..20) authority.deliveryEpochLocked(call.tenant(),channel)?.let { put(channel,it) } }
                    store.pending(call.tenant(),actor,System.currentTimeMillis(),groupEpochs=epochs,opus=call.request.headers[DELIVERY_OPUS_HEADER]=="1")
                }
            }
            call.respond(pending)
        } }
        get("/messages/{messageId}/{slot}/audio") { call.deliveryChecked {
            val id=call.messageId(); val slot=call.slot()
            if(!permits.tryAcquire()) { call.logDeliveryFailure(HttpStatusCode.ServiceUnavailable); call.respond(HttpStatusCode.ServiceUnavailable); return@deliveryChecked }
            try {
                val pcm=withContext(Dispatchers.IO) {
                    authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                        val policy=store.destinationPolicy(call.tenant(),id)
                    if(policy!=null && (policy.second==null || authority.deliveryEpochLocked(call.tenant(),policy.first)!=policy.second)) throw TenantDenied()
                    store.payload(call.tenant(),actor,id,slot,System.currentTimeMillis(),opus=call.request.headers[DELIVERY_OPUS_HEADER]=="1")
                    }
                }
                if(pcm==null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(pcm,ContentType.Application.OctetStream)
            } finally { permits.release() }
        } }
        post("/messages/{messageId}/{slot}/ack") { call.deliveryChecked {
            val id=call.messageId(); val slot=call.slot()
            val hash=call.request.headers["X-PTT-SHA256"].orEmpty()
            require(hash.matches(Regex("[0-9a-f]{64}")))
            val ok=withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                    val policy=store.destinationPolicy(call.tenant(),id)
                    if(policy!=null && (policy.second==null || authority.deliveryEpochLocked(call.tenant(),policy.first)!=policy.second)) throw TenantDenied()
                    store.acknowledge(call.tenant(),actor,id,slot,hash,System.currentTimeMillis())
                }
            }
            call.respond(if(ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        } }
        post("/messages/{messageId}/{slot}/listened") { call.deliveryChecked {
            val id=call.messageId(); val slot=call.slot()
            val ok=withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ ->
                    val policy=store.destinationPolicy(call.tenant(),id)
                    if(policy!=null && (policy.second==null || authority.deliveryEpochLocked(call.tenant(),policy.first)!=policy.second)) throw TenantDenied()
                    store.listened(call.tenant(),actor,id,slot,System.currentTimeMillis())
                }
            }
            call.respond(if(ok) HttpStatusCode.NoContent else HttpStatusCode.Conflict)
        } }
        get("/sent/{messageId}") { call.deliveryChecked {
            val id=call.messageId()
            val status=withContext(Dispatchers.IO) {
                authority.deliveryAuthorized(call.token(),call.tenant()) { actor,_ -> store.status(call.tenant(),actor,id) }
            }
            if(status==null) call.respond(HttpStatusCode.NotFound) else call.respond(status)
        } }
    }
}
