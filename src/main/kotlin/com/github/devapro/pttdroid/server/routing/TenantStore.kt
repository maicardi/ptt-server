package com.github.devapro.pttdroid.server.routing

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.archive.ArchiveService
import com.github.devapro.pttdroid.server.delivery.DeviceClass
import com.github.devapro.pttdroid.server.delivery.DeliveryStore
import kotlinx.coroutines.Dispatchers
import org.slf4j.LoggerFactory
import com.github.devapro.pttdroid.server.delivery.RadioDevice
import com.github.devapro.pttdroid.server.domain.ChannelRegistry
import com.github.devapro.pttdroid.server.domain.PttChannel
import com.github.devapro.pttdroid.server.domain.PttSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal const val FAMILY_TENANT = "family"
internal const val TENANT_CHANNELS = 20
internal const val MAX_TENANTS = 4
private const val INVITE_MS = 86_400_000L
private const val ADMIN_MS = 900_000L

@Serializable internal data class TenantInfo(val id: String, val name: String, val maxDevices: Int = 50, val memberInvites: Boolean = false, val suspended: Boolean = false)
@Serializable internal enum class TenantRole { MEMBER, ADMIN }
@Serializable internal data class Membership(val tenantId: String, val role: TenantRole = TenantRole.MEMBER, val mayInvite: Boolean = false, val mayMultiRx: Boolean = false)
@Serializable internal data class DeviceDescription(val platform: String, val manufacturer: String = "", val model: String = "")
@Serializable internal data class DeviceRecord(val id: String, val name: String, val tokenHash: String, val pinVerifier: String, val memberships: List<Membership> = emptyList(), val description: DeviceDescription? = null, val userId: String? = null, val browser: Boolean = false)
@Serializable internal data class DeviceInfo(val id: String, val name: String, val role: TenantRole, val mayInvite: Boolean, val mayMultiRx: Boolean = false, val description: DeviceDescription? = null)
@Serializable internal data class TenantAccess(val tenant: TenantInfo, val role: TenantRole, val mayInvite: Boolean, val mayMultiRx: Boolean = false)
@Serializable internal data class InviteRecord(val id: String, val tenantId: String, val hash: String, val expiresAt: Long, val role: TenantRole, val mayInvite: Boolean, val issuedBy: String = "super")
@Serializable internal data class InviteInfo(val id: String, val expiresAt: Long, val userId: String? = null, val name: String? = null)
@Serializable internal data class IssuedInvite(val id: String, val code: String, val expiresAt: Long)
@Serializable internal data class ActivatedDevice(val deviceId: String, val token: String)
@Serializable internal data class AdminSession(val token: String, val expiresAt: Long)
@Serializable internal data class AuditEntry(val at: Long, val actor: String, val tenantId: String, val action: String)
@Serializable private data class TenantData(
    val tenants: List<TenantInfo> = listOf(TenantInfo(FAMILY_TENANT, "Famiglia")),
    val devices: List<DeviceRecord> = emptyList(),
    val invites: List<InviteRecord> = emptyList(),
    val audit: List<AuditEntry> = emptyList(),
    val superPinVerifier: String,
    val guests: List<GuestInvite> = emptyList(),
    val users: List<UserRecord> = emptyList(),
    val userInvites: List<UserActivationInvite> = emptyList(),
)
internal class TenantDenied : IllegalStateException()
internal class TenantConflict : IllegalStateException()

/** Single authority lock: membership checks, admission, revocation and durable mutations serialize.
 * No token or invite code is persisted in clear text. Channel state is scoped to an immutable UUID.
 */
