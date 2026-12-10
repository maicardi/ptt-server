package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.plugins.pttModule
import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import com.github.devapro.pttdroid.server.delivery.*
import io.ktor.client.call.body
import io.ktor.client.request.*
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
}
