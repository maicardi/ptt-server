package com.github.devapro.pttdroid.server.delivery

import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class DeliveryStoreTest {
    @Test fun independentSlotsAndRestart() {
        val dir=Files.createTempDirectory("delivery-test")
        try {
            val path=dir.resolve("queue.db")
            val m=DeliveryMessage(UUID.randomUUID().toString(),"family","sender",DestinationKind.DIRECT,"giulia",1000)
            val pcm=ByteArray(1280) { 1 }
            val slots=listOf(DeliverySlot("MOBILE",setOf("phone","phone2")),DeliverySlot("DESKTOP",setOf("pc")))
            DeliveryStore(path,10000).use { s ->
                assertEquals(AcceptResult.ACCEPTED,s.accept(m,pcm,slots,1000))
                val pc=s.pending("family","pc",1001).single()
                assertFalse(s.acknowledge("other","pc",m.id,pc.slot,pc.sha256,1002))
                assertFalse(s.acknowledge("family","pc",m.id,pc.slot,"wrong",1002))
                assertContentEquals(pcm,s.payload("family","pc",m.id,pc.slot,1002))
                assertTrue(s.acknowledge("family","pc",m.id,pc.slot,pc.sha256,1002))
            }
            DeliveryStore(path,10000).use { s ->
                assertTrue(s.pending("family","pc",1003).isEmpty())
                assertTrue(s.pending("other","phone",1003).isEmpty())
                val phone=s.pending("family","phone",1003).single()
                assertEquals(AcceptResult.ALREADY_ACCEPTED,s.accept(m,pcm,emptyList(),1004))
                assertEquals(AcceptResult.CONFLICT,s.accept(m,ByteArray(1280),slots,1004))
                assertTrue(s.acknowledge("family","phone",m.id,phone.slot,phone.sha256,1005))
                assertTrue(s.acknowledge("family","phone",m.id,phone.slot,phone.sha256,1006))
                assertFalse(s.acknowledge("family","phone2",m.id,phone.slot,phone.sha256,1006))
                assertTrue(s.pending("family","phone2",1006).isEmpty())
                assertTrue(s.listened("family","phone",m.id,phone.slot,1007))
                assertFalse(s.listened("family","phone2",m.id,phone.slot,1007))
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun quotaAndExpiry() {
        val dir=Files.createTempDirectory("delivery-quota")
        try {
            DeliveryStore(dir.resolve("q.db"),1280,retentionMs=100).use { s ->
                val m=DeliveryMessage(UUID.randomUUID().toString(),"family","sender",DestinationKind.GROUP,"1",0)
                val slots=listOf(DeliverySlot("device:a",setOf("a")))
                assertEquals(AcceptResult.ACCEPTED,s.accept(m,ByteArray(1280),slots,0))
                assertEquals(AcceptResult.QUOTA_EXCEEDED,s.accept(m.copy(id=UUID.randomUUID().toString()),ByteArray(1280),slots,1))
                assertTrue(s.pending("family","a",100).isEmpty())
                assertEquals(1,s.expireAudio(100))
                assertEquals(AcceptResult.ALREADY_ACCEPTED,s.accept(m,ByteArray(1280),slots,101))
                assertEquals(AcceptResult.ACCEPTED,s.accept(m.copy(id=UUID.randomUUID().toString()),ByteArray(1280),slots,101))
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun recipientSnapshots() {
        val now=1000000L
        val radios=listOf(
            RadioDevice("a","Giulia",DeviceClass.MOBILE,now,true),
            RadioDevice("b"," GIULIA ",DeviceClass.DESKTOP,now-900000,true),
            RadioDevice("c","Giulia",DeviceClass.MOBILE,now-900001,true),
            RadioDevice("d","Giulia",DeviceClass.DESKTOP,now,false),
            RadioDevice("e","Marco",DeviceClass.MOBILE,now,true,true))
        assertEquals(setOf("a","b"),RecipientPolicy.group(radios,"sender","Marco",now).flatMap { it.candidates }.toSet())
        val direct=RecipientPolicy.direct(radios,"sender","giulia").associate { it.key to it.candidates }
        assertEquals(setOf("a","c"),direct["MOBILE"])
        assertEquals(setOf("b","d"),direct["DESKTOP"])
    }
    @Test fun overviewCountsSlotsNotDuplicatedCandidates() {
        val dir=Files.createTempDirectory("delivery-overview")
        try {
            DeliveryStore(dir.resolve("q.db"),100000,retentionMs=100).use { s ->
                val m=DeliveryMessage(UUID.randomUUID().toString(),"family","sender",DestinationKind.DIRECT,"Marco",1000)
                val slots=listOf(DeliverySlot("MOBILE",setOf("p1","p2")),DeliverySlot("DESKTOP",setOf("pc")))
                assertEquals(AcceptResult.ACCEPTED,s.accept(m,ByteArray(1280),slots,1000))
                val before=s.overview(1001)
                assertEquals(2L,before.pendingSlots)
                assertEquals(3,before.pendingDevices.size)
                val row=s.pending("family","p1",1001).single()
                assertTrue(s.acknowledge("family","p1",m.id,row.slot,row.sha256,1002))
                assertTrue(s.listened("family","p1",m.id,row.slot,1003))
                val after=s.overview(1004)
                assertEquals(1L,after.pendingSlots);assertEquals(1L,after.deliveredSlots);assertEquals(1L,after.listenedSlots)
                assertEquals(listOf("pc"),after.pendingDevices.map{it.deviceId})
                assertEquals(1L,s.overview(1100).expiredSlots)
                assertTrue(s.overview(1100).pendingDevices.isEmpty())
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun obsoletePinEpochCannotStarveAuthorizedMessages() {
        val dir=Files.createTempDirectory("delivery-policy")
        try {
            DeliveryStore(dir.resolve("q.db"),1000000).use { s ->
                val slots=listOf(DeliverySlot("device:phone",setOf("phone")))
                fun save(at:Long,epoch:Long):String {
                    val id=UUID.randomUUID().toString()
                    assertEquals(AcceptResult.ACCEPTED,s.accept(DeliveryMessage(id,"family","sender",DestinationKind.GROUP,"1",at,accessEpoch=epoch),ByteArray(1280),slots,at))
                    return id
                }
                repeat(55){save(1000L+it,1)}
                val expected=save(2000,2)
                assertEquals(50,s.pending("family","phone",2001).size)
                assertEquals(listOf(expected),s.pending("family","phone",2001,groupEpochs=mapOf(1 to 2L)).map{it.id})
                assertTrue(s.pending("family","phone",2001,groupEpochs=emptyMap()).isEmpty())
            }
        } finally {dir.toFile().deleteRecursively()}
    }

}
