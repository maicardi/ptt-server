package com.github.devapro.pttdroid.server.delivery

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.routing.TenantDenied
import com.github.devapro.pttdroid.server.routing.TenantStore
import com.github.devapro.pttdroid.server.routing.TOKEN_HEADER
import com.github.devapro.pttdroid.server.routing.readGuestHello
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.Base64

/** Dedicated negotiated wire protocol; legacy group WebSockets are untouched. */
@Serializable internal data class DirectLivePacket(
    val type:String,val id:String="",val recipient:String="",val createdAt:Long=0,
    val senderId:String="",val senderName:String="",val slot:String="",val pcm:String="",
    val sequence:Int=0,val recipients:Int=0,val codec:String=PCM_CODEC,val recipientId:String?=null,val alerts:Boolean=false,val tone:Int=0,
    val phone:Boolean=false,val sdp:String="",val reason:String="",val iceUrls:List<String> = emptyList(),val iceUser:String="",val icePassword:String="",
)
internal class DirectLiveHub {
    private val log=org.slf4j.LoggerFactory.getLogger("DirectLive")
    internal class Peer(val tenant:String,val device:String,val opus:Boolean,val alerts:Boolean,val alertsOnly:Boolean,val phone:Boolean=false) {
        val queue=Channel<DirectLivePacket>(64)
        var receiving:String?=null
        var sending:Burst?=null
    }
    internal data class Burst(val id:String,val targets:MutableList<Peer>,var frames:Int=0,val codec:String=PCM_CODEC,val decoder:DeliveryAudio.Decoder?=null)
    private val peers=mutableMapOf<Pair<String,String>,Peer>()
    private val phones=PhoneHub()
    private val lastAlert=mutableMapOf<Pair<String,String>,Long>()
    private val recentlySeen=mutableMapOf<Pair<String,String>,Long>()
    internal data class DndReport(val active:Boolean,val since:Long?,val updated:Long)
    private val dndReports=mutableMapOf<Pair<String,String>,DndReport>()
    @Synchronized fun reportDnd(tenant:String,device:String,active:Boolean,now:Long) {
        dndReports.entries.removeAll { now-it.value.updated>90_000 }
        val key=tenant to device
        val old=dndReports[key]
        val since=if(!active) null else if(old?.active==true) old.since ?: now else now
        dndReports[key]=DndReport(active,since,now)
        if(dndReports.size>10000) dndReports.minByOrNull { it.value.updated }?.key?.let { dndReports.remove(it) }
    }
    @Synchronized fun dndReport(tenant:String,device:String,now:Long):DndReport? =
        dndReports[tenant to device]?.takeIf { now-it.updated<=60_000 }

