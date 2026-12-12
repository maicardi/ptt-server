package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.delivery.*
import com.github.devapro.pttdroid.server.domain.PttChannel
import com.github.devapro.pttdroid.server.domain.PttSession
import com.github.devapro.pttdroid.server.domain.FloorRequestResult
import com.github.devapro.pttdroid.server.archive.ArchiveAudio
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import java.nio.file.Files
import java.util.UUID
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class OpusDeliveryTest {
    private fun packets(count:Int):List<ByteArray> {
        val encoder=OpusEncoder(16000,1,OpusApplication.OPUS_APPLICATION_VOIP).apply {
            setBitrate(24000);setUseVBR(true);setUseDTX(false)
        }
        return List(count) { frame ->
            val samples=ShortArray(640) { i -> (kotlin.math.sin((i+frame*640)*0.07)*7000).toInt().toShort() }
            val buffer=ByteArray(1275)
            val n=encoder.encode(samples,0,samples.size,buffer,0,buffer.size)
            buffer.copyOf(n)
        }
    }
    private fun payload(packets:List<ByteArray>)=packets.fold(ByteArray(0)){a,p->a+DeliveryAudio.framed(p)}

    @Test fun opusQueueKeepsOneCanonicalCopyAndLegacyView() {
        val root=Files.createTempDirectory("opus-delivery")
        try {
            val path=root.resolve("delivery.db")
            val audio=payload(packets(25))
            val pcm=DeliveryAudio.legacyPcm(audio)
            assertEquals(32000,pcm.size)
            assertTrue(audio.size<pcm.size/4)
            val message=DeliveryMessage(UUID.randomUUID().toString(),"family","sender",DestinationKind.DIRECT,"peer",1000L)
            val slots=listOf(DeliverySlot("MOBILE",setOf("native")),DeliverySlot("DESKTOP",setOf("legacy")))
            DeliveryStore(path,1_000_000L).use { store ->
                assertEquals(AcceptResult.ACCEPTED,store.accept(message,audio,slots,1000,codec=OPUS_CODEC))
                assertEquals(AcceptResult.ALREADY_ACCEPTED,store.accept(message,audio,slots,1001,codec=OPUS_CODEC))
                assertEquals(AcceptResult.CONFLICT,store.accept(message,pcm,slots,1001))
                val modern=store.pending("family","native",1001,opus=true).single()
                val legacy=store.pending("family","legacy",1001).single()
                assertEquals(OPUS_CODEC,modern.codec)
                assertEquals(PCM_CODEC,legacy.codec)
                assertEquals(DeliveryAudio.digest(audio),modern.sha256)
                assertEquals(DeliveryAudio.digest(pcm),legacy.sha256)
                assertEquals(audio.size,modern.bytes)
                assertEquals(pcm.size,legacy.bytes)
                assertContentEquals(audio,store.payload("family","native",message.id,"MOBILE",1001,opus=true))
                assertContentEquals(pcm,store.payload("family","legacy",message.id,"DESKTOP",1001))
                assertNull(store.payload("other","native",message.id,"MOBILE",1001,opus=true))
                assertFalse(store.acknowledge("family","intruder",message.id,"MOBILE",modern.sha256,1001))
                assertTrue(store.acknowledge("family","native",message.id,"MOBILE",modern.sha256,1001))
            }
            DeliveryStore(path,1_000_000L).use { store ->
                assertTrue(store.pending("family","native",1002,opus=true).isEmpty())
                val legacy=store.pending("family","legacy",1002).single()
                assertContentEquals(pcm,store.payload("family","legacy",message.id,"DESKTOP",1002))
                assertTrue(store.acknowledge("family","legacy",message.id,"DESKTOP",legacy.sha256,1002))
                assertTrue(store.listened("family","legacy",message.id,"DESKTOP",1002))
                assertEquals(1,store.expireAudio(Long.MAX_VALUE))
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun malformedLengthsAndDurationAreRejected() {
        val audio=payload(packets(2))
        assertEquals(80L,DeliveryAudio.inspect(audio,OPUS_CODEC,80).durationMs)
        assertFailsWith<IllegalArgumentException>{DeliveryAudio.inspect(audio,OPUS_CODEC,40)}
        assertFailsWith<IllegalArgumentException>{DeliveryAudio.inspect(audio.copyOf(audio.size-1),OPUS_CODEC,80)}
        assertFailsWith<IllegalArgumentException>{DeliveryAudio.inspect(byteArrayOf(0,0),OPUS_CODEC,80)}
        assertFailsWith<IllegalArgumentException>{DeliveryAudio.inspect(byteArrayOf(0,1,0),OPUS_CODEC,80)}
    }

    @Test fun oggArchiveKeepsOriginalPackets() {
        val root=Files.createTempDirectory("opus-container")
        try {
            val ps=packets(25);val audio=payload(ps);val file=root.resolve("record.ogg")
            ArchiveAudio(file,true).use { w -> ps.forEach { assertTrue(w.append(it)) };assertEquals(1000L,w.durationMs) }
            assertEquals(Files.size(file),DeliveryAudio.oggBytes(audio))
            assertEquals(1000L,ArchiveAudio.recover(file,true))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun directHubSendsCanonicalToModernAndPcmToOldPeer() {
        val hub=DirectLiveHub()
        val tx=hub.attach("family","sender",true)
        val modern=hub.attach("family","modern",true)
        val legacy=hub.attach("family","legacy")
        val m=DeliveryMessage(UUID.randomUUID().toString(),"family","sender",DestinationKind.DIRECT,"peer",1000)
        val slots=listOf(DeliverySlot("MOBILE",setOf("modern")),DeliverySlot("DESKTOP",setOf("legacy")))
        assertEquals(2,hub.start(tx,m,slots,OPUS_CODEC))
        assertEquals(OPUS_CODEC,modern.queue.tryReceive().getOrThrow().codec)
        assertEquals(PCM_CODEC,legacy.queue.tryReceive().getOrThrow().codec)
        val ps=packets(3);val decoder=DeliveryAudio.Decoder()
        for((i,packet) in ps.withIndex()){
            val base=Base64.getEncoder().encodeToString(packet)
            assertTrue(hub.frame(tx,DirectLivePacket("frame",m.id,pcm=base,sequence=i,codec=OPUS_CODEC),setOf("modern","legacy"),10))
            assertEquals(base,modern.queue.tryReceive().getOrThrow().pcm)
            assertContentEquals(decoder.decode(packet),Base64.getDecoder().decode(legacy.queue.tryReceive().getOrThrow().pcm))
        }
        hub.end(tx)
        assertEquals(3,modern.queue.tryReceive().getOrThrow().sequence)
        assertEquals(3,legacy.queue.tryReceive().getOrThrow().sequence)
    }

    @Test fun reliableGroupOnlyOptsInForNewSender() = runBlocking<Unit> {
        val channel=PttChannel(1)
        val sender=PttSession("sender","Sender",32,protocolVersion=2).apply { reliableGroup=true;reliableOpus=true }
        val peer=PttSession("peer","Peer",32,protocolVersion=2)
        channel.join(sender);channel.join(peer)
        while(sender.outgoing.tryReceive().isSuccess){}
        assertEquals(FloorRequestResult.GRANTED,channel.requestFloor(sender.id))
        val floor=sender.outgoing.tryReceive().getOrThrow() as io.ktor.websocket.Frame.Text
        assertTrue(floor.data.decodeToString().contains("\"encoding\":\"opus\""))
        channel.releaseFloor(sender.id)
        sender.reliableOpus=false
        while(sender.outgoing.tryReceive().isSuccess){}
        channel.requestFloor(sender.id)
        val old=sender.outgoing.tryReceive().getOrThrow() as io.ktor.websocket.Frame.Text
        assertTrue(old.data.decodeToString().contains("\"encoding\":\"pcm16le\""))
    }
}
