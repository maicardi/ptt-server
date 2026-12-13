package com.github.devapro.pttdroid.server.archive

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.routing.*
import kotlinx.serialization.SerializationException
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TRUST = "ptt_admin_trust"
private const val LEGACY_TRUST = "ptt_archive_trust"
private const val SESSION = "ptt_admin_session"
private const val LEGACY_SESSION = "ptt_archive_session"
private const val IDLE = 3_600_000L
private const val TRUST_AGE = 34_560_000
private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
@Serializable private data class Login(val token: String? = null, val pin: String, val name: String = "")
@Serializable private data class Status(val trusted: Boolean, val authenticated: Boolean)
@Serializable private data class Ids(val ids: List<String>)
@Serializable private data class Rename(val name: String)
@Serializable private data class Count(val count: Int)
@Serializable private data class WebTenantUpdate(val name:String,val maxDevices:Int,val memberInvites:Boolean,val suspended:Boolean)
@Serializable private data class WebInvite(val role:TenantRole=TenantRole.MEMBER,val mayInvite:Boolean=false)
@Serializable private data class WebGuest(val name:String,val kind:GuestDestination,val destination:String,val hours:Long)
@Serializable private data class WebRole(val role:TenantRole,val mayInvite:Boolean=false)
@Serializable private data class WebPermission(val allowed:Boolean)
@Serializable private data class BrowserList(val current: String, val browsers: List<ArchiveBrowser>)

private class ArchiveAuth(private val config: ServerConfig, private val db: ArchiveDatabase) {
    private val random=SecureRandom()
    private data class Session(val browser: String, val trustHash: String, var last: Long)
    private val sessions=LinkedHashMap<String,Session>()
    private fun secret() = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun trustHash(s: String) = hash(config.superAdminToken + ":" + s)
    private fun valid(s: String?) = s != null && s.matches(Regex("[A-Za-z0-9_-]{43}"))
    @Synchronized fun trusted(s: String?): ArchiveBrowser? = if(valid(s)) db.browser(trustHash(s!!)) else null

    @Synchronized fun session(trust: String?, token: String?, touch: Boolean): ArchiveBrowser? {
        if(!valid(trust) || !valid(token)) return null
        val now=System.currentTimeMillis()
        sessions.entries.removeIf { now-it.value.last>=IDLE }
        val s=sessions[hash(token!!)] ?: return null
        if(s.trustHash!=trustHash(trust!!)) return null
        val b=db.browser(s.trustHash) ?: return null
        if(b.id!=s.browser) return null
        if(touch) s.last=now
        return b
    }
    @Synchronized fun open(existingTrust: String?, name: String, allowNew: Boolean): Pair<String,String>? {
        val existing=trusted(existingTrust)
        if(existing==null && !allowNew) return null
        val now=System.currentTimeMillis()
        val trust=if(existing!=null) existingTrust!! else secret()
        val key=trustHash(trust)
        val browser=existing ?: ArchiveBrowser(UUID.randomUUID().toString(),name.trim().take(64).ifBlank { "Browser" },now,now)
        if(existing==null && !db.addBrowser(browser,key)) return null
        db.touch(browser.id,now)
        sessions.entries.removeIf { it.value.browser==browser.id || now-it.value.last>=IDLE }
        val token=secret()
        sessions[hash(token)]=Session(browser.id,key,now)
        db.audit(browser.id,"login")
        return trust to token
    }
    @Synchronized fun logout(token: String?) {
        if(valid(token)) sessions.remove(hash(token!!))?.let { db.audit(it.browser,"logout") }
    }
    @Synchronized fun revoke(id: String) {
        db.revoke(id)
        sessions.entries.removeIf { it.value.browser==id }
    }
}