    @Synchronized fun presence(tenant:String,now:Long):Pair<Set<String>,Map<String,Long>> {
        recentlySeen.entries.removeAll { now-it.value>RecipientPolicy.DEFAULT_GRACE_MS }
        return peers.keys.filter { it.first==tenant }.map { it.second }.toSet() to
            recentlySeen.filterKeys { it.first==tenant }.mapKeys { it.key.second }
    }
    @Synchronized fun attach(tenant:String,device:String,opus:Boolean=false,alerts:Boolean=false,alertsOnly:Boolean=false,phone:Boolean=false):Peer {
        val p=Peer(tenant,device,opus,alerts,alertsOnly,phone && !alertsOnly)
        peers[tenant to device]?.let(::detach)
        peers[tenant to device]=p
        return p
    }
    @Synchronized fun detach(p:Peer) {
        phones.detach(p)
        end(p)
        if(peers[p.tenant to p.device]===p) {
            peers.remove(p.tenant to p.device)
            val now=System.currentTimeMillis()
            recentlySeen.entries.removeAll { now-it.value>RecipientPolicy.DEFAULT_GRACE_MS }
            recentlySeen[p.tenant to p.device]=now
            if(recentlySeen.size>10000) recentlySeen.minByOrNull { it.value }?.key?.let { recentlySeen.remove(it) }
        }
        p.queue.cancel()
    }
    @Synchronized fun phoneInvite(p:Peer,id:String,sender:RadioDevice,devices:List<RadioDevice>,targets:Set<String>,now:Long) {
        if(peers[p.tenant to p.device]!==p || !p.phone)return
        phones.invite(p,id,sender,devices,targets.mapNotNull { peers[p.tenant to it] },now)
    }
    @Synchronized fun phoneSignal(p:Peer,packet:DirectLivePacket,devices:List<RadioDevice>,now:Long) {
        if(peers[p.tenant to p.device]===p && p.phone)phones.signal(p,packet,devices,now)
    }
    @Synchronized fun phoneCheck(p:Peer,devices:List<RadioDevice>,now:Long){ phones.check(p,devices,now) }
    @Synchronized fun phoneResume(p:Peer,devices:List<RadioDevice>,now:Long){if(peers[p.tenant to p.device]===p)phones.resume(p,devices,now)}
    /** Ephemeral control event, no delivery reservation, archive or voice floor. */
    @Synchronized fun alert(p:Peer,id:String,tone:Int,senderId:String,senderName:String,senderAccount:String,targets:Set<String>,now:Long):Int {
        if(!p.alerts || peers[p.tenant to p.device]!==p || tone !in 0..5) return -1
        lastAlert.entries.removeAll { now-it.value>60_000 }
        val key=p.tenant to senderAccount
        if(lastAlert[key]?.let { now-it<3000 }==true) return -1
        if(lastAlert.size>=10000 && key !in lastAlert) return -1
        lastAlert[key]=now
        return targets.count { target ->
            val receiver=peers[p.tenant to target]
            receiver!=null && receiver!==p && receiver.alerts &&
                receiver.queue.trySend(DirectLivePacket("call_alert",id,senderId=senderId,senderName=senderName,tone=tone)).isSuccess
        }
    }

    @Synchronized fun start(p:Peer,message:DeliveryMessage,slots:List<DeliverySlot>,codec:String=PCM_CODEC):Int {
        if(codec !in setOf(PCM_CODEC,OPUS_CODEC) || (codec==OPUS_CODEC && !p.opus)) return -1
        if(p.alertsOnly || peers[p.tenant to p.device]!==p || p.sending!=null || p.receiving!=null) return -1
        val targets=mutableListOf<Peer>()
        for(slot in slots) {
            val receiver=slot.candidates.sorted().asSequence().mapNotNull{peers[p.tenant to it]}
                .firstOrNull{it!==p && !it.alertsOnly && it.receiving==null && it.sending==null} ?: continue
            if(receiver.queue.trySend(DirectLivePacket("begin",message.id,message.destination,message.createdAt,
                message.senderId,message.senderName.orEmpty(),slot.key,codec=if(receiver.opus) codec else PCM_CODEC)).isSuccess) {
                receiver.receiving=message.id
                targets.add(receiver)
            }
        }
        p.sending=Burst(message.id,targets,codec=codec,decoder=if(codec==OPUS_CODEC) DeliveryAudio.Decoder() else null)
        log.info("DIRECT LIVE START | id={} | sender={} | targets={} | codec={}",message.id,p.device,targets.size,codec)
        return targets.size
    }
    @Synchronized fun preferred(p:Peer,slots:List<DeliverySlot>):Map<String,String> {
        val targets=p.sending?.targets.orEmpty().map { it.device }.toSet()
        return slots.mapNotNull { slot -> slot.candidates.firstOrNull { it in targets }?.let { slot.key to it } }.toMap()
    }
    @Synchronized fun frame(p:Peer,packet:DirectLivePacket,authorized:Set<String>,maxFrames:Int):Boolean {
        val burst=p.sending ?: return false
        if(packet.id!=burst.id || packet.sequence!=burst.frames || burst.frames>=maxFrames) {end(p);return false}
        require(packet.codec==burst.codec && packet.pcm.length<=1720)
        val audio=Base64.getDecoder().decode(packet.pcm)
        val legacy=if(burst.codec==OPUS_CODEC) {
            // Validate and advance decoder for the entire burst; old receivers get identical
            // PCM to the canonical legacy view produced during durable acceptance.
            packet.copy(pcm=Base64.getEncoder().encodeToString(requireNotNull(burst.decoder).decode(audio)),codec=PCM_CODEC)
        } else { require(audio.size==DeliveryAudio.PCM_FRAME_BYTES); packet }
        burst.frames++
        val previousCount=burst.targets.size
        val it=burst.targets.iterator()
        while(it.hasNext()) {
            val target=it.next()
            if(target.device !in authorized || peers[target.tenant to target.device]!==target ||
                !target.queue.trySend(if(target.opus) packet else legacy).isSuccess) {
                target.receiving=null
                // Close congested or revoked previews; never lose a frame silently and
                // subsequently label the preview as complete.
                target.queue.cancel()
                it.remove()
            }
        }
        if(previousCount!=burst.targets.size && !p.queue.trySend(DirectLivePacket("audience",burst.id,recipients=burst.targets.size)).isSuccess) {
            end(p);p.queue.cancel();return false
        }
        return true
    }
    @Synchronized fun end(p:Peer) {
        val b=p.sending ?: return
        p.sending=null
        log.info("DIRECT LIVE END | id={} | sender={} | packets={} | targets={}",b.id,p.device,b.frames,b.targets.size)
        for(t in b.targets) {
            if(t.receiving==b.id) {
                t.receiving=null
                if(!t.queue.trySend(DirectLivePacket("end",b.id,sequence=b.frames)).isSuccess) t.queue.cancel()
            }
        }
    }
}

