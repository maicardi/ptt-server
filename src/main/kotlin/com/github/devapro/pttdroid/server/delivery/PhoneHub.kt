package com.github.devapro.pttdroid.server.delivery

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Ephemeral signaling only: never touches DeliveryStore or the audio archive.
 * All access is serialized by DirectLiveHub. A call reserves both user accounts;
 * first acceptance wins, even when several devices ring concurrently.
 */
internal class PhoneHub {
    private val log=org.slf4j.LoggerFactory.getLogger("Phone")
    private data class Call(val id:String,var caller:DirectLiveHub.Peer,val sender:RadioDevice,
        val targetAccount:String,val ringing:MutableSet<DirectLiveHub.Peer>,val created:Long,
        var callee:DirectLiveHub.Peer?=null,var accepted:Long=0,var offered:Boolean=false,var answered:Boolean=false,var callerLostAt:Long?=null,var calleeLostAt:Long?=null)
    private val calls=mutableMapOf<Pair<String,String>,Call>()
    private val lastInvite=mutableMapOf<String,Long>()
    private fun account(d:RadioDevice)=d.accountId ?: d.id
    private fun busy(account:String)=calls.values.any { account(it.sender)==account || it.targetAccount==account }
    private fun send(p:DirectLiveHub.Peer,packet:DirectLivePacket):Boolean {
        val ok=p.queue.trySend(packet).isSuccess
        if(!ok)p.queue.cancel()
        return ok
    }
    private fun failure(p:DirectLiveHub.Peer,id:String,reason:String)=send(p,DirectLivePacket("phone_end",id,reason=reason))
    private fun finish(c:Call,reason:String){
        if(calls.remove(c.caller.tenant to c.id)!==c)return
        failure(c.caller,c.id,reason)
        (c.ringing+listOfNotNull(c.callee)).forEach { failure(it,c.id,reason) }
        log.info("PHONE END | id={} | reason={} | answered={}",c.id,reason,c.answered)
    }
    private fun reap(now:Long){
        lastInvite.entries.removeAll { now-it.value>60_000 }
        calls.values.toList().forEach { c ->
            val timeout=if(c.callee==null)now-c.created>30_000 else if(!c.answered)now-c.accepted>45_000 else now-c.accepted>4*3600_000L
            if(c.callerLostAt?.let{now-it>15_000}==true || c.calleeLostAt?.let{now-it>15_000}==true)finish(c,"disconnected")
            else if(timeout)finish(c,"timeout")
        }
    }
    fun invite(p:DirectLiveHub.Peer,id:String,sender:RadioDevice,devices:List<RadioDevice>,targets:List<DirectLiveHub.Peer>,now:Long){
        reap(now)
        val a=account(sender)
        if(!p.phone || busy(a) || calls.size>=1000 || lastInvite.size>=10000 || lastInvite[a]?.let { now-it<2000 }==true){failure(p,id,"busy");return}
        lastInvite[a]=now
        val candidates=targets.filter { it.phone && it.tenant==p.tenant && it!==p }.toSet()
        val accounts=devices.filter { d->candidates.any {it.device==d.id} }.map(::account).distinct()
        val target=accounts.singleOrNull()
        if(target==null || target==a){failure(p,id,"unavailable");return}
        if(busy(target)){failure(p,id,"busy");return}
        val key=p.tenant to id
        if(calls.containsKey(key)){failure(p,id,"busy");return}
        val c=Call(id,p,sender,target,mutableSetOf(),now)
        calls[key]=c
        for(candidate in candidates)if(send(candidate,DirectLivePacket("phone_ring",id,senderId=sender.id,senderName=sender.nickname)))c.ringing.add(candidate)
        if(c.ringing.isEmpty()){finish(c,"unavailable");return}
        if(!send(p,DirectLivePacket("phone_ringing",id,recipients=c.ringing.size)))finish(c,"disconnected")
        else log.info("PHONE RING | id={} | devices={}",id,c.ringing.size)
    }
    private fun config(type:String,id:String,now:Long):DirectLivePacket {
        // coturn REST credentials are short lived; the shared secret never leaves this process.
        val stun=System.getenv("PTT_PHONE_STUN_URL")?.trim()?.takeIf{it.startsWith("stun:")||it.startsWith("stuns:")} ?: "stun:stun.l.google.com:19302"
        val turn=System.getenv("PTT_PHONE_TURN_URL")?.trim()?.takeIf{it.startsWith("turn:")||it.startsWith("turns:")}
        val secret=System.getenv("PTT_PHONE_TURN_SECRET")?.takeIf{it.length>=16}
        if(turn==null || secret==null)return DirectLivePacket(type,id,iceUrls=listOf(stun))
        val username="${now/1000+3600}:$id"
        val mac=Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8),"HmacSHA1"))
        return DirectLivePacket(type,id,iceUrls=listOf(stun,turn),iceUser=username,icePassword=Base64.getEncoder().encodeToString(mac.doFinal(username.toByteArray(Charsets.UTF_8))))
    }
    fun signal(p:DirectLiveHub.Peer,packet:DirectLivePacket,devices:List<RadioDevice>,now:Long){
        reap(now)
        val c=calls[p.tenant to packet.id] ?: return
        val authorized=devices.associateBy { it.id }
        if(authorized[c.caller.device]?.let(::account)!=account(c.sender) ||
            (c.callee!=null && authorized[c.callee!!.device]?.let(::account)!=c.targetAccount)){finish(c,"access");return}
        val callee=c.callee
        when(packet.type){
            "phone_accept" -> if(callee==null && p in c.ringing && authorized[p.device]?.let(::account)==c.targetAccount){
                c.callee=p;c.accepted=now
                (c.ringing-p).forEach { failure(it,c.id,"answered_elsewhere") }
                c.ringing.clear()
                val a=config("phone_accepted",c.id,now)
                if(!send(c.caller,a) || !send(p,a))finish(c,"disconnected")
            }
            "phone_decline","phone_end" -> {
                if(p===c.caller || p===callee)finish(c,if(callee==null)"cancelled" else "ended")
                else if(callee==null && c.ringing.remove(p)){
                    failure(p,c.id,"declined")
                    if(c.ringing.isEmpty())finish(c,"declined")
                }
            }
            "phone_offer","phone_answer" -> {
                if(callee==null || (p!==c.caller && p!==callee) || packet.sdp.length !in 1..12000 || !packet.sdp.startsWith("v=0"))return
                val media=packet.sdp.lineSequence().filter{it.startsWith("m=")}.toList()
                if(media.size!=1 || !media.single().startsWith("m=audio ")){finish(c,"media");return}
                val dest=when {
                    packet.type=="phone_offer" && p===c.caller && !c.offered -> {c.offered=true;callee}
                    packet.type=="phone_answer" && p===callee && c.offered && !c.answered -> {c.answered=true;c.caller}
                    else -> return
                }
                // Never forward client-supplied identity or credentials.
                if(!send(dest,DirectLivePacket(packet.type,c.id,sdp=packet.sdp)))finish(c,"disconnected")
            }
        }
    }
    fun detach(p:DirectLiveHub.Peer,now:Long=System.currentTimeMillis()){
        calls.values.toList().forEach { c->
            if(p===c.caller || p===c.callee){
                if(!c.answered)finish(c,"disconnected")
                else if(p===c.caller)c.callerLostAt=now else c.calleeLostAt=now
            } else if(c.ringing.remove(p) && c.ringing.isEmpty() && c.callee==null)finish(c,"unavailable")
        }
    }
    /** A short signaling interruption must not stop an established WebRTC session. Resume
     * only the same authenticated tenant/device/account, never a different ringing device. */
    fun resume(p:DirectLiveHub.Peer,devices:List<RadioDevice>,now:Long){
        reap(now)
        if(!p.phone)return
        val owner=devices.firstOrNull{it.id==p.device}?.let(::account) ?: return
        val c=calls.values.firstOrNull{it.caller.tenant==p.tenant && it.answered &&
            ((it.caller.device==p.device && it.callerLostAt!=null && account(it.sender)==owner) ||
                (it.callee?.device==p.device && it.calleeLostAt!=null && it.targetAccount==owner))} ?: return
        if(c.caller.device==p.device){c.caller=p;c.callerLostAt=null}
        else {c.callee=p;c.calleeLostAt=null}
        if(!send(p,DirectLivePacket("phone_resumed",c.id)))finish(c,"disconnected")
        else log.info("PHONE SIGNAL RESUMED | id={}",c.id)
    }
    fun check(p:DirectLiveHub.Peer,devices:List<RadioDevice>,now:Long){
        reap(now)
        val authorized=devices.associateBy{it.id}
        calls.values.filter { it.caller.tenant==p.tenant && (p===it.caller || p===it.callee || p in it.ringing) }.toList().forEach { c->
            if(authorized[c.caller.device]?.let(::account)!=account(c.sender) ||
                (c.callee!=null && authorized[c.callee!!.device]?.let(::account)!=c.targetAccount))finish(c,"access")
            else {
                val removed=c.ringing.filter { authorized[it.device]?.let(::account)!=c.targetAccount }
                removed.forEach { c.ringing.remove(it);failure(it,c.id,"access") }
                if(c.callee==null && c.ringing.isEmpty())finish(c,"unavailable")
            }
        }
    }
}
