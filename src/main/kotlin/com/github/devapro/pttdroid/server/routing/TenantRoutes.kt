package com.github.devapro.pttdroid.server.routing

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.archive.ArchiveService
import com.github.devapro.pttdroid.server.archive.archiveRoutes
import com.github.devapro.pttdroid.server.delivery.DeliveryStore
import com.github.devapro.pttdroid.server.delivery.deliveryRoutes
import com.github.devapro.pttdroid.server.delivery.directLiveSocket
import com.github.devapro.pttdroid.server.delivery.guestDirectRoutes
import com.github.devapro.pttdroid.server.protocol.ProtocolJson
import com.github.devapro.pttdroid.server.protocol.PROTOCOL_VERSION
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import kotlinx.coroutines.*
import io.ktor.server.request.*
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.ktor.server.websocket.webSocket
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private const val ADMIN_SESSION_HEADER = "X-PTT-Admin-Session"
@Serializable private data class PinRequest(val pin: String)
@Serializable private data class PinStatus(val configured: Boolean)
@Serializable private data class CreateTenantRequest(val name: String)
@Serializable private data class ConfigureTenantRequest(val name: String, val maxDevices: Int, val memberInvites: Boolean, val suspended: Boolean)
@Serializable private data class InviteRequest(val role: TenantRole = TenantRole.MEMBER, val mayInvite: Boolean = false)
@Serializable internal data class UserCreateRequest(val name: String, val memberships: List<Membership>, val maxDevices: Int? = 3, val selfPair: Boolean = true)
@Serializable internal data class UserConfigureRequest(val name: String, val memberships: List<Membership>, val maxDevices: Int? = 3, val selfPair: Boolean = true, val suspended: Boolean = false)
@Serializable internal data class NamedTenantInviteRequest(val name: String, val role: TenantRole = TenantRole.MEMBER, val mayInvite: Boolean = false, val mayMultiRx: Boolean = false)
@Serializable internal data class AddTenantUserRequest(val userId: String, val role: TenantRole = TenantRole.MEMBER, val mayInvite: Boolean = false, val mayMultiRx: Boolean = false)
@Serializable internal data class TenantUserPermissionsRequest(val role: TenantRole, val mayInvite: Boolean, val mayMultiRx: Boolean)
@Serializable private data class UserActivationRequest(val code: String)
@Serializable internal data class GuestCreateRequest(val name: String, val kind: GuestDestination, val destination: String, val hours: Long)
@Serializable private data class ActivateRequest(val code: String, val name: String, val pin: String = "")
@Serializable private data class OwnRadioRequest(val name: String, val deviceToken: String? = null) {
    override fun toString() = "OwnRadioRequest(credentials=<redacted>)"
}
@Serializable private data class MemberInviteRequest(val allowed: Boolean)
@Serializable private data class RoleRequest(val role: TenantRole, val mayInvite: Boolean = false)
@Serializable private data class ApiHealth(val status: String = "ok", val protocolVersion: Int = PROTOCOL_VERSION, val tenantApiVersion: Int = 1)

private fun ApplicationCall.token() = request.headers[TOKEN_HEADER].orEmpty()
private fun ApplicationCall.adminSession() = request.headers[ADMIN_SESSION_HEADER].orEmpty()
private fun ApplicationCall.id() = parameters["tenantId"].orEmpty()

private suspend inline fun <reified T> ApplicationCall.body(): T {
    val raw = receiveText()
    require(raw.length <= 65536)
    return ProtocolJson.decodeFromString<T>(raw)
}

private suspend fun ApplicationCall.checked(block: suspend () -> Unit) {
    response.header("Cache-Control", "no-store")
    try { block() }
    catch (_: TenantDenied) { respond(HttpStatusCode.Forbidden) }
    catch (_: TenantConflict) { respond(HttpStatusCode.Conflict) }
    catch (_: SerializationException) { respond(HttpStatusCode.BadRequest) }
    catch (_: IllegalArgumentException) { respond(HttpStatusCode.BadRequest) }
}

