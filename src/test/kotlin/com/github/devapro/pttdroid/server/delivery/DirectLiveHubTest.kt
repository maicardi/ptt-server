package com.github.devapro.pttdroid.server.delivery

import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class DirectLiveHubTest {
    @Test fun callsAreEphemeralCapabilityGatedRateLimitedAndReachEveryDevice() {
        val hub=DirectLiveHub()
        val tx=hub.attach("family","tx",alerts=true)
        val phone=hub.attach("family","phone",alerts=true)
        val pc=hub.attach("family","pc",alerts=true)
        val web=hub.attach("family","web",alerts=true,alertsOnly=true)
        val legacy=hub.attach("family","legacy")
        val foreign=hub.attach("other","phone",alerts=true)
        val id=UUID.randomUUID().toString()
        assertEquals(3,hub.alert(tx,id,4,"tx","Sender","account",setOf("phone","pc","web","legacy","offline"),1000))
        for(p in listOf(phone,pc,web)){
            val event=p.queue.tryReceive().getOrThrow()
            assertEquals("call_alert",event.type);assertEquals(id,event.id);assertEquals(4,event.tone)
            assertNull(p.receiving);assertNull(p.sending)
        }
        assertNull(tx.sending);assertTrue(legacy.queue.tryReceive().isFailure);assertTrue(foreign.queue.tryReceive().isFailure)
        assertEquals(-1,hub.alert(tx,id,4,"tx","Sender","account",setOf("phone"),2000))
        val tx2=hub.attach("family","tx2",alerts=true)
        assertEquals(-1,hub.alert(tx2,id,4,"tx2","Sender","account",setOf("phone"),2500))
        assertEquals(0,hub.alert(tx,id,4,"tx","Sender","account",setOf("offline"),4000))
        val m=DeliveryMessage(id,"family","tx",DestinationKind.DIRECT,"receiver",5000)
        assertEquals(0,hub.start(tx,m,listOf(DeliverySlot("DESKTOP",setOf("web")))))
    }

    @Test fun callTargetResolutionIncludesAllDevicesAndRejectsAmbiguousNames() {
        val devices=listOf(
            RadioDevice("tx","Sender",DeviceClass.MOBILE,0,true,accountId="a",legacyIdentity=false),
            RadioDevice("self","Sender",DeviceClass.DESKTOP,0,true,accountId="a",legacyIdentity=false),
            RadioDevice("p","Marco",DeviceClass.MOBILE,0,true,accountId="b",legacyIdentity=false),
            RadioDevice("w","Marco",null,0,true,accountId="b",legacyIdentity=false),
            RadioDevice("x","Marco",DeviceClass.MOBILE,0,true,accountId="c",legacyIdentity=false))
        assertEquals(setOf("p","w"),RecipientPolicy.alertTargets(devices,"tx","Marco","b"))
        assertTrue(RecipientPolicy.alertTargets(devices,"tx","Marco").isEmpty())
        assertTrue(RecipientPolicy.alertTargets(devices,"tx","Sender","a").isEmpty())
    }

    @Test fun oneLiveCandidatePerClassAndNoCrossTenantRelay() {
        val hub=DirectLiveHub()
        val tx=hub.attach("family","tx")
        val p1=hub.attach("family","p1")
        val p2=hub.attach("family","p2")
        val pc=hub.attach("family","pc")
        val other=hub.attach("other","p1")
        val id=UUID.randomUUID().toString()
        val m=DeliveryMessage(id,"family","tx",DestinationKind.DIRECT,"marco",1000,"Giulia")
        assertEquals(2,hub.start(tx,m,listOf(DeliverySlot("MOBILE",setOf("p1","p2")),DeliverySlot("DESKTOP",setOf("pc")))))
        assertEquals("begin",p1.queue.tryReceive().getOrThrow().type)
        assertEquals("DESKTOP",pc.queue.tryReceive().getOrThrow().slot)
        assertTrue(p2.queue.tryReceive().isFailure);assertTrue(other.queue.tryReceive().isFailure)
        assertTrue(hub.frame(tx,DirectLivePacket("frame",id,sequence=0,pcm=java.util.Base64.getEncoder().encodeToString(ByteArray(1280))),setOf("p1","pc"),25))
        assertEquals(0,p1.queue.tryReceive().getOrThrow().sequence)
        assertEquals("frame",pc.queue.tryReceive().getOrThrow().type)
        hub.end(tx)
        assertEquals("end",p1.queue.tryReceive().getOrThrow().type)
        assertEquals(1,pc.queue.tryReceive().getOrThrow().sequence)
        assertTrue(p2.queue.tryReceive().isFailure)
    }

    @Test fun revokedRecipientStopsReceivingAndSenderLosesLiveAudience() {
        val hub=DirectLiveHub()
        val tx=hub.attach("family","tx")
        val rx=hub.attach("family","phone")
        val id=UUID.randomUUID().toString()
        val m=DeliveryMessage(id,"family","tx",DestinationKind.DIRECT,"marco",1000)
        assertEquals(1,hub.start(tx,m,listOf(DeliverySlot("MOBILE",setOf("phone")))))
        assertEquals("begin",rx.queue.tryReceive().getOrThrow().type)
        assertTrue(hub.frame(tx,DirectLivePacket("frame",id,sequence=0,pcm=java.util.Base64.getEncoder().encodeToString(ByteArray(1280))),setOf("tx"),25))
        assertTrue(rx.queue.tryReceive().isFailure)
        val audience=tx.queue.tryReceive().getOrThrow()
        assertEquals("audience",audience.type);assertEquals(0,audience.recipients)
    }

    @Test fun reservedCandidatesSurviveRestartAndNicknameChange() {
        val dir=Files.createTempDirectory("direct-reservation")
        try {
            val m=DeliveryMessage(UUID.randomUUID().toString(),"family","tx",DestinationKind.DIRECT,"marco",1000)
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                assertTrue(s.reserveDirect(m,listOf(DeliverySlot("MOBILE",setOf("old"))),1000))
                assertFalse(s.reserveDirect(m,listOf(DeliverySlot("MOBILE",setOf("new"))),1001))
            }
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                assertEquals(AcceptResult.CONFLICT,s.accept(m.copy(destination="other"),ByteArray(1280),emptyList(),2000))
                assertEquals(AcceptResult.ACCEPTED,s.accept(m,ByteArray(1280),listOf(DeliverySlot("MOBILE",setOf("new"))),2000))
                assertEquals(1,s.pending("family","old",2000).size)
                assertTrue(s.pending("family","new",2000).isEmpty())
            }
        } finally { dir.toFile().deleteRecursively() }
    }
    @Test fun livePreferenceSurvivesRestartButNeverReplacesDurableAck() {
        val dir=Files.createTempDirectory("direct-preference")
        try {
            val m=DeliveryMessage(UUID.randomUUID().toString(),"family","tx",DestinationKind.DIRECT,"marco",1000)
            val pcm=ByteArray(1280)
            val slots=listOf(DeliverySlot("MOBILE",setOf("p1","p2")),DeliverySlot("DESKTOP",setOf("pc")))
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                assertTrue(s.reserveDirect(m,slots,1000))
                s.preferDirectPreview(m,mapOf("MOBILE" to "p1","DESKTOP" to "intruder"),1001)
            }
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                assertEquals(AcceptResult.ACCEPTED,s.accept(m,pcm,slots,2000))
                assertNull(s.status("family","tx",m.id)!!.slots.first{it.slot=="MOBILE"}.deliveredBy)
                val p1=s.pending("family","p1",2001).single()
                assertTrue(s.pending("family","p2",2001).isEmpty())
                assertNull(s.payload("family","p2",m.id,"MOBILE",2001))
                assertFalse(s.acknowledge("family","p2",m.id,"MOBILE",p1.sha256,2001))
                assertTrue(s.pending("family","pc",2001).isNotEmpty())
            }
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                assertTrue(s.pending("family","p2",31999).isEmpty())
                val row=s.pending("family","p2",32000).single()
                assertContentEquals(pcm,s.payload("family","p2",m.id,"MOBILE",32000))
                assertTrue(s.acknowledge("family","p2",m.id,"MOBILE",row.sha256,32001))
                assertFalse(s.acknowledge("family","p1",m.id,"MOBILE",row.sha256,32002))
                assertTrue(s.acknowledge("family","p2",m.id,"MOBILE",row.sha256,32002))
                assertEquals("p2",s.status("family","tx",m.id)!!.slots.first{it.slot=="MOBILE"}.deliveredBy)
            }
        } finally {dir.toFile().deleteRecursively()}
    }

}