private fun ApplicationCall.protect() {
    response.header(HttpHeaders.CacheControl,"no-store")
    response.header("X-Content-Type-Options","nosniff")
    response.header("Referrer-Policy","no-referrer")
    response.header("X-Frame-Options","DENY")
    response.header("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; media-src 'self'; connect-src 'self'; img-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
}
private fun ApplicationCall.cookie(name: String, value: String, age: Int? = null) {
    response.cookies.append(Cookie(name,value,encoding=CookieEncoding.RAW,maxAge=age,path="/",secure=true,httpOnly=true,extensions=mapOf("SameSite" to "Strict")))
}
private fun ApplicationCall.mutationAllowed() = request.headers["X-PTT-Archive-Request"]=="1"
private suspend inline fun <reified T> ApplicationCall.body(): T {
    val length=request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    require(length!=null && length in 1..16384)
    val raw=receiveText()
    require(raw.length<=16384)
    return json.decodeFromString<T>(raw)
}
private fun ApplicationCall.filters() = request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
private fun uuid(s: String) = runCatching { UUID.fromString(s).toString()==s }.getOrDefault(false)
private val dateFormat=DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9_-]"),"_").take(40).ifBlank { "_" }
private fun filename(r: ArchiveRecord) = dateFormat.format(Instant.ofEpochMilli(r.startedAt))+"Z_"+safe(r.tenantName)+(if(r.kind=="DIRECT") "_DIRECT_"+safe(r.recipient.orEmpty()) else "_CH"+r.channelId+"_"+safe(r.channelName))+"_"+safe(r.senderName)+"_"+r.id+(if(r.codec=="opus") ".opus" else ".wav")
private fun playable(r: ArchiveRecord?) = r!=null && r.status !in listOf("writing","deleting") && r.durationMs>0
private fun csvCell(value: Any?): String {
    val s=value?.toString().orEmpty()
    val guarded=if(s.trimStart().firstOrNull() in listOf('=','+','-','@','\t','\r','\n')) "'"+s else s
    return "\""+guarded.replace("\"","\"\"")+"\""
}

@Serializable private data class PolicyDashboard(val values:com.github.devapro.pttdroid.server.RuntimePolicyValues,val directArchiveEnabled:Boolean,val deliveryEnabled:Boolean)
@Serializable private data class DeliveryDashboard(val enabled:Boolean,val summary:com.github.devapro.pttdroid.server.delivery.DeliveryOverview?=null,val maxBytes:Long=0,val retentionDays:Int=0,val maxSeconds:Int=0,val graceMinutes:Int=0)