/** Exclusive route set: legacy shared-token routes are not installed when this mode is enabled. */
internal fun Route.tenantRoutes(config: ServerConfig, archive: ArchiveService? = null, delivery: DeliveryStore? = null, policy:com.github.devapro.pttdroid.server.RuntimePolicy = com.github.devapro.pttdroid.server.RuntimePolicy(config)) {
    val store = TenantStore(config, archive = archive, delivery = delivery)
    if(delivery!=null) {
        val app = application
        val heartbeat = app.launch(Dispatchers.IO) {
            while(isActive) { store.heartbeatDelivery(); delay(10_000) }
        }
        app.monitor.subscribe(ApplicationStopped) { heartbeat.cancel() }
    }
    val authDb=archive?.db ?: com.github.devapro.pttdroid.server.archive.ArchiveDatabase(java.nio.file.Path.of(config.tenantDataDir).resolve("admin-auth.db"))
    if(archive==null) application.monitor.subscribe(ApplicationStopped) { authDb.close() }
    archiveRoutes(config, store, archive, delivery,authDb,policy)
    val relay = config.copy(maxChannel = TENANT_CHANNELS)
    val directHub = com.github.devapro.pttdroid.server.delivery.DirectLiveHub()
    guestRoutes(relay, store, delivery != null)
    if (delivery != null) {
        guestDirectRoutes(relay, store, delivery, directHub)
        directLiveSocket(relay, store, delivery, directHub, browser = true)
    }
    get("/health") { call.respond(ApiHealth()) }
    route("/api/v4") {
        post("/activate") {
            call.checked {
                val r = call.body<UserActivationRequest>()
                call.respond(store.activateUser(r.code, call.request.local.remoteHost))
            }
        }
        post("/web/activate") {
            call.checked {
                val r = call.body<UserActivationRequest>()
                call.respond(store.activateBrowser(r.code, call.request.local.remoteHost))
            }
        }
        post("/guest/activate") {
            call.checked {
                val r = call.body<UserActivationRequest>()
                call.respond(store.activateGuest(r.code, call.request.local.remoteHost))
            }
        }
        post("/tenants/{tenantId}/guest-invites") {
            call.checked {
                val r = call.body<GuestCreateRequest>()
                call.respond(store.issueGuest(call.token(), call.adminSession(), call.id(), r.name, r.kind, r.destination, r.hours, shortCode = true))
            }
        }
        get("/me") { call.checked { call.respond(store.myUser(call.token())) } }
        post("/me/devices/invite") { call.checked { call.respond(store.pairDevice(call.token())) } }
        delete("/me/devices/{deviceId}") {
            call.checked {
                store.revokeOwnDevice(call.token(), call.parameters["deviceId"].orEmpty())
                call.respond(HttpStatusCode.NoContent)
            }
        }
        post("/tenants/{tenantId}/users/invite") {
            call.checked {
                val r = call.body<NamedTenantInviteRequest>()
                call.respond(store.inviteNamedUser(call.token(), call.adminSession(), call.id(), r.name, r.role, r.mayInvite, r.mayMultiRx))
            }
        }
        get("/tenants/{tenantId}/users") { call.checked { call.respond(store.tenantUsers(call.token(), call.adminSession(), call.id())) } }
        post("/tenants/{tenantId}/users") {
            call.checked {
                val r = call.body<AddTenantUserRequest>()
                call.respond(store.addUserToTenant(call.token(), call.adminSession(), call.id(), r.userId, r.role, r.mayInvite, r.mayMultiRx))
            }
        }
        put("/tenants/{tenantId}/users/{userId}") {
            call.checked {
                val r = call.body<TenantUserPermissionsRequest>()
                call.respond(store.configureTenantUser(call.token(), call.adminSession(), call.id(), call.parameters["userId"].orEmpty(), r.role, r.mayInvite, r.mayMultiRx))
            }
        }
        delete("/tenants/{tenantId}/users/{userId}") {
            call.checked {
                store.removeUserFromTenant(call.token(), call.adminSession(), call.id(), call.parameters["userId"].orEmpty())
                call.respond(HttpStatusCode.NoContent)
            }
        }
        get("/super/invites") { call.checked { call.respond(store.allUserInvites(call.token(), call.adminSession())) } }
        delete("/super/invites/{inviteId}") {
            call.checked {
                store.cancelUserInvite(call.token(), call.adminSession(), call.parameters["inviteId"].orEmpty())
                call.respond(HttpStatusCode.NoContent)
            }
        }
        get("/super/users") { call.checked { call.respond(store.allUsers(call.token(), call.adminSession())) } }
        post("/super/users") {
            call.checked {
                val r = call.body<UserCreateRequest>()
                call.respond(store.createUser(call.token(), call.adminSession(), r.name, r.memberships, r.maxDevices, r.selfPair))
            }
        }
        put("/super/users/{userId}") {
            call.checked {
                val r = call.body<UserConfigureRequest>()
                call.respond(store.configureUser(call.token(), call.adminSession(), call.parameters["userId"].orEmpty(),
                    r.name, r.memberships, r.maxDevices, r.selfPair, r.suspended))
            }
        }
        post("/super/users/{userId}/invite") {
            call.checked { call.respond(store.recoverUser(call.token(), call.adminSession(), call.parameters["userId"].orEmpty())) }
        }
    }
    route("/api/v3") {
        post("/activate") { call.respond(HttpStatusCode.Gone) }
        put("/device/description") {
            call.checked {
                store.describeDevice(call.token(), call.body<DeviceDescription>())
                call.respond(HttpStatusCode.NoContent)
            }
        }
        get("/admin/pin") { call.checked { call.respond(PinStatus(store.pinStatus(call.token()))) } }
        post("/admin/pin") { call.checked { store.enrollPin(call.token(), call.body<PinRequest>().pin); call.respond(HttpStatusCode.NoContent) } }
        post("/admin/session") { call.checked { call.respond(store.elevate(call.token(), call.body<PinRequest>().pin)) } }
        delete("/admin/session") { call.checked { store.endElevation(call.token(), call.adminSession()); call.respond(HttpStatusCode.NoContent) } }
        get("/tenants") { call.checked { call.respond(store.list(call.token())) } }
        get("/super/tenants") { call.checked { call.respond(store.all(call.token(), call.adminSession())) } }
        post("/super/tenants") { call.checked { call.respond(store.create(call.token(), call.adminSession(), call.body<CreateTenantRequest>().name)) } }
        put("/super/tenants/{tenantId}") {
            call.checked {
                val r = call.body<ConfigureTenantRequest>()
                call.respond(store.configure(call.token(), call.adminSession(), call.id(), r.name, r.maxDevices, r.memberInvites, r.suspended))
            }
        }
        delete("/super/tenants/{tenantId}") { call.checked { store.delete(call.token(), call.adminSession(), call.id()); call.respond(HttpStatusCode.NoContent) } }
        post("/super/tenants/{tenantId}/own-radio") {
            call.checked {
                val r = call.body<OwnRadioRequest>()
                call.respond(store.enrollOwnRadio(call.token(), call.adminSession(), call.id(), r.name, r.deviceToken))
            }
        }
        put("/super/tenants/{tenantId}/devices/{deviceId}") {
            call.checked {
                val r = call.body<RoleRequest>()
                store.setRole(call.token(), call.adminSession(), call.id(), call.parameters["deviceId"].orEmpty(), r.role, r.mayInvite)
                call.respond(HttpStatusCode.NoContent)
            }
        }
        route("/tenants/{tenantId}") {
            if (delivery != null) deliveryRoutes(config, store, delivery, directHub)
            get("/channels") { call.checked { call.respond(store.catalog(call.token(), call.id())) } }
            get("/presence") {
                call.checked {
                    val raw = call.request.headers["X-PTT-Presence-Pins"].orEmpty()
                    require(raw.length <= 160)
                    val pins = raw.split(',').mapNotNull { item ->
                        val parts = item.split(':', limit = 2)
                        val id = parts.firstOrNull()?.toIntOrNull()
                        val pin = parts.getOrNull(1)
                        if (id != null && id in 1..TENANT_CHANNELS && pin != null && pin.length == 4 && pin.all { it in '0'..'9' }) id to pin else null
                    }.toMap()
                    call.respond(store.presence(call.token(), call.id(), pins))
                }
            }
            put("/channels") {
                call.checked {
                    val result = store.updateChannels(call.token(), call.adminSession(), call.id(), call.body<ChannelUpdate>())
                    if (result == null) call.respond(HttpStatusCode.Conflict) else call.respond(result)
                }
            }
            put("/name") { call.checked { call.respond(store.rename(call.token(), call.adminSession(), call.id(), call.body<CreateTenantRequest>().name)) } }
            post("/invites") { call.respond(HttpStatusCode.Gone) }
            get("/invites") { call.checked { call.respond(store.invites(call.token(), call.adminSession(), call.id())) } }
            delete("/invites/{inviteId}") {
                call.checked {
                    store.cancelInvite(call.token(), call.adminSession(), call.id(), call.parameters["inviteId"].orEmpty())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            get("/devices") { call.checked { call.respond(store.devices(call.token(), call.adminSession(), call.id())) } }
            put("/devices/{deviceId}/multirx-permission") {
                call.checked {
                    store.setMultiRx(call.token(), call.adminSession(), call.id(), call.parameters["deviceId"].orEmpty(), call.body<MemberInviteRequest>().allowed)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            put("/devices/{deviceId}/invite-permission") {
                call.checked {
                    store.setMemberInvite(call.token(), call.adminSession(), call.id(), call.parameters["deviceId"].orEmpty(), call.body<MemberInviteRequest>().allowed)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            post("/devices/{deviceId}/disconnect") {
                call.checked {
                    store.disconnect(call.token(), call.adminSession(), call.id(), call.parameters["deviceId"].orEmpty())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            delete("/devices/{deviceId}") {
                call.checked {
                    store.revoke(call.token(), call.adminSession(), call.id(), call.parameters["deviceId"].orEmpty())
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            get("/audit") { call.checked { call.respond(store.audit(call.token(), call.adminSession(), call.id())) } }
            webSocket("/channel/{channelId}") {
                val id = call.id()
                val token = call.token()
                relaySocket(relay, admit = { channel, pin, session, joined ->
                    store.admit(token, id, channel, pin, session, joined)
                }, leave = { channel, sessionId -> store.leave(id, channel, sessionId) })
            }
        }
    }
}
