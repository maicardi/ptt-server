package com.github.devapro.pttdroid.server.delivery
import kotlin.test.*
class PhoneHubTest {
    @Test fun firstAnswerWinsAndOnlySelectedPeersExchangeSdp(){
        val now=System.currentTimeMillis()
        val h=DirectLiveHub()
        val a=h.attach("t","a",phone=true);val b=h.attach("t","b",phone=true)
        val c=h.attach("t","c",phone=true);val old=h.attach("t","old")
        val foreign=h.attach("other","b",phone=true)
        fun device(id:String,account:String)=RadioDevice(id,id,DeviceClass.MOBILE,0,true,accountId=account)
        val d=listOf(device("a","A"),device("b","B"),device("c","B"),device("old","B"))
        h.phoneInvite(a,"id",d[0],d,setOf("b","c","old"),now)
        assertEquals("phone_ringing",a.queue.tryReceive().getOrThrow().type)
        assertEquals("phone_ring",b.queue.tryReceive().getOrThrow().type)
        assertEquals("phone_ring",c.queue.tryReceive().getOrThrow().type)
        assertTrue(old.queue.tryReceive().isFailure);assertTrue(foreign.queue.tryReceive().isFailure)
        h.phoneSignal(b,DirectLivePacket("phone_accept","id"),d,now+1000)
        assertEquals("phone_accepted",a.queue.tryReceive().getOrThrow().type)
        assertEquals("phone_accepted",b.queue.tryReceive().getOrThrow().type)
        assertEquals("answered_elsewhere",c.queue.tryReceive().getOrThrow().reason)
        h.phoneSignal(c,DirectLivePacket("phone_answer","id",sdp="v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"),d,now+1100)
        assertTrue(a.queue.tryReceive().isFailure)
        h.phoneSignal(a,DirectLivePacket("phone_offer","id",sdp="v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"),d,now+1200)
        assertEquals("phone_offer",b.queue.tryReceive().getOrThrow().type)
        h.phoneSignal(b,DirectLivePacket("phone_answer","id",sdp="v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"),d,now+1300)
        assertEquals("phone_answer",a.queue.tryReceive().getOrThrow().type)
        h.detach(b);assertTrue(a.queue.tryReceive().isFailure)
        val resumed=h.attach("t","b",phone=true)
        h.phoneResume(resumed,d,System.currentTimeMillis())
        assertEquals("phone_resumed",resumed.queue.tryReceive().getOrThrow().type)
        h.phoneSignal(resumed,DirectLivePacket("phone_end","id"),d,System.currentTimeMillis())
        assertEquals("ended",a.queue.tryReceive().getOrThrow().reason)
    }
    @Test fun unansweredCallExpiresAndNeverReservesAudioDelivery(){
        val h=DirectLiveHub();val a=h.attach("t","a",phone=true);val b=h.attach("t","b",phone=true)
        val d=listOf(RadioDevice("a","a",DeviceClass.MOBILE,0,true),RadioDevice("b","b",DeviceClass.MOBILE,0,true))
        h.phoneInvite(a,"id",d[0],d,setOf("b"),1000)
        a.queue.tryReceive();b.queue.tryReceive()
        h.phoneCheck(a,d,32000)
        assertEquals("timeout",a.queue.tryReceive().getOrThrow().reason)
        assertEquals("timeout",b.queue.tryReceive().getOrThrow().reason)
        assertNull(a.sending);assertNull(b.receiving)
    }
}
