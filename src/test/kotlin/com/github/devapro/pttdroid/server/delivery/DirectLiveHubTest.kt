package com.github.devapro.pttdroid.server.delivery

import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class DirectLiveHubTest {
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
        assertTrue(hub.frame(tx,DirectLivePacket("frame",id,sequence=0,pcm="sample"),setOf("p1","pc"),25))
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
        assertTrue(hub.frame(tx,DirectLivePacket("frame",id,sequence=0,pcm="sample"),setOf("tx"),25))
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
}
