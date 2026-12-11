package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.domain.PttChannel
import com.github.devapro.pttdroid.server.domain.PttSession
import com.github.devapro.pttdroid.server.domain.FloorRequestResult
import com.github.devapro.pttdroid.server.protocol.Floor
import com.github.devapro.pttdroid.server.protocol.ServerMessage
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ReliableGroupFloorTest {
    @Test fun stableIdAndPcmOnlyForReliableBursts() = runBlocking {
        val channel=PttChannel(1)
        val sender=PttSession("sender","Giulia",32,protocolVersion=2).also { it.reliableGroup=true }
        val receiver=PttSession("receiver","Marco",32,protocolVersion=2)
        channel.join(sender);channel.join(receiver)
        fun drain(session:PttSession):List<Floor> = buildList {
            while(true) {
                val frame=session.outgoing.tryReceive().getOrNull() ?: break
                if(frame is Frame.Text) (ProtocolJson.decodeFromString<ServerMessage>(frame.readText()) as? Floor)?.let { add(it) }
            }
        }
        drain(sender);drain(receiver)
        assertEquals(FloorRequestResult.GRANTED,channel.requestFloor(sender.id))
        val tx=drain(sender).single()
        val rx=drain(receiver).single()
        assertNotNull(tx.deliveryId)
        assertNotNull(tx.deliveryStartedAtMs)
        assertEquals(tx.deliveryId,rx.deliveryId)
        assertEquals(tx.deliveryStartedAtMs,rx.deliveryStartedAtMs)
        assertEquals("pcm16le",tx.encoding)
        assertEquals(FloorRequestResult.ALREADY_HELD_BY_SELF,channel.requestFloor(sender.id))
        assertEquals(tx.deliveryId,drain(sender).single().deliveryId)
        assertTrue(channel.releaseFloor(sender.id))
        assertNull(drain(receiver).single().deliveryId)
        assertEquals(FloorRequestResult.GRANTED,channel.requestFloor(receiver.id))
        val legacy=drain(receiver).single()
        assertNull(legacy.deliveryId)
        assertEquals("opus",legacy.encoding)
    }
}
