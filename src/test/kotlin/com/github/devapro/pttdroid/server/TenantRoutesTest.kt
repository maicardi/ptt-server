package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.plugins.pttModule
import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import com.github.devapro.pttdroid.server.protocol.ProtocolError
import com.github.devapro.pttdroid.server.protocol.ServerMessage
import com.github.devapro.pttdroid.server.protocol.Welcome
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.*

class TenantRoutesTest {
    @Test fun legacy_disabled_and_membership_required_on_http_and_websocket() {
        val root = Files.createTempDirectory("tenant-http")
        val superToken = "b".repeat(64)
        try {
            testApplication {
                application {
                    pttModule(testConfig(accessToken = "old-token").copy(
                        multiTenantEnabled = true, tenantDataDir = root.toString(),
                        superAdminToken = superToken, adminPassword = "004211",
                    ))
                }
                val c = createClient { install(WebSockets) }
                assertEquals(404, c.get("/api/channels") { header(TOKEN_HEADER, "old-token") }.status.value)
                assertEquals(403, c.get("/api/v3/tenants") { header(TOKEN_HEADER, "old-token") }.status.value)
                assertEquals(403, c.get("/api/v3/tenants/family/channels").status.value)
                val session = c.post("/api/v3/admin/session") {
                    header(TOKEN_HEADER, superToken); contentType(ContentType.Application.Json)
                    setBody("""{"pin":"004211"}""")
                }
                assertEquals(200, session.status.value)
                val admin = ProtocolJson.decodeFromString<AdminSession>(session.bodyAsText()).token
                val tenant = c.post("/api/v3/super/tenants") {
                    header(TOKEN_HEADER, superToken); header("X-PTT-Admin-Session", admin)
                    contentType(ContentType.Application.Json); setBody("""{"name":"Amici"}""")
                }
                assertEquals(200, tenant.status.value)
                val id = ProtocolJson.decodeFromString<TenantInfo>(tenant.bodyAsText()).id
                assertEquals(410,c.post("/api/v3/tenants/$id/invites").status.value)
                assertEquals(410,c.post("/api/v3/activate").status.value)
                val invite = c.post("/api/v4/tenants/$id/users/invite") {
                    header(TOKEN_HEADER, superToken); header("X-PTT-Admin-Session", admin)
                    contentType(ContentType.Application.Json); setBody("""{"name":"Friend","role":"MEMBER"}""")
                }
                assertEquals(200, invite.status.value)
                val code = ProtocolJson.decodeFromString<IssuedUserInvite>(invite.bodyAsText()).invite.code
                assertEquals(8,code.length)
                val activation = c.post("/api/v4/activate") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"code":"$code"}""")
                }
                assertEquals(200, activation.status.value)
                val token = ProtocolJson.decodeFromString<ActivatedDevice>(activation.bodyAsText()).token
                assertEquals(200, c.get("/api/v3/tenants/$id/channels") { header(TOKEN_HEADER, token) }.status.value)
                assertEquals(403, c.get("/api/v3/tenants/family/presence") { header(TOKEN_HEADER, token) }.status.value)
                c.webSocket("/api/v3/tenants/family/channel/1", request = { header(TOKEN_HEADER, token) }) {
                    val frame = withTimeout(5000) { incoming.receive() } as Frame.Text
                    assertEquals("unauthorized", (ProtocolJson.decodeFromString<ServerMessage>(frame.readText()) as ProtocolError).code)
                }
                c.webSocket("/api/v3/tenants/$id/channel/1", request = { header(TOKEN_HEADER, token) }) {
                    val frame = withTimeout(5000) { incoming.receive() } as Frame.Text
                    assertEquals(1, (ProtocolJson.decodeFromString<ServerMessage>(frame.readText()) as Welcome).channel)
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }
}
