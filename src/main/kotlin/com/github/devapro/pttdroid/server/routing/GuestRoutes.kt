package com.github.devapro.pttdroid.server.routing

import com.github.devapro.pttdroid.server.ServerConfig
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable internal data class GuestHello(val token: String, val pin: String? = null,val opus:Boolean=false,val alerts:Boolean=false,val alertsOnly:Boolean=false)
@Serializable private data class GuestStatus(val invite: GuestInviteInfo, val protectedChannel: Boolean, val directEnabled: Boolean, val archiveEnabled: Boolean)
internal const val GUEST_HEADER = "X-PTT-Guest"
internal val guestJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun ApplicationCall.guestHeaders() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("X-Frame-Options", "DENY")
    response.header("Permissions-Policy", "microphone=(self), camera=(), geolocation=()")
    response.header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; worker-src 'self'; manifest-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
}
internal suspend fun io.ktor.server.websocket.DefaultWebSocketServerSession.readGuestHello(): GuestHello? =
    withTimeoutOrNull(5000L) {
        val frame = incoming.receiveCatching().getOrNull() as? Frame.Text ?: return@withTimeoutOrNull null
        if (frame.data.size > 512) return@withTimeoutOrNull null
        runCatching { guestJson.decodeFromString<GuestHello>(frame.readText()) }.getOrNull()
    }

internal fun Route.guestRoutes(config: ServerConfig, authority: TenantStore, directEnabled: Boolean) {
    suspend fun ApplicationCall.asset(name: String, type: ContentType) {
        guestHeaders()
        val data = GuestHello::class.java.getResourceAsStream("/guest/$name")?.use { it.readBytes() }
        if (data == null) respond(HttpStatusCode.NotFound) else respondBytes(data, type)
    }
    get("/guest") { call.respondRedirect("/guest/") }
    get("/guest/") { call.asset("index.html", ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
    get("/guest/icon.svg") {
        call.guestHeaders()
        val data=GuestHello::class.java.getResourceAsStream("/branding/walkie-talkie.svg")?.use { it.readBytes() }
        if(data==null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(data,ContentType.parse("image/svg+xml"))
    }
    get("/guest/account.js") { call.asset("account.js", ContentType.parse("application/javascript; charset=utf-8")) }
    get("/guest/app.js") { call.asset("app.js", ContentType.parse("application/javascript; charset=utf-8")) }
    get("/guest/opus.js") { call.asset("opus.js", ContentType.parse("application/javascript; charset=utf-8")) }
    get("/guest/audio.js") { call.asset("audio.js", ContentType.parse("application/javascript; charset=utf-8")) }
    get("/guest/manifest.webmanifest") { call.asset("manifest.webmanifest", ContentType.parse("application/manifest+json")) }
    get("/guest/sw.js") { call.asset("sw.js", ContentType.parse("application/javascript; charset=utf-8")) }
    get("/guest/style.css") { call.asset("style.css", ContentType.Text.CSS.withCharset(Charsets.UTF_8)) }
    get("/guest/api/status") {
        call.guestHeaders()
        try {
            val (invite, requiresPin) = authority.guestStatus(call.request.headers[GUEST_HEADER].orEmpty())
            call.respond(GuestStatus(invite, requiresPin, directEnabled, config.archiveEnabled && config.archiveUsersInformed))
        } catch (_: TenantDenied) { call.respond(HttpStatusCode.Forbidden) }
    }
    // Browser WebSocket cannot send arbitrary HTTP headers. The credential is
    // sent only in the first encrypted frame, never in the request URL.
    webSocket("/web/channel/{tenantId}/{channelId}") {
        val hello = readGuestHello()
        val tenantId = call.parameters["tenantId"].orEmpty()
        val channel = call.parameters["channelId"]?.toIntOrNull()
        val profile = hello?.let { try { authority.myUser(it.token) } catch (_: TenantDenied) { null } }
        if (hello == null || profile == null || channel == null ||
            profile.user.memberships.none { it.tenantId == tenantId }) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Access denied"))
            return@webSocket
        }
        relaySocket(config, admit = { id, pin, session, joined ->
            authority.admit(hello.token, tenantId, id, pin, session, joined)
        }, leave = { id, sessionId -> authority.leave(tenantId, id, sessionId) },
            guestChannel = channel, guestName = profile.user.name, guestPin = hello.pin,
            guestProtocol = if (hello.opus) 2 else 1, browserRadio = directEnabled)
    }
    webSocket("/guest/channel") {
        val hello = readGuestHello()
        val g = hello?.let { try { authority.guestScope(it.token) } catch (_: TenantDenied) { null } }
        if (hello == null || g == null || g.kind != GuestDestination.CHANNEL) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Access denied"))
            return@webSocket
        }
        val channel = g.destination.toInt()
        withTimeoutOrNull((g.expiresAt - System.currentTimeMillis()).coerceAtLeast(1L)) {
            relaySocket(config, admit = { id, pin, session, joined ->
                authority.admitGuest(hello.token, g.tenantId, id, pin, session, joined)
            }, leave = { id, sessionId -> authority.leave(g.tenantId, id, sessionId) },
                guestChannel = channel, guestName = g.name, guestPin = hello.pin,guestProtocol=if(hello.opus) 2 else 1)
        }
        close(CloseReason(CloseReason.Codes.NORMAL, "Guest session ended"))
    }
}
