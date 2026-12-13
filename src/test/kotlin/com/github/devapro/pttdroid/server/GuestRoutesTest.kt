package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.plugins.pttModule
import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.protocol.*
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

class GuestRoutesTest {
    @Test fun browserLinkUsesSeparateCredentialAndRelaysPcm() {
        val root = Files.createTempDirectory("guest-http")
        val token = "b".repeat(64)
        try {
            testApplication {
                application {
                    pttModule(testConfig(accessToken = "legacy").copy(
                        multiTenantEnabled = true, tenantDataDir = root.toString(), superAdminToken = token, adminPassword = "004211"
                    ))
                }
                val c = createClient { install(WebSockets) }
                val page = c.get("/guest/")
                assertEquals(200, page.status.value)
                assertTrue(page.bodyAsText().contains("href=\"/guest/icon.svg\""))
                assertTrue(page.headers["Content-Security-Policy"].orEmpty().contains("img-src 'self'"))
                val icon = c.get("/guest/icon.svg")
                assertEquals(200, icon.status.value)
                assertEquals("image/svg+xml", icon.headers[HttpHeaders.ContentType])
                assertTrue(icon.bodyAsText().contains("<svg"))
                assertEquals(200, c.get("/guest/audio.js").status.value)
                assertEquals(403, c.get("/guest/api/status").status.value)
                assertEquals(401, c.get("/admin/api/tenants/family/guests").status.value)
                val login = c.post("/archive/api/login") {
                    header("X-PTT-Archive-Request", "1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"token":"$token","pin":"004211","name":"test"}""")
                }
                assertEquals(204, login.status.value)
                val cookies = login.headers.getAll(HttpHeaders.SetCookie).orEmpty().filter { it.startsWith("ptt_admin_") }.joinToString("; ") { it.substringBefore(';') }
                val path = "/admin/api/tenants/family/guests"
                assertEquals(403, c.post(path) { header(HttpHeaders.Cookie, cookies) }.status.value)
                val issue = c.post(path) {
                    header(HttpHeaders.Cookie, cookies)
                    header("X-PTT-Archive-Request", "1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"Guest","kind":"CHANNEL","destination":"3","hours":1}""")
                }
                assertEquals(200, issue.status.value)
                val pending = ProtocolJson.decodeFromString<IssuedGuestInvite>(issue.bodyAsText())
                assertEquals(8,pending.token.length)
                val redeemed=c.post("/api/v4/guest/activate") {
                    contentType(ContentType.Application.Json);setBody("""{"code":"${pending.token}"}""")
                }
                assertEquals(200,redeemed.status.value)
                val issued = ProtocolJson.decodeFromString<IssuedGuestInvite>(redeemed.bodyAsText())
                assertEquals(200, c.get("/guest/api/status") { header(GUEST_HEADER, issued.token) }.status.value)
                assertEquals(403, c.get("/api/v3/tenants") { header(TOKEN_HEADER, issued.token) }.status.value)
                assertFalse(c.get(path) { header(HttpHeaders.Cookie, cookies) }.bodyAsText().contains(issued.token))
                c.webSocket("/guest/channel?channelId=9&name=Spoof&v=2") {
                    send(Frame.Text(guestJson.encodeToString(GuestHello.serializer(), GuestHello(issued.token))))
                    val welcome = ProtocolJson.decodeFromString<ServerMessage>((withTimeout(5000) { incoming.receive() } as Frame.Text).readText()) as Welcome
                    assertEquals(3, welcome.channel)
                    assertEquals(1, welcome.protocolVersion)
                    assertEquals(listOf("Guest"), welcome.listeners)
                    send(Frame.Text("""{"type":"talk_request"}"""))
                    val floor = ProtocolJson.decodeFromString<ServerMessage>((withTimeout(5000) { incoming.receive() } as Frame.Text).readText()) as Floor
                    assertTrue(floor.isSelf)
                    send(Frame.Binary(true, byteArrayOf(1, 2, 3, 4)))
                    send(Frame.Text("""{"type":"talk_release"}"""))
                    val released = ProtocolJson.decodeFromString<ServerMessage>((withTimeout(5000) { incoming.receive() } as Frame.Text).readText()) as Floor
                    assertNull(released.holderId)
                }
                assertEquals(204, c.delete("$path/${issued.invite.id}") {
                    header(HttpHeaders.Cookie, cookies)
                    header("X-PTT-Archive-Request", "1")
                }.status.value)
                assertEquals(403, c.get("/guest/api/status") { header(GUEST_HEADER, issued.token) }.status.value)
            }
        } finally { root.toFile().deleteRecursively() }
    }
}
