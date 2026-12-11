package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.plugins.pttModule
import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import com.github.devapro.pttdroid.server.delivery.*
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import kotlinx.coroutines.withTimeout
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.*

class DeliveryRoutesTest {
    @Test fun directDeliveryIsIndependentAndAuthorized() {
        val root = Files.createTempDirectory("delivery-http")
        val superToken = "b".repeat(64)
        val base = "/api/v3/tenants/family/delivery"
        try {
            testApplication {
                application {
                    pttModule(testConfig(accessToken = "old-token").copy(
                        multiTenantEnabled = true, tenantDataDir = root.toString(),
                        superAdminToken = superToken, adminPassword = "004211",
                        deliveryEnabled = true, deliveryUsersInformed = true,
                    ))
                }
                val c = client
                val session = c.post("/api/v3/admin/session") {
                    header(TOKEN_HEADER,superToken); contentType(ContentType.Application.Json)
                    setBody("""{"pin":"004211"}""")
                }
                assertEquals(200,session.status.value)
                val admin=ProtocolJson.decodeFromString<AdminSession>(session.bodyAsText()).token
                suspend fun enroll(name: String, platform: String): ActivatedDevice {
                    val response=c.post("/api/v3/super/tenants/family/own-radio") {
                        header(TOKEN_HEADER,superToken); header("X-PTT-Admin-Session",admin)
                        contentType(ContentType.Application.Json); setBody("""{"name":"$name"}""")
                    }
                    assertEquals(200,response.status.value)
                    val device=ProtocolJson.decodeFromString<ActivatedDevice>(response.bodyAsText())
                    val described=c.put("/api/v3/device/description") {
                        header(TOKEN_HEADER,device.token); contentType(ContentType.Application.Json)
                        setBody("""{"platform":"$platform"}""")
                    }
                    assertEquals(204,described.status.value)
                    return device
                }
                val sender=enroll("Giulia","Android")
                val mobile=enroll("Marco","Android")
                val mobile2=enroll("Marco","Android")
                val desktop=enroll("Marco","Linux")
                val other=enroll("Other","Android")
                assertEquals(403,c.get("$base/contacts") { header(TOKEN_HEADER,superToken) }.status.value)
                assertEquals(403,c.get("$base/pending").status.value)
                assertEquals(200,c.get("$base/contacts") { header(TOKEN_HEADER,sender.token) }.status.value)
                val id=UUID.randomUUID().toString()
                val pcm=ByteArray(1280){42}
                val hash=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it.toInt() and 255) }
                val created=System.currentTimeMillis()
                suspend fun upload(bytes: ByteArray, sha: String) = c.put("$base/direct/$id") {
                    header(TOKEN_HEADER,sender.token)
                    header("X-PTT-Recipient","Marco"); header("X-PTT-Created-Ms",created)
                    header("X-PTT-SHA256",sha); contentType(ContentType.Application.OctetStream); setBody(bytes)
                }
                assertEquals(400,upload(pcm,"0".repeat(64)).status.value)
                assertEquals(200,upload(pcm,hash).status.value)
                assertEquals(200,upload(pcm,hash).status.value)
                suspend fun pending(d: ActivatedDevice): List<PendingDelivery> {
                    val response=c.get("$base/pending"){ header(TOKEN_HEADER,d.token) }
                    assertEquals(200,response.status.value)
                    return ProtocolJson.decodeFromString<List<PendingDelivery>>(response.bodyAsText())
                }
                assertTrue(pending(other).isEmpty())
                assertEquals(404,c.get("$base/messages/$id/MOBILE/audio"){header(TOKEN_HEADER,other.token)}.status.value)
                val fixed=pending(desktop).single()
                assertEquals("DESKTOP",fixed.slot)
                assertContentEquals(pcm,c.get("$base/messages/$id/DESKTOP/audio"){header(TOKEN_HEADER,desktop.token)}.body<ByteArray>())
                suspend fun ack(d: ActivatedDevice, slot: String) = c.post("$base/messages/$id/$slot/ack") {
                    header(TOKEN_HEADER,d.token); header("X-PTT-SHA256",hash)
                }
                assertEquals(204,ack(desktop,"DESKTOP").status.value)
                assertEquals("MOBILE",pending(mobile).single().slot)
                assertEquals(204,ack(mobile,"MOBILE").status.value)
                assertEquals(204,ack(mobile,"MOBILE").status.value)
                assertEquals(409,ack(mobile2,"MOBILE").status.value)
                assertTrue(pending(mobile2).isEmpty())
                assertEquals(204,c.post("$base/messages/$id/MOBILE/listened"){header(TOKEN_HEADER,mobile.token)}.status.value)
                assertEquals(409,c.post("$base/messages/$id/MOBILE/listened"){header(TOKEN_HEADER,mobile2.token)}.status.value)
                val status=c.get("$base/sent/$id"){header(TOKEN_HEADER,sender.token)}
                assertEquals(200,status.status.value)
                val rows=ProtocolJson.decodeFromString<DeliveryStatus>(status.bodyAsText()).slots.associateBy { it.slot }
                assertEquals(mobile.deviceId,rows["MOBILE"]?.deliveredBy)
                assertNotNull(rows["MOBILE"]?.listenedAt)
                assertEquals(desktop.deviceId,rows["DESKTOP"]?.deliveredBy)
                assertEquals(404,c.get("$base/sent/$id"){header(TOKEN_HEADER,other.token)}.status.value)
                assertEquals(204,c.delete("/api/v3/tenants/family/devices/${mobile.deviceId}"){
                    header(TOKEN_HEADER,superToken); header("X-PTT-Admin-Session",admin)
                }.status.value)
                assertEquals(403,c.get("$base/pending"){header(TOKEN_HEADER,mobile.token)}.status.value)
            }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun groupUsesAdmittedHistoricalDevicesAndCurrentPinPolicy() {
        val root = Files.createTempDirectory("group-http")
        val superToken = "c".repeat(64)
        val base = "/api/v3/tenants/family"
        try {
            testApplication {
                application {
                    pttModule(testConfig(accessToken="legacy").copy(multiTenantEnabled=true,
                        tenantDataDir=root.toString(),superAdminToken=superToken,adminPassword="004211",
                        deliveryEnabled=true,deliveryUsersInformed=true))
                }
                val c=createClient { install(WebSockets) }
                val admin=ProtocolJson.decodeFromString<AdminSession>(c.post("/api/v3/admin/session") {
                    header(TOKEN_HEADER,superToken);contentType(ContentType.Application.Json);setBody("""{"pin":"004211"}""")
                }.bodyAsText()).token
                suspend fun enroll(name:String): ActivatedDevice {
                    val response=c.post("/api/v3/super/tenants/family/own-radio") {
                        header(TOKEN_HEADER,superToken);header("X-PTT-Admin-Session",admin)
                        contentType(ContentType.Application.Json);setBody("""{"name":"$name"}""")
                    }
                    assertEquals(200,response.status.value)
                    return ProtocolJson.decodeFromString(response.bodyAsText())
                }
                val sender=enroll("Giulia")
                val recipient=enroll("Marco")
                val stranger=enroll("Other")
                // Record authenticated channel admissions via the production WebSocket route.
                suspend fun tune(device:ActivatedDevice,name:String,body:suspend ()->Unit) {
                    c.webSocket(urlString="$base/channel/1?name=$name&v=1",request={ header(TOKEN_HEADER,device.token) }) {
                        withTimeout(5000) { assertIs<Frame.Text>(incoming.receive()) }
                        body()
                    }
                }
                val pcm=ByteArray(1280){7}
                val hash=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it.toInt() and 255) }
                val id=UUID.randomUUID().toString()
                var created=0L
                tune(sender,"Giulia") {
                    tune(recipient,"Marco") { created=System.currentTimeMillis() }
                }
                suspend fun upload(device:ActivatedDevice,id:String)=c.put("$base/delivery/group/1/$id") {
                    header(TOKEN_HEADER,device.token);header("X-PTT-Created-Ms",created)
                    header("X-PTT-SHA256",hash);contentType(ContentType.Application.OctetStream);setBody(pcm)
                }
                assertEquals(403,upload(stranger,UUID.randomUUID().toString()).status.value)
                assertEquals(200,upload(sender,id).status.value)
                assertEquals(200,upload(sender,id).status.value)
                suspend fun pending(device:ActivatedDevice)=ProtocolJson.decodeFromString<List<PendingDelivery>>(
                    c.get("$base/delivery/pending"){ header(TOKEN_HEADER,device.token) }.bodyAsText())
                assertTrue(pending(stranger).isEmpty())
                val row=pending(recipient).single()
                assertEquals("GROUP",row.kind)
                assertEquals("1",row.destination)
                assertEquals("device:"+recipient.deviceId,row.slot)
                assertContentEquals(pcm,c.get("$base/delivery/messages/$id/${row.slot}/audio"){header(TOKEN_HEADER,recipient.token)}.body<ByteArray>())
                // PIN-policy change must make the old protected delivery inaccessible, even
                // though the recipient still has a valid tenant credential.
                val catalog=ProtocolJson.decodeFromString<ChannelCatalog>(c.get("$base/channels"){ header(TOKEN_HEADER,superToken) }.bodyAsText())
                val edited=c.put("$base/channels") {
                    header(TOKEN_HEADER,superToken);header("X-PTT-Admin-Session",admin)
                    contentType(ContentType.Application.Json)
                    setBody(ProtocolJson.encodeToString(ChannelUpdate.serializer(),ChannelUpdate(catalog.revision,listOf(ChannelEdit(1,"Protected",true,"1234")))))
                }
                assertEquals(200,edited.status.value)
                assertTrue(pending(recipient).isEmpty())
                assertEquals(403,c.get("$base/delivery/messages/$id/${row.slot}/audio"){header(TOKEN_HEADER,recipient.token)}.status.value)
                assertEquals(403,upload(sender,UUID.randomUUID().toString()).status.value)
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun liveDirectAndCanonicalUploadShareIdentityAndRequireIndependentDurableAcks() {
        val root=Files.createTempDirectory("live-direct-http")
        val superToken="d".repeat(64)
        val base="/api/v3/tenants/family/delivery"
        try {
            testApplication {
                application {
                    pttModule(testConfig(accessToken="legacy").copy(multiTenantEnabled=true,
                        tenantDataDir=root.toString(),superAdminToken=superToken,adminPassword="004211",
                        deliveryEnabled=true,deliveryUsersInformed=true))
                }
                val c=createClient {install(WebSockets)}
                val admin=ProtocolJson.decodeFromString<AdminSession>(c.post("/api/v3/admin/session") {
                    header(TOKEN_HEADER,superToken);contentType(ContentType.Application.Json);setBody("""{"pin":"004211"}""")
                }.bodyAsText()).token
                suspend fun enroll(name:String,platform:String):ActivatedDevice {
                    val response=c.post("/api/v3/super/tenants/family/own-radio") {
                        header(TOKEN_HEADER,superToken);header("X-PTT-Admin-Session",admin)
                        contentType(ContentType.Application.Json);setBody("""{"name":"$name"}""")
                    }
                    assertEquals(200,response.status.value)
                    val d=ProtocolJson.decodeFromString<ActivatedDevice>(response.bodyAsText())
                    assertEquals(204,c.put("/api/v3/device/description") {
                        header(TOKEN_HEADER,d.token);contentType(ContentType.Application.Json)
                        setBody("""{"platform":"$platform"}""")
                    }.status.value)
                    return d
                }
                val sender=enroll("Giulia","Android")
                val mobile=enroll("Marco","Android")
                val otherMobile=enroll("Marco","Android")
                val desktop=enroll("Marco","Linux")
                val id=UUID.randomUUID().toString()
                val created=System.currentTimeMillis()
                val first=ByteArray(1280){42}
                val full=first+ByteArray(1280){17}
                val sha=MessageDigest.getInstance("SHA-256").digest(full).joinToString(""){"%02x".format(it.toInt() and 255)}
                suspend fun DefaultClientWebSocketSession.packet():DirectLivePacket = withTimeout(5000) {
                    ProtocolJson.decodeFromString<DirectLivePacket>(assertIs<Frame.Text>(incoming.receive()).readText())
                }
                suspend fun DefaultClientWebSocketSession.emit(p:DirectLivePacket) {
                    outgoing.send(Frame.Text(ProtocolJson.encodeToString(DirectLivePacket.serializer(),p)))
                }
                suspend fun pending(d:ActivatedDevice)=ProtocolJson.decodeFromString<List<PendingDelivery>>(
                    c.get("$base/pending"){header(TOKEN_HEADER,d.token)}.bodyAsText())
                suspend fun status()=ProtocolJson.decodeFromString<DeliveryStatus>(
                    c.get("$base/sent/$id"){header(TOKEN_HEADER,sender.token)}.bodyAsText())
                c.webSocket(urlString="$base/live",request={header(TOKEN_HEADER,mobile.token)}) {
                    val rx=this
                    assertEquals("ready",rx.packet().type)
                    c.webSocket(urlString="$base/live",request={header(TOKEN_HEADER,sender.token)}) {
                        val tx=this
                        assertEquals("ready",tx.packet().type)
                        tx.emit(DirectLivePacket("start",id,"Marco",created))
                        val started=tx.packet()
                        assertEquals("started",started.type);assertEquals(1,started.recipients)
                        val begin=rx.packet()
                        assertEquals(id,begin.id);assertEquals("MOBILE",begin.slot)
                        assertEquals(sender.deviceId,begin.senderId)
                        tx.emit(DirectLivePacket("frame",id,pcm=java.util.Base64.getEncoder().encodeToString(first),sequence=0))
                        assertContentEquals(first,java.util.Base64.getDecoder().decode(rx.packet().pcm))
                        tx.emit(DirectLivePacket("end",id))
                        val end=rx.packet()
                        assertEquals("end",end.type);assertEquals(1,end.sequence)
                        // A partial preview is not a durable message; no group tuning is needed.
                        assertTrue(pending(mobile).isEmpty())
                    }
                }
                suspend fun upload()=c.put("$base/direct/$id") {
                    header(TOKEN_HEADER,sender.token);header("X-PTT-Recipient","Marco")
                    header("X-PTT-Created-Ms",created);header("X-PTT-SHA256",sha)
                    contentType(ContentType.Application.OctetStream);setBody(full)
                }
                assertEquals(200,upload().status.value)
                assertEquals(200,upload().status.value)
                assertTrue(status().slots.all{it.deliveredAt==null && it.listenedAt==null})
                assertEquals(id,pending(mobile).single().id)
                assertTrue(pending(otherMobile).isEmpty())
                assertEquals(404,c.get("$base/messages/$id/MOBILE/audio"){header(TOKEN_HEADER,otherMobile.token)}.status.value)
                assertContentEquals(full,c.get("$base/messages/$id/MOBILE/audio"){header(TOKEN_HEADER,mobile.token)}.body<ByteArray>())
                suspend fun ack(d:ActivatedDevice,slot:String)=c.post("$base/messages/$id/$slot/ack") {
                    header(TOKEN_HEADER,d.token);header("X-PTT-SHA256",sha)
                }
                assertEquals(409,ack(otherMobile,"MOBILE").status.value)
                assertEquals(204,ack(mobile,"MOBILE").status.value)
                assertEquals("DESKTOP",pending(desktop).single().slot)
                assertNull(status().slots.first{it.slot=="DESKTOP"}.deliveredAt)
                assertEquals(204,ack(desktop,"DESKTOP").status.value)
                assertTrue(status().slots.all{it.deliveredAt!=null && it.listenedAt==null})
                assertTrue(pending(otherMobile).isEmpty())
            }
        } finally {root.toFile().deleteRecursively()}
    }

}