internal fun Route.archiveRoutes(config: ServerConfig, store: TenantStore, service: ArchiveService?, delivery:com.github.devapro.pttdroid.server.delivery.DeliveryStore?=null, authDb:ArchiveDatabase, policy:com.github.devapro.pttdroid.server.RuntimePolicy) {
    val auth=ArchiveAuth(config,authDb)
    suspend fun ApplicationCall.principal(touch: Boolean=false): ArchiveBrowser? {
        protect()
        val b=withContext(Dispatchers.IO) { auth.session((request.cookies[TRUST] ?: request.cookies[LEGACY_TRUST]),(request.cookies[SESSION] ?: request.cookies[LEGACY_SESSION]),touch) }
        if(b==null) respond(HttpStatusCode.Unauthorized)
        return b
    }
    suspend fun ApplicationCall.writePrincipal(): ArchiveBrowser? {
        protect()
        if(!mutationAllowed()) { respond(HttpStatusCode.Forbidden); return null }
        return principal(true)
    }
    // All web administration uses the same validated domain mutations as the radio admin API.
    suspend fun <T:Any> ApplicationCall.webAccess(action:String?=null,target:String="",block:suspend (String,String)->T):T? {
        val b=(if(action==null) principal() else writePrincipal()) ?: return null
        return try {
            withContext(Dispatchers.IO) {
                val result=store.withWebAdmin(block)
                if(action!=null) authDb.audit(b.id,action,target)
                result
            }
        } catch(_:TenantDenied) { respond(HttpStatusCode.Forbidden);null }
        catch(e:UserMergeConflict) { respond(HttpStatusCode.Conflict,mapOf("reason" to e.reason));null }
        catch(_:TenantConflict) { respond(HttpStatusCode.Conflict);null }
        catch(_:SerializationException) { respond(HttpStatusCode.BadRequest);null }
        catch(_:IllegalArgumentException) { respond(HttpStatusCode.BadRequest);null }
    }
    suspend fun ApplicationCall.adminAsset(name:String,type:ContentType) {
        protect()
        val data=ArchiveService::class.java.getResourceAsStream("/admin/"+name)?.use { it.readBytes() }
        if(data==null) respond(HttpStatusCode.NotFound) else respondBytes(data,type)
    }
    suspend fun ApplicationCall.asset(name: String, type: ContentType) {
        protect()
        val data=ArchiveService::class.java.getResourceAsStream("/archive/"+name)?.use { it.readBytes() }
        if(data==null) respond(HttpStatusCode.NotFound) else respondBytes(data,type)
    }
    get("/admin") { call.respondRedirect("/admin/") }
    get("/admin/") { call.adminAsset("index.html",ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
    get("/admin/icon.svg") {
        call.protect()
        val data=ArchiveService::class.java.getResourceAsStream("/branding/walkie-talkie.svg")?.use { it.readBytes() }
        if(data==null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(data,ContentType.parse("image/svg+xml"))
    }
    get("/admin/app.js") { call.adminAsset("app.js",ContentType.parse("application/javascript; charset=utf-8")) }
    get("/admin/style.css") { call.adminAsset("style.css",ContentType.Text.CSS.withCharset(Charsets.UTF_8)) }
    get("/archive") { call.asset("index.html",ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
    get("/archive/style.css") { call.asset("style.css",ContentType.Text.CSS.withCharset(Charsets.UTF_8)) }
    get("/archive/app.js") { call.asset("app.js",ContentType.parse("application/javascript; charset=utf-8")) }

    val telegram=com.github.devapro.pttdroid.server.admin.TelegramSettings(java.nio.file.Path.of(config.tenantDataDir),config.superAdminToken)
    route("/admin/api") {
        get("/user-invites") {
            val result=call.webAccess { token,session -> store.allUserInvites(token,session) } ?: return@get
            call.respond(result)
        }
        delete("/user-invites/{inviteId}") {
            val id=call.parameters["inviteId"].orEmpty()
            call.webAccess("user_invite_revoke",id) { token,session -> store.cancelUserInvite(token,session,id) } ?: return@delete
            call.respond(HttpStatusCode.NoContent)
        }
        get("/users") {
            val result=call.webAccess { token,session -> store.allUsers(token,session) } ?: return@get
            call.respond(result)
        }
        post("/users") {
            val result=call.webAccess("user_create") { token,session ->
                val r=call.body<UserCreateRequest>()
                store.createUser(token,session,r.name,r.memberships,r.maxDevices,r.selfPair)
            } ?: return@post
            call.respond(result)
        }
        put("/users/{userId}") {
            val id=call.parameters["userId"].orEmpty()
            val result=call.webAccess("user_configure",id) { token,session ->
                val r=call.body<UserConfigureRequest>()
                store.configureUser(token,session,id,r.name,r.memberships,r.maxDevices,r.selfPair,r.suspended)
            } ?: return@put
            call.respond(result)
        }
        post("/users/{userId}/merge-configured") {
            val target=call.parameters["userId"].orEmpty()
            val result=call.webAccess("user_merge",target) { token,session ->
                store.mergeConfiguredUsers(token,session,target,call.body<UserMergeRequest>())
            } ?: return@post
            call.respond(result)
        }
        post("/users/{userId}/merge") {
            val source=call.parameters["userId"].orEmpty()
            val result=call.webAccess("user_merge",source) { token,session ->
                store.mergeUsers(token,session,source,call.body<Rename>().name)
            } ?: return@post
            call.respond(result)
        }
        delete("/users/{userId}/devices/{deviceId}") {
            val id=call.parameters["userId"].orEmpty()
            val device=call.parameters["deviceId"].orEmpty()
            call.webAccess("user_device_revoke","$id/$device") { token,session ->
                store.revokeUserDevice(token,session,id,device)
            } ?: return@delete
            call.respond(HttpStatusCode.NoContent)
        }
        post("/users/{userId}/invite") {
            val id=call.parameters["userId"].orEmpty()
            val result=call.webAccess("user_recover",id) { token,session -> store.recoverUser(token,session,id) } ?: return@post
            call.respond(result)
        }
        post("/tenants") {
            val result=call.webAccess("tenant_create") { token,session -> store.create(token,session,call.body<Rename>().name) } ?: return@post
            call.respond(result)
        }
        route("/tenants/{tenantId}") {
            fun ApplicationCall.tenantId()=parameters["tenantId"].orEmpty()
            fun ApplicationCall.deviceId()=parameters["deviceId"].orEmpty()
            put {
                val id=call.tenantId()
                val result=call.webAccess("tenant_configure",id) { token,session ->
                    val req=call.body<WebTenantUpdate>()
                    store.configure(token,session,id,req.name,req.maxDevices,req.memberInvites,req.suspended)
                } ?: return@put
                call.respond(result)
            }
            delete {
                val id=call.tenantId()
                call.webAccess("tenant_delete",id) { token,session -> store.delete(token,session,id) } ?: return@delete
                call.respond(HttpStatusCode.NoContent)
            }
            get("/channels") {
                val result=call.webAccess { token,_ -> store.catalog(token,call.tenantId()) } ?: return@get
                call.respond(result)
            }
            put("/channels") {
                val id=call.tenantId()
                val result=call.webAccess("channels_update",id) { token,session ->
                    store.updateChannels(token,session,id,call.body<ChannelUpdate>()) ?: throw TenantConflict()
                } ?: return@put
                call.respond(result)
            }
            get("/devices") {
                val result=call.webAccess { token,session -> store.devices(token,session,call.tenantId()) } ?: return@get
                call.respond(result)
            }
            put("/devices/{deviceId}/role") {
                val id=call.tenantId(); val device=call.deviceId()
                call.webAccess("role_change","$id/$device") { token,session ->
                    val req=call.body<WebRole>()
                    store.setRole(token,session,id,device,req.role,req.mayInvite)
                } ?: return@put
                call.respond(HttpStatusCode.NoContent)
            }
            put("/devices/{deviceId}/multirx") {
                val id=call.tenantId(); val device=call.deviceId()
                call.webAccess("member_multirx_permission","$id/$device") { token,session ->
                    store.setMultiRx(token,session,id,device,call.body<WebPermission>().allowed)
                } ?: return@put
                call.respond(HttpStatusCode.NoContent)
            }
            put("/devices/{deviceId}/invite") {
                val id=call.tenantId(); val device=call.deviceId()
                call.webAccess("member_invite_permission","$id/$device") { token,session ->
                    store.setMemberInvite(token,session,id,device,call.body<WebPermission>().allowed)
                } ?: return@put
                call.respond(HttpStatusCode.NoContent)
            }
            post("/devices/{deviceId}/disconnect") {
                val id=call.tenantId(); val device=call.deviceId()
                call.webAccess("member_disconnect","$id/$device") { token,session -> store.disconnect(token,session,id,device) } ?: return@post
                call.respond(HttpStatusCode.NoContent)
            }
            delete("/devices/{deviceId}") {
                // Reject stale web pages rather than silently reinterpret the old access-revoke action.
                call.respond(HttpStatusCode.Gone)
            }
            delete("/devices/{deviceId}/credential") {
                val id=call.tenantId(); val device=call.deviceId()
                call.webAccess("device_revoke","$id/$device") { token,session -> store.revokeTenantDevice(token,session,id,device) } ?: return@delete
                call.respond(HttpStatusCode.NoContent)
            }
            get("/guests") {
                val result=call.webAccess { token,session -> store.guests(token,session,call.tenantId()) } ?: return@get
                call.respond(result)
            }
            post("/guests") {
                val id=call.tenantId()
                val result=call.webAccess("guest_create",id) { token,session ->
                    val req=call.body<WebGuest>()
                    store.issueGuest(token,session,id,req.name,req.kind,req.destination,req.hours,shortCode=true)
                } ?: return@post
                call.respond(result)
            }
            post("/guest-invites") {
                val id=call.tenantId()
                val result=call.webAccess("guest_invite",id) { token,session ->
                    val req=call.body<WebGuest>()
                    store.issueGuest(token,session,id,req.name,req.kind,req.destination,req.hours,shortCode=true)
                } ?: return@post
                call.respond(result)
            }
            delete("/guests/{guestId}") {
                val id=call.tenantId(); val guest=call.parameters["guestId"].orEmpty()
                call.webAccess("guest_revoke","$id/$guest") { token,session -> store.revokeGuest(token,session,id,guest) } ?: return@delete
                call.respond(HttpStatusCode.NoContent)
            }
            get("/users") {
                val result=call.webAccess { token,session -> store.tenantUsers(token,session,call.tenantId()) } ?: return@get
                call.respond(result)
            }
            post("/users") {
                val id=call.tenantId()
                val result=call.webAccess("user_membership_add",id) { token,session ->
                    val r=call.body<AddTenantUserRequest>()
                    store.addUserToTenant(token,session,id,r.userId,r.role,r.mayInvite,r.mayMultiRx)
                } ?: return@post
                call.respond(result)
            }
            put("/users/{userId}") {
                val id=call.tenantId(); val user=call.parameters["userId"].orEmpty()
                val result=call.webAccess("user_membership_configure","$id/$user") { token,session ->
                    val r=call.body<TenantUserPermissionsRequest>()
                    store.configureTenantUser(token,session,id,user,r.role,r.mayInvite,r.mayMultiRx)
                } ?: return@put
                call.respond(result)
            }
            delete("/users/{userId}") {
                val id=call.tenantId(); val user=call.parameters["userId"].orEmpty()
                call.webAccess("user_membership_remove","$id/$user") { token,session ->
                    store.removeUserFromTenant(token,session,id,user)
                } ?: return@delete
                call.respond(HttpStatusCode.NoContent)
            }
            get("/invites") {
                val result=call.webAccess { token,session -> store.invites(token,session,call.tenantId()) } ?: return@get
                call.respond(result)
            }
            post("/invites") {
                val id=call.tenantId()
                val result=call.webAccess("invite_create",id) { token,session ->
                    val req=call.body<NamedTenantInviteRequest>()
                    store.inviteNamedUser(token,session,id,req.name,req.role,req.mayInvite,req.mayMultiRx)
                } ?: return@post
                call.respond(result)
            }
            delete("/invites/{inviteId}") {
                val id=call.tenantId(); val invite=call.parameters["inviteId"].orEmpty()
                call.webAccess("invite_revoke","$id/$invite") { token,session -> store.cancelInvite(token,session,id,invite) } ?: return@delete
                call.respond(HttpStatusCode.NoContent)
            }
            get("/audit") {
                val result=call.webAccess { token,session -> store.audit(token,session,call.tenantId()) } ?: return@get
                call.respond(result)
            }
        }
        get("/overview") {
            call.principal() ?: return@get
            call.respond(com.github.devapro.pttdroid.server.admin.AdminOverview(store.webTenants(),service!=null,delivery!=null,telegram.status()))
        }
        get("/telegram") { call.principal() ?: return@get;call.respond(telegram.status()) }
        put("/telegram") {
            val b=call.writePrincipal() ?: return@put
            val req=try { call.body<com.github.devapro.pttdroid.server.admin.TelegramUpdate>() } catch(_:Exception) { call.respond(HttpStatusCode.BadRequest);return@put }
            try { withContext(Dispatchers.IO) { telegram.update(req);authDb.audit(b.id,"telegram_update") } } catch(_:IllegalArgumentException) { call.respond(HttpStatusCode.BadRequest);return@put }
            call.respond(telegram.status())
        }
        post("/telegram/test") {
            val b=call.writePrincipal() ?: return@post
            if(!withContext(Dispatchers.IO) { telegram.test() }) { call.respond(HttpStatusCode.BadGateway);return@post }
            withContext(Dispatchers.IO) { authDb.audit(b.id,"telegram_test") }
            call.respond(HttpStatusCode.NoContent)
        }
    }
    route("/archive/api") {
        get("/status") {
            call.protect()
            val status=withContext(Dispatchers.IO) {
                val trust=(call.request.cookies[TRUST] ?: call.request.cookies[LEGACY_TRUST])
                Status(auth.trusted(trust)!=null,auth.session(trust,(call.request.cookies[SESSION] ?: call.request.cookies[LEGACY_SESSION]),false)!=null)
            }
            call.respond(status)
        }
        post("/login") {
            call.protect()
            if(!call.mutationAllowed()) { call.respond(HttpStatusCode.Forbidden); return@post }
            val req=try { call.body<Login>() } catch(_: Exception) { call.respond(HttpStatusCode.BadRequest); return@post }
            val trust=(call.request.cookies[TRUST] ?: call.request.cookies[LEGACY_TRUST])
            val known=withContext(Dispatchers.IO) { auth.trusted(trust)!=null }
            if(!store.verifyArchiveLogin(req.token,known,req.pin)) { call.respond(HttpStatusCode.Forbidden); return@post }
            val pair=withContext(Dispatchers.IO) { auth.open(trust,req.name,!known) }
            if(pair==null) { call.respond(HttpStatusCode.Conflict); return@post }
            call.response.cookies.append(Cookie(LEGACY_TRUST,"",maxAge=0,path="/archive",secure=true,httpOnly=true))
            call.response.cookies.append(Cookie(LEGACY_SESSION,"",maxAge=0,path="/archive",secure=true,httpOnly=true))
            call.cookie(TRUST,pair.first,TRUST_AGE)
            call.cookie(SESSION,pair.second)
            call.respond(HttpStatusCode.NoContent)
        }
        post("/logout") {
            call.protect()
            if(!call.mutationAllowed()) { call.respond(HttpStatusCode.Forbidden); return@post }
            withContext(Dispatchers.IO) { auth.logout((call.request.cookies[SESSION] ?: call.request.cookies[LEGACY_SESSION])) }
            call.cookie(SESSION,"",0)
            call.response.cookies.append(Cookie(LEGACY_SESSION,"",maxAge=0,path="/archive",secure=true,httpOnly=true))
            call.respond(HttpStatusCode.NoContent)
        }
        post("/touch") {
            call.writePrincipal() ?: return@post
            call.respond(HttpStatusCode.NoContent)
        }
        get("/records") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@get }
            call.principal() ?: return@get
            val f=call.filters()
            val offset=f["offset"]?.toIntOrNull()?.coerceIn(0,10_000_000) ?: 0
            call.respond(withContext(Dispatchers.IO) { service.db.search(f,50,offset) })
        }
        get("/facets") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@get }
            call.principal() ?: return@get
            call.respond(withContext(Dispatchers.IO) { service.db.facets() })
        }
        get("/stats") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@get }
            call.principal() ?: return@get
            call.respond(withContext(Dispatchers.IO) { service.stats(call.request.queryParameters["kind"]?.takeIf { it in setOf("GROUP","DIRECT") }) })
        }
        get("/policy") {
            call.principal() ?: return@get
            call.respond(PolicyDashboard(policy.current,(service?.directEnabled==true),delivery!=null))
        }
        put("/policy") {
            val b=call.writePrincipal() ?: return@put
            val value=try { call.body<com.github.devapro.pttdroid.server.RuntimePolicyValues>().also { it.validate() } } catch(_:Exception) { call.respond(HttpStatusCode.BadRequest);return@put }
            withContext(Dispatchers.IO) { policy.update(value);authDb.audit(b.id,"policy_update") }
            call.respond(PolicyDashboard(policy.current,(service?.directEnabled==true),delivery!=null))
        }
        get("/delivery/stats") {
            call.principal() ?: return@get
            val summary=withContext(Dispatchers.IO) { delivery?.overview(System.currentTimeMillis()) }
            val limits=policy.current
            call.respond(DeliveryDashboard(summary!=null,summary,limits.deliveryMaxBytes,limits.deliveryRetentionDays,
                limits.deliveryMaxSeconds,limits.deliveryGroupGraceMinutes))
        }
        get("/audit") {
            call.principal() ?: return@get
            call.respond(withContext(Dispatchers.IO) { authDb.audits() })
        }
        get("/browsers") {
            val b=call.principal() ?: return@get
            call.respond(withContext(Dispatchers.IO) { BrowserList(b.id,authDb.browsers()) })
        }
        put("/browsers/{id}") {
            val b=call.writePrincipal() ?: return@put
            val id=call.parameters["id"].orEmpty()
            val req=try { call.body<Rename>() } catch(_:Exception) { call.respond(HttpStatusCode.BadRequest); return@put }
            if(!uuid(id) || req.name.trim().length !in 1..64) { call.respond(HttpStatusCode.BadRequest); return@put }
            withContext(Dispatchers.IO) { authDb.renameBrowser(id,req.name.trim()); authDb.audit(b.id,"browser_rename",id) }
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/browsers/{id}") {
            val b=call.writePrincipal() ?: return@delete
            val id=call.parameters["id"].orEmpty()
            if(!uuid(id)) { call.respond(HttpStatusCode.BadRequest); return@delete }
            withContext(Dispatchers.IO) { auth.revoke(id); authDb.audit(b.id,"browser_revoke",id) }
            if(id==b.id) { call.cookie(TRUST,"",0); call.cookie(SESSION,"",0) }
            call.respond(HttpStatusCode.NoContent)
        }
        get("/audio/{id}") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@get }
            val b=call.principal(true) ?: return@get
            val id=call.parameters["id"].orEmpty()
            if(!uuid(id)) { call.respond(HttpStatusCode.NotFound); return@get }
            val record=withContext(Dispatchers.IO) { service.db.get(id) }
            if(!playable(record)) { call.respond(HttpStatusCode.NotFound); return@get }
            val r=record!!
            val file=service.path(r).toFile()
            if(!file.isFile) { call.respond(HttpStatusCode.NotFound); return@get }
            val download=call.request.queryParameters["download"]=="1"
            withContext(Dispatchers.IO) { authDb.audit(b.id,if(download) "download" else "play",id) }
            if(download) call.response.header(HttpHeaders.ContentDisposition,ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName,filename(r)).toString())
            call.respond(LocalFileContent(file,ContentType.parse(if(r.codec=="opus") "audio/ogg" else "audio/wav")))
        }
        post("/delete") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@post }
            val b=call.writePrincipal() ?: return@post
            val ids=try { call.body<Ids>().ids.distinct() } catch(_:Exception) { call.respond(HttpStatusCode.BadRequest); return@post }
            if(ids.size !in 1..100 || ids.any { !uuid(it) }) { call.respond(HttpStatusCode.BadRequest); return@post }
            val count=withContext(Dispatchers.IO) {
                ids.count { id -> service.delete(id).also { if(it) authDb.audit(b.id,"delete",id) } }
            }
            call.respond(Count(count))
        }
        get("/csv") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@get }
            val b=call.principal(true) ?: return@get
            val page=withContext(Dispatchers.IO) { service.db.search(call.filters(),10000,0).also { authDb.audit(b.id,"csv",it.records.size.toString()) } }
            val csv=buildString {
                appendLine("id,startedUtc,tenant,channel,channelName,sender,durationMs,codec,status,peers,kind,recipient")
                page.records.forEach { r ->
                    appendLine(listOf(r.id,Instant.ofEpochMilli(r.startedAt),r.tenantName,r.channelId,r.channelName,r.senderName,r.durationMs,r.codec,r.status,r.peers.joinToString("; ") { it.name },r.kind,r.recipient).joinToString(",") { csvCell(it) })
                }
            }
            call.response.header(HttpHeaders.ContentDisposition,"attachment; filename=\"walkie-talkie-archive.csv\"")
            call.respondText(csv,ContentType.parse("text/csv; charset=utf-8"))
        }
        post("/zip") {
            val service=service ?: run { call.protect();call.respond(HttpStatusCode.NotFound);return@post }
            val b=call.writePrincipal() ?: return@post
            val ids=try { call.body<Ids>().ids.distinct() } catch(_:Exception) { call.respond(HttpStatusCode.BadRequest); return@post }
            if(ids.size !in 1..100 || ids.any { !uuid(it) }) { call.respond(HttpStatusCode.BadRequest); return@post }
            val records=withContext(Dispatchers.IO) { ids.mapNotNull { service.db.get(it) }.filter { playable(it) && Files.isRegularFile(service.path(it)) } }
            if(records.isEmpty() || records.sumOf { it.sizeBytes }>250_000_000L) { call.respond(HttpStatusCode.BadRequest); return@post }
            withContext(Dispatchers.IO) { records.forEach { authDb.audit(b.id,"zip_download",it.id) } }
            call.response.header(HttpHeaders.ContentDisposition,"attachment; filename=\"walkie-talkie-archive.zip\"")
            call.respondOutputStream(ContentType.parse("application/zip")) {
                ZipOutputStream(this).use { zip ->
                    zip.setLevel(0)
                    records.forEach { r ->
                        val file=service.path(r)
                        if(Files.isRegularFile(file)) {
                            zip.putNextEntry(ZipEntry(filename(r)))
                            Files.newInputStream(file).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            }
        }
    }
}