internal fun Route.directLiveSocket(config:ServerConfig,authority:TenantStore,store:DeliveryStore,hub:DirectLiveHub,browser:Boolean=false) {
    val json=Json { ignoreUnknownKeys=true;encodeDefaults=true }
    webSocket(if(browser) "/web/direct/{tenantId}" else "/live") {
        val tenant=call.parameters["tenantId"].orEmpty()
        val hello = if (browser) readGuestHello() else null
        if (browser && hello == null) { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY,"Access denied")); return@webSocket }
        val token=hello?.token ?: call.request.headers[TOKEN_HEADER].orEmpty()
        val peer=try { authority.deliveryAuthorized(token,tenant){actor,_->hub.attach(tenant,actor,hello?.opus ?: (call.request.headers[DELIVERY_OPUS_HEADER]=="1"),hello?.alerts ?: (call.request.headers["X-PTT-Alerts"]=="1"),hello?.alertsOnly==true,!browser && call.request.headers["X-PTT-Phone"]=="1")} }
        catch(_:TenantDenied){close(CloseReason(CloseReason.Codes.VIOLATED_POLICY,"Access denied"));return@webSocket}
        val writer=launch {
            try {
                for(p in peer.queue) outgoing.send(Frame.Text(json.encodeToString(DirectLivePacket.serializer(),p)))
            } finally { this@webSocket.coroutineContext[Job]?.cancel() }
        }
        val guard = launch {
            while (isActive) {
                delay(500L)
                try { authority.deliveryAuthorized(token,tenant) { _,devices -> hub.phoneCheck(peer,devices,System.currentTimeMillis()) } }
                catch (_: TenantDenied) { this@webSocket.coroutineContext[Job]?.cancel(); break }
            }
        }
        try {
            peer.queue.trySend(DirectLivePacket("ready",codec=if(peer.opus) OPUS_CODEC else PCM_CODEC,alerts=peer.alerts,phone=peer.phone))
            if(peer.phone)authority.deliveryAuthorized(token,tenant){_,devices->hub.phoneResume(peer,devices,System.currentTimeMillis())}
            for(frame in incoming) {
                if(frame !is Frame.Text || frame.data.size>(if(peer.phone) 16384 else 4096)) break
                val p=json.decodeFromString(DirectLivePacket.serializer(),frame.readText())
                if(peer.alertsOnly && p.type!="call_alert") break
                if(frame.data.size>4096 && p.type !in setOf("phone_offer","phone_answer"))break
                when(p.type) {
                    "phone_invite" -> {
                        if(!peer.phone)break
                        require(UUID.fromString(p.id).toString()==p.id)
                        val recipientId=p.recipientId?.also { require(UUID.fromString(it).toString()==it) }
                        val dest=RecipientPolicy.normalize(p.recipient)
                        require(dest.length in 1..32 && dest.none(Char::isISOControl))
                        authority.deliveryAuthorized(token,tenant) { actor,devices ->
                            val sender=devices.first { it.id==actor }
                            hub.phoneInvite(peer,p.id,sender,devices,RecipientPolicy.alertTargets(devices,actor,dest,recipientId),System.currentTimeMillis())
                        }
                    }
                    "phone_accept","phone_decline","phone_end","phone_offer","phone_answer" -> {
                        if(!peer.phone)break
                        require(UUID.fromString(p.id).toString()==p.id)
                        authority.deliveryAuthorized(token,tenant) { _,devices -> hub.phoneSignal(peer,p,devices,System.currentTimeMillis()) }
                    }
                    "call_alert" -> {
                        require(UUID.fromString(p.id).toString()==p.id && p.tone in 0..5)
                        val recipientId=p.recipientId?.also { require(UUID.fromString(it).toString()==it) }
                        val dest=RecipientPolicy.normalize(p.recipient)
                        require(dest.length in 1..32 && dest.none(Char::isISOControl))
                        val count=authority.deliveryAuthorized(token,tenant) { actor,devices ->
                            val sender=devices.first { it.id==actor }
                            val targets=RecipientPolicy.alertTargets(devices,actor,dest,recipientId)
                            hub.alert(peer,p.id,p.tone,actor,sender.nickname,sender.accountId ?: actor,targets,System.currentTimeMillis())
                        }
                        if(!peer.queue.trySend(DirectLivePacket("call_result",p.id,recipients=count)).isSuccess) break
                    }
                    "start" -> {
                        require(UUID.fromString(p.id).toString()==p.id)
                        val recipientId=p.recipientId?.also { require(UUID.fromString(it).toString()==it) }
                        val dest=RecipientPolicy.normalize(p.recipient)
                        require(dest.length in 1..32 && dest.none(Char::isISOControl))
                        val n=withContext(Dispatchers.IO) {
                            authority.deliveryAuthorized(token,tenant) { actor,devices ->
                                val slots=RecipientPolicy.direct(devices,actor,dest,recipientId)
                                val message=DeliveryMessage(p.id,tenant,actor,DestinationKind.DIRECT,dest,p.createdAt,devices.first{it.id==actor}.nickname)
                                if(slots.isEmpty() || !store.reserveDirect(message,slots,System.currentTimeMillis())) -1
                                else {
                                    val count=hub.start(peer,message,slots,p.codec)
                                    if(count>0) store.preferDirectPreview(message,hub.preferred(peer,slots),System.currentTimeMillis())
                                    count
                                }
                            }
                        }
                        if(!peer.queue.trySend(DirectLivePacket("started",p.id,recipients=n)).isSuccess) break
                    }
                    "frame" -> {
                        require(p.pcm.length<=1720 && p.codec in setOf(PCM_CODEC,OPUS_CODEC))
                        val ok=authority.deliveryAuthorized(token,tenant){_,devices->
                            hub.frame(peer,DirectLivePacket("frame",p.id,pcm=p.pcm,sequence=p.sequence,codec=p.codec),devices.map{it.id}.toSet(),store.limits(config).deliveryMaxSeconds*25)
                        }
                        if(!ok) break
                    }
                    "end" -> { authority.deliveryAuthorized(token,tenant){_,_->hub.end(peer)} }
                    else -> break
                }
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){ /* Local sender outbox remains authoritative on any failure. */ }
        finally { hub.detach(peer);writer.cancel();guard.cancel() }
    }
}