internal class TenantStore(private val config: ServerConfig, private val archive: ArchiveService? = null, private val delivery: DeliveryStore? = null, private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Mutex()
    private val deliveryLog = LoggerFactory.getLogger("GroupPresence")
    private suspend fun notePresence(block: (DeliveryStore) -> Unit) {
        val storage = delivery ?: return
        withContext(Dispatchers.IO) {
            try { block(storage) } catch (e: Exception) { deliveryLog.error("Unable to persist group presence",e) }
        }
    }
    suspend fun heartbeatDelivery() = lock.withLock {
        notePresence { it.presenceHeartbeat(live.keys.toList(),clock()) }
    }
    private val random = SecureRandom()
    private val activationCodes = ActivationCodes(config.superAdminToken)
    private val activationThrottle = ActivationThrottle()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val root = Path.of(config.tenantDataDir).toAbsolutePath()
    private val file = root.resolve("tenants.json")
    private val superHash = hash(config.superAdminToken)
    private data class Elevated(val actor: String, val expiry: Long)
    private data class Live(val tenant: String, val device: String, val channel: Int, val session: PttSession)
    private data class Space(val registry: ChannelRegistry, val directory: ChannelDirectory)
    private val spaces = mutableMapOf<String, Space>()
    private val live = mutableMapOf<String, Live>()
    private val elevated = mutableMapOf<String, Elevated>()
    // Short-lived internal bridge for authenticated web requests; never returned to clients.
    private val webElevated = mutableMapOf<String, Elevated>()
    private val attempts = mutableMapOf<String, Pair<Int, Long>>()
    @Volatile private var data: TenantData

    init {
        require(config.tenantDataDir.isNotBlank())
        require(config.superAdminToken.matches(Regex("[0-9a-fA-F]{64,128}")) && config.superAdminToken != config.accessToken) { "A separate high entropy super admin credential is required" }
        require(validPin(config.adminPassword)) { "Super admin PIN must be six ASCII digits" }
        Files.createDirectories(root)
        data = if (Files.exists(file)) json.decodeFromString<TenantData>(Files.readString(file)) else {
            // Refuse to silently discard legacy channels above 20. Production migration remains offline.
            val legacy = config.channelFile.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            val target = root.resolve("$FAMILY_TENANT-channels.json")
            if (legacy != null && Files.exists(legacy) && !Files.exists(target)) {
                val tree = json.parseToJsonElement(Files.readString(legacy)).jsonObject
                val rows = tree["channels"]?.jsonArray.orEmpty()
                require(rows.all { it.jsonObject.getValue("id").jsonPrimitive.int in 1..TENANT_CHANNELS }) { "Legacy channels above 20 require explicit migration" }
                atomicWrite(target, tree.toString())
            }
            TenantData(superPinVerifier = verifier(config.adminPassword)).also { persist(it) }
        }
        // Preserve existing device IDs, tokens, names and permissions. Never merge by nickname.
        val migrated = migrateDeviceMemberships(data)
        if (migrated != data) {
            val backup = root.resolve("tenants.pre-v2.4.4.json")
            if (!Files.exists(backup)) Files.copy(file, backup)
            persist(migrated)
        }
        // Revoke only unused legacy enrolment codes. Device/guest session tokens
        // are not invitation records and must remain valid.
        if (data.invites.isNotEmpty()) {
            val backup = root.resolve("tenants.pre-v2.4.2.json")
            if (!Files.exists(backup)) Files.copy(file, backup)
            mutate(data.copy(invites = emptyList()), "super", "", "legacy_invites_retired")
        }
        require(data.tenants.size in 1..MAX_TENANTS && data.tenants.count { it.id == FAMILY_TENANT } == 1)
        require(data.tenants.map { it.id }.distinct().size == data.tenants.size)
        require(data.tenants.all { it.id == FAMILY_TENANT || runCatching { UUID.fromString(it.id).toString() == it.id }.getOrDefault(false) })
    }

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun secret() = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private fun validPin(pin: String) = pin.length == 6 && pin.all { it in '0'..'9' }
    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
    private fun verifier(pin: String): String {
        require(validPin(pin))
        val salt = ByteArray(16).also(random::nextBytes)
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(derive(pin, salt))
    }
    private fun verify(pin: String, value: String): Boolean {
        if (!validPin(pin) || value.isEmpty()) return false
        val (salt, expected) = value.split(':', limit = 2)
        return MessageDigest.isEqual(derive(pin, Base64.getDecoder().decode(salt)), Base64.getDecoder().decode(expected))
    }
    private fun atomicWrite(path: Path, value: String) {
        val tmp = Files.createTempFile(root, ".tenant-", ".tmp")
        try {
            Files.writeString(tmp, value)
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }
    /** Existing user memberships are authoritative. Only devices with no account
     * from pre-user installations can supply their initial permissions. */
    private fun migrateDeviceMemberships(next: TenantData): TenantData {
        val users = next.users.associateBy { it.id }.toMutableMap()
        require(users.size == next.users.size) { "Duplicate user identities" }
        val devices = next.devices.map { d ->
            val owner = d.userId ?: d.id
            if (d.userId == null && owner !in users) {
                users[owner] = UserRecord(owner, d.name, d.memberships, legacy = true)
            }
            val u = requireNotNull(users[owner]) { "Device has no valid user identity" }
            require(d.memberships.isEmpty() || d.memberships.toSet() == u.memberships.toSet()) {
                "Conflicting device and user permissions; explicit migration required"
            }
            d.copy(userId = owner, name = u.name, memberships = emptyList())
        }
        return next.copy(users = users.values.toList(), devices = devices)
    }
    private fun persist(next: TenantData) {
        val users = next.users.associateBy { it.id }
        require(next.devices.all { it.userId != null && it.userId in users && it.memberships.isEmpty() }) { "Invalid device identity or duplicate permissions" }
        atomicWrite(file, json.encodeToString(TenantData.serializer(), next))
        data = next
    }
    private fun userFor(device: DeviceRecord): UserRecord =
        data.users.firstOrNull { it.id == device.userId } ?: throw TenantDenied()
    private fun permissions(device: DeviceRecord): List<Membership> = userFor(device).memberships
    private fun devicesFor(user: UserRecord) = data.devices.filter { it.userId == user.id }
    private fun info(user: UserRecord, current: String? = null) =
        UserInfo(user, devicesFor(user).map { UserDeviceInfo(it.id, it.description, it.id == current) })
    private fun updateUser(next: UserRecord): TenantData {
        return data.copy(users = data.users.map { if (it.id == next.id) next else it },
            devices = data.devices.map { if (it.userId == next.id) it.copy(name = next.name) else it })
    }
    private fun changeMemberships(device: DeviceRecord, memberships: List<Membership>): TenantData =
        updateUser(userFor(device).copy(memberships = memberships))
    private fun enrollLegacyIdentity(device: DeviceRecord, memberships: List<Membership>): TenantData =
        data.copy(users = data.users + UserRecord(device.id, device.name, memberships, legacy = true),
            devices = data.devices + device.copy(userId = device.id))
    private fun mutate(next: TenantData, actor: String, tenant: String, action: String) =
        persist(next.copy(audit = (next.audit + AuditEntry(clock(), actor, tenant, action)).takeLast(2000)))
    private fun actor(token: String): String {
        if (token.length !in 32..128) throw TenantDenied()
        val h = hash(token)
        if (secretEquals(h, superHash)) return "super"
        val d = data.devices.firstOrNull { secretEquals(it.tokenHash, h) } ?: throw TenantDenied()
        if (userFor(d).suspended) throw TenantDenied()
        return d.id
    }
    private fun tenant(id: String) = data.tenants.firstOrNull { it.id == id } ?: throw TenantDenied()
    private fun membership(actor: String, id: String): Membership {
        val t = tenant(id)
        if (t.suspended) throw TenantDenied()
        if (actor == "super") return Membership(id, TenantRole.ADMIN, true, true)
        val d = data.devices.firstOrNull { it.id == actor } ?: throw TenantDenied()
        if (userFor(d).suspended) throw TenantDenied()
        return permissions(d).firstOrNull { it.tenantId == id } ?: throw TenantDenied()
    }
    private fun elevation(token: String, session: String): String {
        val id = actor(token)
        if (session.length != 43) throw TenantDenied()
        val e = elevated[hash(session)] ?: webElevated[hash(session)] ?: throw TenantDenied()
        if (e.actor != id || e.expiry <= clock()) throw TenantDenied()
        return id
    }
    private fun admin(token: String, session: String, id: String): String {
        val a = elevation(token, session)
        if (a != "super" && data.devices.any { it.id == a && (it.browser || it.description?.platform == "Web") }) throw TenantDenied()
        if (membership(a, id).role != TenantRole.ADMIN) throw TenantDenied()
        return a
    }
    private fun superAdmin(token: String, session: String): String {
        val a = elevation(token, session)
        if (a != "super") throw TenantDenied()
        return a
    }
    private fun space(id: String): Space = spaces.getOrPut(id) {
        tenant(id)
        lateinit var directory: ChannelDirectory
        val r = ChannelRegistry { channel, sender, codec, peers ->
            archive?.begin(id, data.tenants.firstOrNull { it.id == id }?.name.orEmpty(), channel, directory.archiveName(channel), sender, codec, peers)
        }
        directory = ChannelDirectory(config.copy(maxChannel = TENANT_CHANNELS, adminPassword = "", channelFile = root.resolve("$id-channels.json").toString()), r)
        Space(r, directory)
    }

    suspend fun list(token: String): List<TenantAccess> = lock.withLock {
        val a = actor(token)
        data.tenants.filter { !it.suspended }.mapNotNull { t ->
            if (a == "super") TenantAccess(t, TenantRole.ADMIN, true, true)
            else permissions(data.devices.first { it.id == a }).firstOrNull { it.tenantId == t.id }?.let { TenantAccess(t, it.role, t.id != FAMILY_TENANT && (it.role == TenantRole.ADMIN || (t.memberInvites && it.mayInvite)), it.mayMultiRx) }
        }
    }
    private fun canAdminister(device: DeviceRecord): Boolean = permissions(device).any { m ->
        val t = data.tenants.firstOrNull { it.id == m.tenantId }
        t != null && !t.suspended && (m.role == TenantRole.ADMIN ||
            (t.id != FAMILY_TENANT && t.memberInvites && m.mayInvite))
    }
    suspend fun pinStatus(token: String): Boolean = lock.withLock {
        val a = actor(token)
        if (a == "super") return@withLock true
        val d = data.devices.first { it.id == a }
        if (d.browser || d.description?.platform == "Web" || !canAdminister(d)) throw TenantDenied()
        d.pinVerifier.isNotEmpty()
    }
    suspend fun enrollPin(token: String, pin: String) = lock.withLock {
        val a = actor(token)
        if (a == "super") throw TenantDenied()
        val d = data.devices.first { it.id == a }
        if (d.browser || d.description?.platform == "Web" || !canAdminister(d)) throw TenantDenied()
        if (d.pinVerifier.isNotEmpty()) throw TenantConflict()
        val next = d.copy(pinVerifier = verifier(pin))
        mutate(data.copy(devices = data.devices.map { if (it.id == a) next else it }), a, permissions(d).first().tenantId, "admin_pin_enroll")
    }
    // Web login reuses the persisted super-admin verifier but not the radio admin elevation.
    suspend fun verifyArchiveLogin(token: String?, trusted: Boolean, pin: String): Boolean = lock.withLock {
        if (!trusted && (token == null || token.length !in 64..128 || !secretEquals(hash(token), superHash))) return@withLock false
        val now = clock()
        val prior = attempts["archive-super"]?.takeIf { now - it.second < 60_000 }
        if ((prior?.first ?: 0) >= 5) return@withLock false
        if (!verify(pin, data.superPinVerifier)) {
            attempts["archive-super"] = ((prior?.first ?: 0) + 1) to (prior?.second ?: now)
            return@withLock false
        }
        attempts.remove("archive-super")
        true
    }
    suspend fun elevate(token: String, pin: String): AdminSession = lock.withLock {
        val a = actor(token)
        if (a != "super" && data.devices.any { it.id == a && (it.browser || it.description?.platform == "Web") }) throw TenantDenied()
        val now = clock()
        val prior = attempts[a]?.takeIf { now - it.second < 60_000 }
        if ((prior?.first ?: 0) >= 5) throw TenantDenied()
        val verifier = if (a == "super") data.superPinVerifier else data.devices.first { it.id == a }.pinVerifier
        if (!verify(pin, verifier)) {
            attempts[a] = ((prior?.first ?: 0) + 1) to (prior?.second ?: now)
            throw TenantDenied()
        }
        attempts.remove(a)
        elevated.entries.removeIf { it.value.expiry <= now || it.value.actor == a }
        val s = secret()
        elevated[hash(s)] = Elevated(a, now + ADMIN_MS)
        AdminSession(s, now + ADMIN_MS)
    }
    suspend fun endElevation(token: String, session: String) = lock.withLock {
        elevation(token, session)
        elevated.remove(hash(session))
        Unit
    }
    // Internal only: callers must already hold a verified Super Admin browser session.
    internal suspend fun webTenants():List<TenantInfo> = lock.withLock { data.tenants }
    /** Only the web routes may call this, after verifying the Super Admin browser session.
     * Each operation receives an internal, short-lived elevation without invalidating
     * independent radio admin sessions. Never serialize or log these credentials.
     */
    internal suspend fun <T> withWebAdmin(block:suspend (String,String)->T):T {
        val session=lock.withLock {
            val now=clock()
            webElevated.entries.removeIf { it.value.expiry<=now }
            val value=secret()
            webElevated[hash(value)]=Elevated("super",now+60_000L)
            value
        }
        try { return block(config.superAdminToken,session) }
        finally { withContext(NonCancellable) { lock.withLock { webElevated.remove(hash(session)) } } }
    }
    suspend fun all(token: String, session: String): List<TenantInfo> = lock.withLock { superAdmin(token, session); data.tenants }
    suspend fun create(token: String, session: String, name: String): TenantInfo = lock.withLock {
        val a = superAdmin(token, session)
        if (data.tenants.size >= MAX_TENANTS) throw TenantConflict()
        require(name.trim().length in 1..64)
        val t = TenantInfo(UUID.randomUUID().toString(), name.trim())
        // Write the complete channel directory before publishing the new tenant.
        // Existing tenant directories, including migrated Family directories, are untouched.
        val channelPath = root.resolve("${t.id}-channels.json")
        atomicWrite(channelPath, initialTenantChannels())
        try {
            mutate(data.copy(tenants = data.tenants + t), a, t.id, "tenant_create")
        } catch (e: Exception) {
            Files.deleteIfExists(channelPath)
            throw e
        }
        t
    }
    suspend fun configure(token: String, session: String, id: String, name: String, maxDevices: Int, memberInvites: Boolean, suspended: Boolean): TenantInfo = lock.withLock {
        val a = superAdmin(token, session)
        val t = tenant(id)
        require(name.trim().length in 1..64 && maxDevices in 1..1000)
        require(id != FAMILY_TENANT || (!memberInvites && !suspended))
        require(data.devices.count { d -> permissions(d).any { it.tenantId == id } } <= maxDevices)
        val next = t.copy(name = name.trim(), maxDevices = maxDevices, memberInvites = memberInvites, suspended = suspended)
        mutate(data.copy(tenants = data.tenants.map { if (it.id == id) next else it }), a, id, "tenant_configure")
        if (suspended) revokeLive(id, null)
        // Turning delegation off also invalidates outstanding delegated invitations.
        if (!memberInvites && data.invites.any { it.tenantId == id && it.mayInvite }) {
            persist(data.copy(invites = data.invites.filterNot { it.tenantId == id && it.mayInvite }))
        }
        next
    }
    suspend fun rename(token: String, session: String, id: String, name: String): TenantInfo = lock.withLock {
        val a = admin(token, session, id)
        require(name.trim().length in 1..64)
        val next = tenant(id).copy(name = name.trim())
        mutate(data.copy(tenants = data.tenants.map { if (it.id == id) next else it }), a, id, "tenant_rename")
        next
    }
    suspend fun delete(token: String, session: String, id: String) = lock.withLock {
        val a = superAdmin(token, session)
        tenant(id)
        require(id != FAMILY_TENANT)
        mutate(data.copy(tenants = data.tenants.filterNot { it.id == id },
            
            users = data.users.map { it.copy(memberships = it.memberships.filterNot { m -> m.tenantId == id }) },
            userInvites = data.userInvites.filterNot { it.issuerTenantId == id },
            invites = data.invites.filterNot { it.tenantId == id }, guests = data.guests.filterNot { it.tenantId == id }), a, id, "tenant_delete")
        revokeLive(id, null)
        spaces.remove(id)
        attempts.keys.retainAll(data.devices.map { it.id }.toSet() + "super")
        elevated.entries.removeIf { it.value.actor != "super" && data.devices.none { d -> d.id == it.value.actor } }
        Unit
    }
    suspend fun issue(token: String, session: String, id: String, role: TenantRole, mayInvite: Boolean): IssuedInvite = lock.withLock {
        val a = elevation(token, session)
        val m = membership(a, id)
        val t = tenant(id)
        if (a != "super" && (id == FAMILY_TENANT || role != TenantRole.MEMBER ||
            (m.role != TenantRole.ADMIN && !(t.memberInvites && m.mayInvite)) ||
            (mayInvite && (m.role != TenantRole.ADMIN || !t.memberInvites)))) throw TenantDenied()
        require(id != FAMILY_TENANT || !mayInvite)
        require(!mayInvite || t.memberInvites)
        val now = clock()
        val valid = data.invites.filter { it.expiresAt > now }
        if (valid.count { it.tenantId == id } >= 100) throw TenantConflict()
        val code = secret()
        val i = InviteRecord(UUID.randomUUID().toString(), id, hash(code), now + INVITE_MS, role, mayInvite, a)
        mutate(data.copy(invites = valid + i), a, id, "invite_create")
        IssuedInvite(i.id, code, i.expiresAt)
    }
    suspend fun invites(token: String, session: String, id: String): List<InviteInfo> = lock.withLock {
        admin(token, session, id)
        data.userInvites.filter { it.issuerTenantId == id && it.expiresAt > clock() }.map { inviteInfo(it) }
    }
    suspend fun cancelInvite(token: String, session: String, id: String, inviteId: String) = lock.withLock {
        val a = admin(token, session, id)
        if (data.userInvites.none { it.issuerTenantId == id && it.id == inviteId }) throw TenantDenied()
        mutate(data.copy(userInvites = data.userInvites.filterNot { it.id == inviteId }), a, id, "user_invite_revoke")
    }
    private fun inviteInfo(i: UserActivationInvite) = InviteInfo(i.id, i.expiresAt, i.userId, data.users.firstOrNull { it.id == i.userId }?.name)
    suspend fun allUserInvites(token: String, session: String): List<InviteInfo> = lock.withLock {
        superAdmin(token, session)
        data.userInvites.filter { it.expiresAt > clock() }.map { inviteInfo(it) }
    }
    suspend fun cancelUserInvite(token: String, session: String, inviteId: String) = lock.withLock {
        val a = superAdmin(token, session)
        if (data.userInvites.none { it.id == inviteId }) throw TenantDenied()
        mutate(data.copy(userInvites = data.userInvites.filterNot { it.id == inviteId }), a, "", "user_invite_revoke")
    }
    suspend fun activate(code: String, name: String, pin: String, existingToken: String?): ActivatedDevice = lock.withLock {
        require(code.length == 43 && name.trim().length in 1..32)
        val codeHash = hash(code)
        val i = data.invites.firstOrNull { it.expiresAt > clock() && secretEquals(it.hash, codeHash) } ?: throw TenantDenied()
        val t = tenant(i.tenantId)
        if (t.suspended) throw TenantDenied()
        if (i.issuedBy != "super") {
            val issuer = membership(i.issuedBy, t.id)
            if (t.id == FAMILY_TENANT || i.role != TenantRole.MEMBER ||
                (issuer.role != TenantRole.ADMIN && !(t.memberInvites && issuer.mayInvite)) ||
                (i.mayInvite && (issuer.role != TenantRole.ADMIN || !t.memberInvites))) throw TenantDenied()
        }
        val existing = existingToken?.let { a -> val id = actor(a); if (id == "super") throw TenantDenied(); data.devices.first { it.id == id } }
        if (existing?.let { permissions(it) }?.any { it.tenantId == t.id } == true) throw TenantConflict()
        if (data.devices.count { d -> permissions(d).any { it.tenantId == t.id } } >= t.maxDevices) throw TenantConflict()
        val issued = existingToken ?: secret()
        if (existing == null && data.users.any { !it.legacy && it.name.equals(name.trim(), ignoreCase = true) && it.memberships.any { m -> m.tenantId == t.id } }) throw TenantConflict()
        val d = existing ?: DeviceRecord(UUID.randomUUID().toString(), name.trim(), hash(issued), if (pin.isEmpty()) "" else verifier(pin), emptyList())
        val memberships = (existing?.let { permissions(it) } ?: emptyList()) + Membership(t.id, i.role, i.mayInvite)
        val count = if (existing == null) 1 else devicesFor(userFor(existing)).size
        if (data.devices.count { row -> permissions(row).any { it.tenantId == t.id } } + count > t.maxDevices) throw TenantConflict()
        val updated = if (existing == null) enrollLegacyIdentity(d, memberships)
            else changeMemberships(existing, memberships)
        mutate(updated.copy(invites = data.invites.filterNot { it.id == i.id }), d.id, t.id, "invite_activate")
        ActivatedDevice(d.id, issued)
    }
    /** New account operations use the same lock and durable snapshot as legacy admission. */
    private fun checkedUserName(name: String): String {
        val clean = name.trim()
        require(clean.length in 1..32 && clean.none { it.isISOControl() })
        return clean
    }
    private fun validateMemberships(rows: List<Membership>) {
        require(rows.size <= MAX_TENANTS && rows.map { it.tenantId }.distinct().size == rows.size)
        for (m in rows) {
            val t = tenant(m.tenantId)
            require(!m.mayInvite || (t.id != FAMILY_TENANT && t.memberInvites))
        }
    }
    private fun checkUserNameUnique(name: String, memberships: List<Membership>, except: String? = null) {
        val ids = memberships.map { it.tenantId }.toSet()
        if (data.users.any { it.id != except && it.name.equals(name, ignoreCase = true) &&
                it.memberships.any { m -> m.tenantId in ids } }) throw TenantConflict()
        if (data.guests.any { it.tenantId in ids && it.name.equals(name, ignoreCase = true) && it.active(clock()) }) throw TenantConflict()
    }
    private fun newUserInvite(user: UserRecord, issuer: String?, tenantId: String?): Pair<UserActivationInvite, IssuedInvite> {
        val now = clock()
        val active = data.userInvites.filter { it.expiresAt > now }
        if (active.size >= 500 || active.count { it.userId == user.id } >= 3) throw TenantConflict()
        val (code, digest) = activationCodes.issue(active.map { it.codeHash }.toSet() + data.guests.filter { it.active(now) }.mapNotNull { it.activationHash })
        val invite = UserActivationInvite(UUID.randomUUID().toString(), user.id, digest, now + ActivationCodes.VALIDITY_MS, issuer, tenantId)
        return invite to IssuedInvite(invite.id, code, invite.expiresAt)
    }
    private fun requireDeviceCapacity(user: UserRecord) {
        if (user.suspended) throw TenantDenied()
        if (user.maxDevices != null && devicesFor(user).size >= user.maxDevices) throw TenantConflict()
        for (m in user.memberships) {
            val t = tenant(m.tenantId)
            if (data.devices.count { d -> permissions(d).any { it.tenantId == t.id } } >= t.maxDevices) throw TenantConflict()
        }
    }
    suspend fun allUsers(token: String, session: String): List<UserInfo> = lock.withLock {
        superAdmin(token, session)
        data.users.map { info(it) }
    }
    suspend fun createUser(token: String, session: String, name: String, memberships: List<Membership>, maxDevices: Int?, selfPair: Boolean): IssuedUserInvite = lock.withLock {
        val a = superAdmin(token, session)
        require(maxDevices == null || maxDevices in 1..1000)
        require(memberships.isNotEmpty())
        validateMemberships(memberships)
        val clean = checkedUserName(name)
        checkUserNameUnique(clean, memberships)
        val u = UserRecord(UUID.randomUUID().toString(), clean, memberships, maxDevices, selfPair)
        val (record, issued) = newUserInvite(u, null, null)
        mutate(data.copy(users = data.users + u, userInvites = data.userInvites.filter { it.expiresAt > clock() } + record), a, "", "user_create")
        IssuedUserInvite(u.id, issued)
    }
    suspend fun inviteNamedUser(token: String, session: String, id: String, name: String, role: TenantRole = TenantRole.MEMBER, mayInvite: Boolean = false, mayMultiRx: Boolean = false): IssuedUserInvite = lock.withLock {
        val a = admin(token, session, id)
        if (a != "super" && (role != TenantRole.MEMBER || mayInvite || mayMultiRx)) throw TenantDenied()
        val clean = checkedUserName(name)
        val memberships = listOf(Membership(id, role, mayInvite, mayMultiRx))
        validateMemberships(memberships)
        checkUserNameUnique(clean, memberships)
        val u = UserRecord(UUID.randomUUID().toString(), clean, memberships)
        val (record, issued) = newUserInvite(u, a.takeUnless { it == "super" }, id)
        mutate(data.copy(users = data.users + u, userInvites = data.userInvites.filter { it.expiresAt > clock() } + record), a, id, "user_invite")
        IssuedUserInvite(u.id, issued)
    }
    /** Manage a single tenant membership without rewriting other memberships.
     * Only the super administrator may discover and add global users. */
    suspend fun addUserToTenant(token: String, session: String, id: String, userId: String, role: TenantRole, mayInvite: Boolean, mayMultiRx: Boolean): UserInfo = lock.withLock {
        val a = superAdmin(token, session)
        val t = tenant(id)
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        if (t.suspended || u.suspended) throw TenantDenied()
        if (u.memberships.any { it.tenantId == id }) throw TenantConflict()
        val m = Membership(id, role, mayInvite, mayMultiRx)
        validateMemberships(listOf(m))
        checkUserNameUnique(u.name, listOf(m), u.id)
        val radios = devicesFor(u)
        if (data.devices.count { d -> permissions(d).any { it.tenantId == id } } + radios.size > t.maxDevices) throw TenantConflict()
        val ids = radios.map { it.id }.toSet()
        val next = u.copy(memberships = u.memberships + m, legacy = false)
        val updated = updateUser(next)
        mutate(updated.copy(devices = updated.devices.map { if (it.id in ids) it.copy(userId = u.id) else it },
            userInvites = data.userInvites.filterNot { it.userId == u.id && it.issuerTenantId != null }), a, id, "user_membership_add")
        info(next)
    }
    suspend fun tenantUsers(token: String, session: String, id: String): List<UserInfo> = lock.withLock {
        admin(token, session, id)
        data.users.filter { u -> u.memberships.any { it.tenantId == id } }.map { u ->
            // Tenant administrators must not learn a member's other tenants.
            info(u.copy(memberships = u.memberships.filter { it.tenantId == id }))
        }
    }
    suspend fun configureTenantUser(token: String, session: String, id: String, userId: String,
        role: TenantRole, mayInvite: Boolean, mayMultiRx: Boolean): UserInfo = lock.withLock {
        val a = superAdmin(token, session)
        val t = tenant(id)
        if (t.suspended) throw TenantDenied()
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        val before = u.memberships.firstOrNull { it.tenantId == id } ?: throw TenantDenied()
        val after = Membership(id, role, mayInvite, mayMultiRx)
        validateMemberships(listOf(after))
        val ids = devicesFor(u).map { it.id }.toSet()
        val next = u.copy(memberships = u.memberships.map { if (it.tenantId == id) after else it })
        if (before != after) {
            mutate(updateUser(next).copy(
                invites = data.invites.filterNot { it.tenantId == id && it.issuedBy in ids },
                userInvites = data.userInvites.filterNot { it.issuerTenantId == id && it.issuerDeviceId in ids }),
                a, id, "user_membership_configure")
            elevated.entries.removeIf { it.value.actor in ids }
            if (before.mayMultiRx && !after.mayMultiRx) for (radio in ids) revokeLive(id, radio, true)
        }
        info(next.copy(memberships = listOf(after)))
    }

    suspend fun removeUserFromTenant(token: String, session: String, id: String, userId: String) = lock.withLock {
        val a = admin(token, session, id)
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        removeMembershipLocked(a, id, u)
    }
    private suspend fun removeMembershipLocked(a: String, id: String, u: UserRecord) {
        val m = u.memberships.firstOrNull { it.tenantId == id } ?: throw TenantDenied()
        if (a != "super" && (m.role == TenantRole.ADMIN || id == FAMILY_TENANT)) throw TenantDenied()
        val ids = devicesFor(u).map { it.id }.toSet()
        val next = u.copy(memberships = u.memberships.filterNot { it.tenantId == id }, legacy = false)
        val updated = updateUser(next)
        mutate(updated.copy(devices = updated.devices.map { if (it.id in ids) it.copy(userId = u.id) else it },
            invites = data.invites.filterNot { it.tenantId == id && it.issuedBy in ids },
            userInvites = data.userInvites.filterNot { (it.issuerTenantId == id && it.issuerDeviceId in ids) || (it.userId == u.id && it.issuerTenantId == id) }), a, id, "user_membership_remove")
        elevated.entries.removeIf { it.value.actor in ids }
        for (radio in ids) revokeLive(id, radio)
    }
    suspend fun recoverUser(token: String, session: String, userId: String): IssuedInvite = lock.withLock {
        val a = superAdmin(token, session)
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        requireDeviceCapacity(u)
        val (record, issued) = newUserInvite(u, null, null)
        mutate(data.copy(userInvites = data.userInvites.filter { it.expiresAt > clock() } + record), a, "", "user_recover")
        issued
    }
    suspend fun myUser(token: String): UserInfo = lock.withLock {
        val a = actor(token)
        val d = data.devices.firstOrNull { it.id == a } ?: throw TenantDenied()
        info(userFor(d), a)
    }
    suspend fun pairDevice(token: String): IssuedInvite = lock.withLock {
        val a = actor(token)
        val d = data.devices.firstOrNull { it.id == a } ?: throw TenantDenied()
        val u = userFor(d)
        if (!u.selfPair) throw TenantDenied()
        requireDeviceCapacity(u)
        val (record, issued) = newUserInvite(u, a, null)
        mutate(data.copy(userInvites = data.userInvites.filter { it.expiresAt > clock() } + record), a, "", "device_pair_issue")
        issued
    }
    suspend fun activateUser(raw: String, origin: String, browser: Boolean = false): ActivatedDevice = lock.withLock {
        val now = clock()
        activationThrottle.check(origin, now)
        val code = ActivationCodes.normalize(raw)
        val digest = code?.let { activationCodes.digest(it) }
        val invite = digest?.let { h -> data.userInvites.firstOrNull { it.expiresAt > now && secretEquals(it.codeHash, h) } }
        if (invite == null) {
            activationThrottle.failure(origin, now)
            throw TenantDenied()
        }
        val u = data.users.firstOrNull { it.id == invite.userId } ?: throw TenantDenied()
        val issuer = invite.issuerDeviceId?.let { id -> data.devices.firstOrNull { it.id == id } ?: throw TenantDenied() }
        if (issuer != null) {
            if (userFor(issuer).suspended) throw TenantDenied()
            if (invite.issuerTenantId != null) {
                val m = membership(issuer.id, invite.issuerTenantId)
                if (m.role != TenantRole.ADMIN || u.memberships != listOf(Membership(invite.issuerTenantId))) throw TenantDenied()
            } else if (userFor(issuer).id != u.id || !u.selfPair) throw TenantDenied()
        }
        requireDeviceCapacity(u)
        val issued = secret()
        val d = DeviceRecord(UUID.randomUUID().toString(), u.name, hash(issued), "", description = if (browser) DeviceDescription("Web") else null, userId = u.id, browser = browser)
        // Explicit pairing/recovery is the only way to adopt a migrated legacy identity.
        val next = data.copy(users = data.users.map { if (it.id == u.id) it.copy(legacy = false) else it },
            devices = data.devices.map { if ((it.userId ?: it.id) == u.id) it.copy(userId = u.id) else it } + d,
            userInvites = data.userInvites.filterNot { it.id == invite.id })
        mutate(next, d.id, "", "device_activate")
        ActivatedDevice(d.id, issued)
    }
    suspend fun activateBrowser(raw: String, origin: String): BrowserActivation {
        // Code allocation is shared across both namespaces. Redemption still uses
        // the authority lock and rechecks the credential before consuming it.
        val isGuest = lock.withLock {
            activationThrottle.check(origin, clock())
            val digest = ActivationCodes.normalize(raw)?.let { activationCodes.digest(it) }
            digest != null && data.guests.any { it.active(clock()) && it.activationHash != null && secretEquals(it.activationHash, digest) }
        }
        return if (isGuest) {
            val guest = activateGuest(raw, origin)
            BrowserActivation("GUEST", guest.token)
        } else {
            val user = activateUser(raw, origin, browser = true)
            BrowserActivation("USER", user.token, user.deviceId)
        }
    }

    suspend fun configureUser(token: String, session: String, userId: String, name: String, memberships: List<Membership>, maxDevices: Int?, selfPair: Boolean, suspended: Boolean): UserInfo = lock.withLock {
        val a = superAdmin(token, session)
        require(maxDevices == null || maxDevices in 1..1000)
        validateMemberships(memberships)
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        val clean = checkedUserName(name)
        if (clean != u.name || memberships.map { it.tenantId }.toSet() != u.memberships.map { it.tenantId }.toSet()) {
            checkUserNameUnique(clean, memberships, u.id)
        }
        val radios = devicesFor(u)
        for (m in memberships.filter { row -> u.memberships.none { it.tenantId == row.tenantId } }) {
            val t = tenant(m.tenantId)
            if (data.devices.count { d -> permissions(d).any { it.tenantId == t.id } } + radios.size > t.maxDevices) throw TenantConflict()
        }
        val next = u.copy(name = clean, memberships = memberships, maxDevices = maxDevices, selfPair = selfPair, suspended = suspended, legacy = false)
        val ids = radios.map { it.id }.toSet()
        val updated = updateUser(next)
        mutate(updated.copy(devices = updated.devices.map { if (it.id in ids) it.copy(userId = u.id) else it },
            userInvites = data.userInvites.filterNot { it.userId == u.id || it.issuerDeviceId in ids },
            invites = data.invites.filterNot { it.issuedBy in ids }), a, "", "user_configure")
        elevated.entries.removeIf { it.value.actor in ids }
        for (radio in radios) for (m in u.memberships) {
            val after = memberships.firstOrNull { it.tenantId == m.tenantId }
            if (suspended || clean != u.name || after == null) revokeLive(m.tenantId, radio.id)
            else if (m.mayMultiRx && !after.mayMultiRx) revokeLive(m.tenantId, radio.id, true)
        }
        info(next)
    }
    /** Explicit administrative merge. No guessing by nickname, no union of permissions.
     * Configure both accounts with identical memberships before merging; credentials and
     * historical delivery candidate IDs are deliberately unchanged.
     */
    suspend fun mergeUsers(token: String, session: String, sourceId: String, targetId: String): UserInfo = lock.withLock {
        val a = superAdmin(token, session)
        require(sourceId != targetId)
        val source = data.users.firstOrNull { it.id == sourceId } ?: throw TenantDenied()
        val target = data.users.firstOrNull { it.id == targetId } ?: throw TenantDenied()
        if (source.suspended || target.suspended || source.memberships.toSet() != target.memberships.toSet()) throw TenantConflict()
        val sourceRadios = devicesFor(source)
        val targetRadios = devicesFor(target)
        val radios = sourceRadios + targetRadios
        if (target.maxDevices != null && radios.size > target.maxDevices) throw TenantConflict()
        val tenantIds = target.memberships.map { it.tenantId }.toSet()
        if (data.users.any { it.id != sourceId && it.id != targetId && it.name.equals(target.name, ignoreCase = true) &&
                it.memberships.any { m -> m.tenantId in tenantIds } }) throw TenantConflict()
        if (data.guests.any { it.active(clock()) && it.tenantId in tenantIds && it.name.equals(target.name, ignoreCase = true) }) throw TenantConflict()
        val ids = radios.map { it.id }.toSet()
        val previousMemberships = radios.associate { it.id to permissions(it) }
        val next = target.copy(legacy = false)
        mutate(data.copy(
            users = data.users.filterNot { it.id == sourceId }.map { if (it.id == targetId) next else it },
            devices = data.devices.map { if (it.id in ids) it.copy(userId = targetId, name = target.name) else it },
            userInvites = data.userInvites.filterNot { it.userId == sourceId || it.userId == targetId || it.issuerDeviceId in ids },
            invites = data.invites.filterNot { it.issuedBy in ids }
        ), a, "", "user_merge")
        elevated.entries.removeIf { it.value.actor in ids }
        for (radio in radios) for (m in previousMemberships.getValue(radio.id)) revokeLive(m.tenantId, radio.id)
        info(next)
    }

    /** Super administrator explicitly chooses the resulting memberships. This is
     * an intentional permission change, never an implicit union of privileges.
     * Existing radio credentials, IDs and historical delivery candidates survive.
     */
    suspend fun mergeConfiguredUsers(token: String, session: String, targetId: String, request: UserMergeRequest): UserInfo = lock.withLock {
        val a = superAdmin(token, session)
        require(request.sourceIds.isNotEmpty() && request.sourceIds.size <= 1000)
        require(targetId !in request.sourceIds && request.sourceIds.distinct().size == request.sourceIds.size)
        require(request.maxDevices == null || request.maxDevices in 1..1000)
        val clean = checkedUserName(request.name)
        validateMemberships(request.memberships)
        val accountIds = (request.sourceIds + targetId).toSet()
        val accounts = data.users.filter { it.id in accountIds }
        if (accounts.size != accountIds.size) throw UserMergeConflict("accounts_changed")
        val target = accounts.first { it.id == targetId }
        val radios = accounts.flatMap { devicesFor(it) }.distinctBy { it.id }
        val ids = radios.map { it.id }.toSet()
        if (request.maxDevices != null && radios.size > request.maxDevices) throw UserMergeConflict("device_limit")
        val tenantIds = request.memberships.map { it.tenantId }.toSet()
        if (data.users.any { it.id !in accountIds && it.name.equals(clean, ignoreCase = true) &&
                it.memberships.any { m -> m.tenantId in tenantIds } }) throw UserMergeConflict("name_conflict")
        if (data.guests.any { it.active(clock()) && it.tenantId in tenantIds && it.name.equals(clean, ignoreCase = true) })
            throw UserMergeConflict("name_conflict")
        for (m in request.memberships) {
            val t = tenant(m.tenantId)
            val outside = data.devices.count { it.id !in ids && permissions(it).any { row -> row.tenantId == t.id } }
            if (outside + radios.size > t.maxDevices) throw UserMergeConflict("tenant_capacity")
        }
        val previousMemberships = radios.associate { it.id to permissions(it) }
        val next = target.copy(name = clean, memberships = request.memberships, maxDevices = request.maxDevices,
            selfPair = request.selfPair, suspended = request.suspended, legacy = false)
        mutate(data.copy(
            users = data.users.filterNot { it.id in request.sourceIds }.map { if (it.id == targetId) next else it },
            devices = data.devices.map { if (it.id in ids) it.copy(userId = targetId, name = clean) else it },
            userInvites = data.userInvites.filterNot { it.userId in accountIds || it.issuerDeviceId in ids },
            invites = data.invites.filterNot { it.issuedBy in ids }
        ), a, "", "user_merge")
        elevated.entries.removeIf { it.value.actor in ids }
        for (radio in radios) for (m in previousMemberships.getValue(radio.id)) revokeLive(m.tenantId, radio.id)
        info(next)
    }

    suspend fun revokeUserDevice(token: String, session: String, userId: String, deviceId: String) = lock.withLock {
        val a = superAdmin(token, session)
        val u = data.users.firstOrNull { it.id == userId } ?: throw TenantDenied()
        revokeAccountDeviceLocked(a, u, deviceId)
    }

    /** Unlike the historical native member-revoke API, revoke only the selected
     * credential, globally. The tenant is a scope check, not a credential scope. */
    suspend fun revokeTenantDevice(token: String, session: String, id: String, deviceId: String) = lock.withLock {
        val a = superAdmin(token, session)
        tenant(id)
        val d = data.devices.firstOrNull { it.id == deviceId } ?: throw TenantDenied()
        val u = userFor(d)
        if (u.memberships.none { it.tenantId == id }) throw TenantDenied()
        revokeAccountDeviceLocked(a, u, deviceId)
    }

    suspend fun revokeOwnDevice(token: String, targetId: String) = lock.withLock {
        val a = actor(token)
        val d = data.devices.firstOrNull { it.id == a } ?: throw TenantDenied()
        val u = userFor(d)
        revokeAccountDeviceLocked(a, u, targetId)
    }

    private suspend fun revokeAccountDeviceLocked(a: String, u: UserRecord, targetId: String) {
        val target = devicesFor(u).firstOrNull { it.id == targetId } ?: throw TenantDenied()
        val ids = setOf(target.id)
        mutate(data.copy(users = data.users.map { if (it.id == u.id) it.copy(legacy = false) else it },
            devices = data.devices.filterNot { it.id == target.id }.map { if ((it.userId ?: it.id) == u.id) it.copy(userId = u.id) else it },
            userInvites = data.userInvites.filterNot { it.issuerDeviceId in ids || it.userId == u.id },
            invites = data.invites.filterNot { it.issuedBy in ids }), a, "", "device_revoke")
        elevated.entries.removeIf { it.value.actor == targetId }
        for (m in u.memberships) revokeLive(m.tenantId, targetId)
    }
    /** Direct enrollment of the administrator's own radio. Never use the bootstrap token as a radio token.
     * An existing device proves possession of its own credential; repeat membership requests are idempotent.
     */
    suspend fun enrollOwnRadio(token: String, session: String, id: String, name: String, existingToken: String?): ActivatedDevice = lock.withLock {
        val admin = superAdmin(token, session)
        require(name.trim().length in 1..32)
        val t = tenant(id)
        if (t.suspended) throw TenantDenied()
        val existing = existingToken?.let {
            val deviceId = actor(it)
            if (deviceId == "super") throw TenantDenied()
            data.devices.first { d -> d.id == deviceId }
        }
        if (existing != null && permissions(existing).any { it.tenantId == id }) {
            return@withLock ActivatedDevice(existing.id, checkNotNull(existingToken))
        }
        if (data.devices.count { d -> permissions(d).any { it.tenantId == id } } >= t.maxDevices) throw TenantConflict()
        val radioToken = existingToken ?: secret()
        if (existing == null && data.users.any { !it.legacy && it.name.equals(name.trim(), ignoreCase = true) && it.memberships.any { m -> m.tenantId == id } }) throw TenantConflict()
        val device = existing ?: DeviceRecord(UUID.randomUUID().toString(), name.trim(), hash(radioToken), "", emptyList())
        val memberships = (existing?.let { permissions(it) } ?: emptyList()) + Membership(id, TenantRole.MEMBER)
        val count = if (existing == null) 1 else devicesFor(userFor(existing)).size
        if (data.devices.count { row -> permissions(row).any { it.tenantId == id } } + count > t.maxDevices) throw TenantConflict()
        val updated = if (existing == null) enrollLegacyIdentity(device, memberships)
            else changeMemberships(existing, memberships)
        mutate(updated, admin, id, "super_enroll_own_radio")
        ActivatedDevice(device.id, radioToken)
    }
    /** Self-reported display metadata, not used as identity or authorization. */
    suspend fun describeDevice(token: String, description: DeviceDescription) = lock.withLock {
        val id = actor(token)
        if (id == "super") throw TenantDenied()
        require(description.platform in setOf("Android", "Linux", "Windows", "macOS", "iOS", "Desktop", "Web"))
        fun clean(value: String): String {
            require(value.length <= 96 && value.none { it.isISOControl() })
            return value.trim()
        }
        val next = description.copy(manufacturer = clean(description.manufacturer), model = clean(description.model))
        val current = data.devices.first { it.id == id }
        if (current.browser || current.description?.platform == "Web") {
            if (next.platform != "Web") throw TenantDenied()
        }
        if (current.description != next) {
            persist(data.copy(devices = data.devices.map { if (it.id == id) it.copy(description = next) else it }))
        }
    }
    suspend fun devices(token: String, session: String, id: String): List<DeviceInfo> = lock.withLock {
        admin(token, session, id)
        data.devices.mapNotNull { d -> permissions(d).firstOrNull { it.tenantId == id }?.let { DeviceInfo(d.id, d.name, it.role, it.mayInvite, it.mayMultiRx, d.description) } }
    }
    suspend fun setRole(token: String, session: String, id: String, device: String, role: TenantRole, mayInvite: Boolean) = lock.withLock {
        val a = superAdmin(token, session)
        val t = tenant(id)
        require(!mayInvite || (id != FAMILY_TENANT && t.memberInvites))
        val d = data.devices.firstOrNull { it.id == device && permissions(it).any { m -> m.tenantId == id } } ?: throw TenantDenied()
        val affected = devicesFor(userFor(d)).map { it.id }.toSet()
        mutate(changeMemberships(d, permissions(d).map { m -> if (m.tenantId == id) m.copy(role = role, mayInvite = mayInvite) else m }), a, id, "role_change")
        elevated.entries.removeIf { it.value.actor in affected }
    }
    suspend fun setMemberInvite(token: String, session: String, id: String, device: String, allowed: Boolean) = lock.withLock {
        val a = admin(token, session, id)
        val t = tenant(id)
        require(id != FAMILY_TENANT && (!allowed || t.memberInvites))
        val d = data.devices.firstOrNull { it.id == device } ?: throw TenantDenied()
        val m = permissions(d).firstOrNull { it.tenantId == id } ?: throw TenantDenied()
        if (m.role != TenantRole.MEMBER) throw TenantDenied()
        val affected = devicesFor(userFor(d)).map { it.id }.toSet()
        mutate(changeMemberships(d, permissions(d).map { row -> if (row.tenantId == id) row.copy(mayInvite = allowed) else row }).copy(
            invites = if (allowed) data.invites else data.invites.filterNot { it.tenantId == id && it.issuedBy in affected }), a, id, "member_invite_permission")
        elevated.entries.removeIf { it.value.actor in affected }
    }
    suspend fun setMultiRx(token: String, session: String, id: String, device: String, allowed: Boolean) = lock.withLock {
        val a = admin(token, session, id)
        val d = data.devices.firstOrNull { it.id == device } ?: throw TenantDenied()
        val m = permissions(d).firstOrNull { it.tenantId == id } ?: throw TenantDenied()
        if (a != "super" && m.role == TenantRole.ADMIN) throw TenantDenied()
        val affected = devicesFor(userFor(d)).map { it.id }
        mutate(changeMemberships(d, permissions(d).map { row -> if (row.tenantId == id) row.copy(mayMultiRx = allowed) else row }), a, id, "member_multirx_permission")
        if (!allowed) for (radio in affected) revokeLive(id, radio, true)
    }
    suspend fun disconnect(token: String, session: String, id: String, device: String) = lock.withLock {
        val a = admin(token, session, id)
        val m = data.devices.firstOrNull { it.id == device }?.let { permissions(it) }?.firstOrNull { it.tenantId == id } ?: throw TenantDenied()
        if (a != "super" && m.role == TenantRole.ADMIN) throw TenantDenied()
        mutate(data, a, id, "member_disconnect")
        revokeLive(id, device)
    }
    suspend fun revoke(token: String, session: String, id: String, device: String) = lock.withLock {
        val a = admin(token, session, id)
        val d = data.devices.firstOrNull { it.id == device } ?: throw TenantDenied()
        removeMembershipLocked(a, id, userFor(d))
    }

    private suspend fun revokeLive(id: String, device: String?, receiveOnly: Boolean = false) = withContext(NonCancellable) {
        // Withdraw even recently disconnected subscriptions on revocation/admin disconnect.
        val affected = if(device!=null) listOf(device) else data.devices.map { it.id }
        notePresence { storage -> for(d in affected) storage.presenceWithdraw(id,d,clock(),receiveOnly) }
        for (l in live.values.filter { it.tenant == id && (device == null || it.device == device) && (!receiveOnly || it.session.receiveOnly) }) {
            spaces[id]?.registry?.leaveChannel(l.channel, l.session.id)
            l.session.revoke()
            live.remove(l.session.id)
            notePresence { it.presenceLeave(l.session.id,clock(),withdrawn=true) }
        }
    }
    suspend fun audit(token: String, session: String, id: String): List<AuditEntry> = lock.withLock {
        admin(token, session, id)
        data.audit.filter { it.tenantId == id }
    }
    /** Execute a bounded delivery transaction under the same authority lock as revocation.
     * Only radio credentials are accepted. No network I/O in the callback.
     */
    suspend fun <T> deliveryAuthorized(token: String, id: String, block: suspend (String, List<RadioDevice>) -> T): T = lock.withLock {
        val a = actor(token)
        if (a == "super") throw TenantDenied()
        membership(a, id)
        val devices = radioDevicesLocked(id) + data.guests.filter { g ->
            g.tenantId == id && a in g.targetDeviceIds && directGuestValid(g)
        }.map { RadioDevice(it.id, it.name, DeviceClass.DESKTOP, clock(), false, accountId = it.id, legacyIdentity = false) }
        block(a, devices)
    }

    private fun radioDevicesLocked(id: String): List<RadioDevice> =
        data.devices.filter { d -> !userFor(d).suspended && permissions(d).any { it.tenantId == id } }.map { d ->
            val kind = when (d.description?.platform) {
                "Android", "iOS" -> DeviceClass.MOBILE
                "Linux", "Windows", "macOS", "Desktop", "Web" -> DeviceClass.DESKTOP
                else -> null
            }
            RadioDevice(d.id, d.name, kind, clock(), live.values.any { it.device == d.id && it.tenant == id }, accountId = userFor(d).id, legacyIdentity = userFor(d).legacy)
        }
    /** Called only inside deliveryAuthorized, which already owns the tenant mutex. */
    internal suspend fun deliveryEpochLocked(id: String, channel: Int): Long? = space(id).directory.deliveryEpoch(channel)
    internal fun deliveryArchiveLocked(message:com.github.devapro.pttdroid.server.delivery.DeliveryMessage):com.github.devapro.pttdroid.server.archive.ArchiveRecord? {
        val service=archive ?: return null
        val direct=message.kind==com.github.devapro.pttdroid.server.delivery.DestinationKind.DIRECT
        if(direct && !service.directEnabled) return null
        val channel=if(direct) 0 else message.destination.toInt()
        return com.github.devapro.pttdroid.server.archive.ArchiveRecord(message.id,message.createdAt,tenantId=message.tenantId,tenantName=tenant(message.tenantId).name,
            channelId=channel,channelName=if(direct) "" else space(message.tenantId).directory.archiveName(channel),deviceId=message.senderId,senderName=message.senderName.orEmpty(),codec="pcm16le",kind=message.kind.name,recipient=if(direct) message.destination else null)
    }

    suspend fun issueGuest(token: String, session: String, id: String, name: String, kind: GuestDestination, destination: String, hours: Long, shortCode: Boolean = false): IssuedGuestInvite = lock.withLock {
        val a = admin(token, session, id)
        require(name.trim().length in 1..32 && name.none { it.isISOControl() })
        val target = destination.trim()
        when (kind) {
            GuestDestination.CHANNEL -> {
                val channel = target.toIntOrNull()
                require(channel != null && target == channel.toString() && channel in 1..TENANT_CHANNELS)
                require(space(id).directory.catalog().channels.any { it.id == channel && it.enabled })
            }
            GuestDestination.DIRECT -> {
                require(delivery != null)
                require(target.length in 1..32 && target.none { it.isISOControl() })
                require(data.devices.none { it.name.trim().equals(name.trim(), ignoreCase = true) && permissions(it).any { m -> m.tenantId == id } })
                require(data.guests.none { it.tenantId == id && it.active(clock()) && it.name.equals(name.trim(), ignoreCase = true) })
                require(radioDevicesLocked(id).any { it.nickname.trim().equals(target, ignoreCase = true) && it.deviceClass != null })
            }
        }
        val now = clock()
        val active = data.guests.filter { it.active(now) }
        if (active.count { it.tenantId == id } >= 100) throw TenantConflict()
        val expiry = GuestDuration.expiry(now, hours)
        val short = if (shortCode) activationCodes.issue(data.userInvites.filter { it.expiresAt > now }.map { it.codeHash }.toSet() + active.mapNotNull { it.activationHash }) else null
        val raw = short?.first ?: secret()
        val targets = if (kind == GuestDestination.DIRECT) data.devices.filter { it.name.trim().equals(target, ignoreCase = true) && permissions(it).any { m -> m.tenantId == id } }.map { it.id }.toSet() else emptySet()
        val guest = GuestInvite(UUID.randomUUID().toString(), id, name.trim(), kind, target, if (shortCode) now + ActivationCodes.VALIDITY_MS else expiry,
            if (shortCode) "" else hash(raw), targets, if (kind == GuestDestination.CHANNEL) space(id).directory.deliveryEpoch(target.toInt()) else null,
            short?.second, hours.takeIf { shortCode }, a.takeUnless { it == "super" })
        mutate(data.copy(guests = active + guest), a, id, "guest_create")
        IssuedGuestInvite(guest.info(), raw)
    }

    suspend fun activateGuest(raw: String, origin: String): IssuedGuestInvite = lock.withLock {
        val now = clock()
        activationThrottle.check(origin, now)
        val digest = ActivationCodes.normalize(raw)?.let { activationCodes.digest(it) }
        val g = digest?.let { h -> data.guests.firstOrNull { it.active(now) && it.activationHash != null && secretEquals(it.activationHash, h) } }
        if (g == null) {
            activationThrottle.failure(origin, now)
            throw TenantDenied()
        }
        if (tenant(g.tenantId).suspended) throw TenantDenied()
        g.issuerDeviceId?.let { if (membership(it, g.tenantId).role != TenantRole.ADMIN) throw TenantDenied() }
        val credential = secret()
        val next = g.copy(expiresAt = GuestDuration.expiry(now, checkNotNull(g.durationHours)),
            tokenHash = hash(credential), activationHash = null)
        if (g.kind == GuestDestination.CHANNEL) {
            val channel = g.destination.toInt()
            if (space(g.tenantId).directory.catalog().channels.none { it.id == channel && it.enabled } ||
                space(g.tenantId).directory.deliveryEpoch(channel) != g.channelEpoch) throw TenantDenied()
        } else if (!directGuestValid(next)) throw TenantDenied()
        mutate(data.copy(guests = data.guests.map { if (it.id == g.id) next else it }), g.id, g.tenantId, "guest_activate")
        IssuedGuestInvite(next.info(), credential)
    }

    suspend fun guests(token: String, session: String, id: String): List<GuestInviteInfo> = lock.withLock {
        admin(token, session, id)
        data.guests.filter { it.tenantId == id && it.active(clock()) }.map { it.info() }
    }

    suspend fun revokeGuest(token: String, session: String, id: String, guestId: String) = lock.withLock {
        val a = admin(token, session, id)
        if (data.guests.none { it.tenantId == id && it.id == guestId }) throw TenantDenied()
        mutate(data.copy(guests = data.guests.filterNot { it.tenantId == id && it.id == guestId }), a, id, "guest_revoke")
        revokeLive(id, guestId)
    }

    private fun guestLocked(raw: String): GuestInvite {
        if (raw.length != 43) throw TenantDenied()
        val h = hash(raw)
        val g = data.guests.firstOrNull { !it.pending && it.active(clock()) && secretEquals(it.tokenHash, h) } ?: throw TenantDenied()
        if (tenant(g.tenantId).suspended) throw TenantDenied()
        return g
    }

    suspend fun admitGuest(raw: String, id: String, channel: Int, pin: String?, session: PttSession, joined: (PttChannel?) -> Unit): String? = lock.withLock {
        val g = try { guestLocked(raw) } catch (_: TenantDenied) { return@withLock "unauthorized" }
        if (g.tenantId != id || g.kind != GuestDestination.CHANNEL || g.destination != channel.toString() ||
            session.name != g.name || session.receiveOnly || session.reliableGroupRequested ||
            live.values.any { it.device == g.id }) return@withLock "unauthorized"
        val s = space(id)
        session.archiveDeviceId = g.id
        s.directory.admitGuest(channel, g.channelEpoch) {
            val p = s.registry.tryJoinChannel(channel, session, config.maxSessionsPerChannel)
            if (p != null) live[session.id] = Live(id, g.id, channel, session)
            joined(p)
        }
    }

    internal suspend fun guestScope(raw: String): GuestInvite = lock.withLock { guestLocked(raw) }

    internal suspend fun guestStatus(raw: String): Pair<GuestInviteInfo, Boolean> = lock.withLock {
        val g = guestLocked(raw)
        val requiresPin = if (g.kind == GuestDestination.CHANNEL) {
            val channel = space(g.tenantId).directory.catalog().channels.firstOrNull { it.id.toString() == g.destination && it.enabled } ?: throw TenantDenied()
            if (space(g.tenantId).directory.deliveryEpoch(channel.id) != g.channelEpoch) throw TenantDenied()
            false
        } else { if (!directGuestValid(g)) throw TenantDenied(); false }
        g.info() to requiresPin
    }

    private fun directGuestValid(g: GuestInvite): Boolean =
        g.kind == GuestDestination.DIRECT && !g.pending && g.active(clock()) &&
        data.devices.none { it.name.trim().equals(g.name, ignoreCase = true) && permissions(it).any { m -> m.tenantId == g.tenantId } } &&
        data.devices.any { it.id in g.targetDeviceIds && permissions(it).any { m -> m.tenantId == g.tenantId } && it.name.trim().equals(g.destination, ignoreCase = true) }

    internal suspend fun <T> guestDeliveryAuthorized(raw: String, block: suspend (GuestInvite, List<RadioDevice>) -> T): T = lock.withLock {
        val g = guestLocked(raw)
        if (!directGuestValid(g)) throw TenantDenied()
        val devices = radioDevicesLocked(g.tenantId).filter { it.id in g.targetDeviceIds && it.nickname.trim().equals(g.destination, ignoreCase = true) }
        block(g, devices)
    }

    suspend fun guestInfo(raw: String): GuestInviteInfo = lock.withLock { guestLocked(raw).info() }

    suspend fun catalog(token: String, id: String): ChannelCatalog = lock.withLock {
        membership(actor(token), id); space(id).directory.catalog()
    }
    suspend fun presence(token: String, id: String, pins: Map<Int, String>): PresenceCatalog = lock.withLock {
        membership(actor(token), id); space(id).directory.presence(pins)
    }
    suspend fun updateChannels(token: String, session: String, id: String, change: ChannelUpdate): ChannelCatalog? = lock.withLock {
        val a = admin(token, session, id)
        val result = space(id).directory.update(change) ?: return@withLock null
        val disabled = change.channels.filterNot { it.enabled }.map { it.id }.toSet()
        // The directory has already revoked the channel registry sessions and rotated
        // the access epoch. Retire the corresponding tenant live subscriptions as well.
        withContext(NonCancellable) {
            for (l in live.values.filter { it.tenant == id && it.channel in disabled }) {
                live.remove(l.session.id)
                notePresence { it.presenceLeave(l.session.id, clock(), withdrawn = true) }
            }
            val guests = data.guests.filterNot { g ->
                g.tenantId == id && g.kind == GuestDestination.CHANNEL &&
                    g.destination.toIntOrNull() in disabled
            }
            mutate(data.copy(guests = guests), a, id, "channels_update")
        }
        result
    }
    suspend fun admit(token: String, id: String, channel: Int, pin: String?, session: PttSession, joined: (PttChannel?) -> Unit): String? = lock.withLock {
        val a = try { actor(token).also { membership(it, id) } } catch (_: TenantDenied) { return@withLock "unauthorized" }
        if (channel !in 1..TENANT_CHANNELS) return@withLock "invalid_channel"
        if (session.receiveOnly && !membership(a, id).mayMultiRx) return@withLock "multi_rx_forbidden"
        if (!session.receiveOnly && live.values.any { it.device == a && !it.session.receiveOnly }) return@withLock "device_already_connected"
        if (live.values.any { it.device == a && it.tenant == id && it.channel == channel }) return@withLock "device_already_connected"
        val s = space(id)
        session.archiveDeviceId = a
        session.reliableGroup = delivery!=null && a!="super" && session.reliableGroupRequested && !session.receiveOnly
        val deliveryEpoch = if(delivery!=null) s.directory.deliveryEpoch(channel) else null
        s.directory.admit(channel, pin) {
            // Welcome is enqueued by tryJoinChannel. Take the admission timestamp before
            // it becomes observable on the wire, under the authenticated tenant lock.
            val admittedAt=clock()
            val p = s.registry.tryJoinChannel(channel, session, config.maxSessionsPerChannel)
            if (p != null) {
                live[session.id] = Live(id, a, channel, session)
                if(a!="super") notePresence { it.presenceJoin(session.id,id,channel,a,session.name,session.receiveOnly,session.ignoreSameName,admittedAt,deliveryEpoch) }
            }
            joined(p)
        }
    }
    suspend fun leave(id: String, channel: Int, sessionId: String) = lock.withLock {
        spaces[id]?.registry?.leaveChannel(channel, sessionId)
        live.remove(sessionId)
        notePresence { it.presenceLeave(sessionId,clock()) }
        Unit
    }
}
