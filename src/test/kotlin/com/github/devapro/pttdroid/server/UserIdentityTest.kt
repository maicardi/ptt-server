package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.routing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.serialization.json.*

class UserIdentityTest {
    private val superToken = "a".repeat(64)
    private val pin = "006123"
    private fun config(root: Path) = testConfig(accessToken = "legacy").copy(
        multiTenantEnabled = true, tenantDataDir = root.toString(), superAdminToken = superToken, adminPassword = pin,
    )

    @Test fun namedActivationPairingAndRecovery() = runBlocking<Unit> {
        val root = Files.createTempDirectory("user-identity")
        try {
            var now = 100L
            val store = TenantStore(config(root)) { now }
            val admin = store.elevate(superToken, pin).token
            val friends = store.create(superToken, admin, "Friends")
            val memberships = listOf(Membership(FAMILY_TENANT), Membership(friends.id, TenantRole.ADMIN))
            val invite = store.createUser(superToken, admin, "Giada", memberships, 2, true)
            assertEquals(8, invite.invite.code.length)
            assertEquals(now + 86_400_000, invite.invite.expiresAt)
            val phone = store.activateUser(invite.invite.code.lowercase().chunked(4).joinToString("-"), "origin")
            assertEquals("Giada", store.myUser(phone.token).user.name)
            assertEquals(memberships, store.myUser(phone.token).user.memberships)
            assertEquals(43, phone.token.length)
            assertFailsWith<TenantDenied> { store.activateUser(invite.invite.code, "origin") }
            val pair = store.pairDevice(phone.token)
            val pc = store.activateUser(pair.code, "origin")
            assertNotEquals(phone.token, pc.token)
            assertEquals(invite.userId, store.myUser(pc.token).user.id)
            assertEquals(2, store.myUser(pc.token).devices.size)
            assertFailsWith<TenantConflict> { store.pairDevice(phone.token) }
            val lowered = store.configureUser(superToken, admin, invite.userId, "Giada", memberships, 1, true, false)
            assertEquals(2, lowered.devices.size)
            store.revokeOwnDevice(pc.token, phone.deviceId)
            assertFailsWith<TenantDenied> { store.myUser(phone.token) }
            assertEquals(1, store.myUser(pc.token).devices.size)
            store.revokeOwnDevice(pc.token, pc.deviceId)
            val recovery = store.recoverUser(superToken, admin, invite.userId)
            val recovered = store.activateUser(recovery.code, "origin")
            assertEquals(invite.userId, store.myUser(recovered.token).user.id)
            val restarted = TenantStore(config(root)) { now }
            assertEquals(invite.userId, restarted.myUser(recovered.token).user.id)
            val raw = Files.readString(root.resolve("tenants.json"))
            for (secret in listOf(invite.invite.code, pair.code, phone.token, pc.token, recovery.code, recovered.token)) {
                assertFalse(raw.contains(secret))
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun noImplicitMergeAndLegacyTokensSurvive() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-legacy")
        try {
            val store = TenantStore(config(root))
            val admin = store.elevate(superToken, pin).token
            val one = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Giada", null)
            val two = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Giada", null)
            val restarted = TenantStore(config(root))
            assertNotEquals(restarted.myUser(one.token).user.id, restarted.myUser(two.token).user.id)
            assertEquals(FAMILY_TENANT, restarted.list(one.token).single().tenant.id)
            val pair = restarted.pairDevice(one.token)
            val three = restarted.activateUser(pair.code, "origin")
            assertEquals(restarted.myUser(one.token).user.id, restarted.myUser(three.token).user.id)
            assertNotEquals(restarted.myUser(two.token).user.id, restarted.myUser(three.token).user.id)
            assertFailsWith<TenantDenied> { restarted.revokeOwnDevice(three.token, two.deviceId) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun delegatedInviteIsScopedAndExpires() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-delegation")
        try {
            var now = 100L
            val store = TenantStore(config(root)) { now }
            val admin = store.elevate(superToken, pin).token
            val friends = store.create(superToken, admin, "Friends")
            val child = store.activate(store.issue(superToken, admin, friends.id, TenantRole.ADMIN, false).code, "Child", pin, null)
            val delegated = store.elevate(child.token, pin).token
            assertFailsWith<TenantDenied> { store.inviteNamedUser(child.token, delegated, FAMILY_TENANT, "Forbidden") }
            val invite = store.inviteNamedUser(child.token, delegated, friends.id, "Giada")
            val guest = store.activateUser(invite.invite.code, "origin")
            assertEquals(listOf(Membership(friends.id)), store.myUser(guest.token).user.memberships)
            val expiring = store.inviteNamedUser(child.token, delegated, friends.id, "Luca")
            now += 86_400_000
            assertFailsWith<TenantDenied> { store.activateUser(expiring.invite.code, "origin") }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun guestAccessStartsOnlyOnRedemptionAndIsSingleUse() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-guest")
        try {
            var now = 100L
            val store = TenantStore(config(root)) { now }
            val admin = store.elevate(superToken, pin).token
            val issued = store.issueGuest(superToken, admin, FAMILY_TENANT, "Guest", GuestDestination.CHANNEL, "1", 1, shortCode = true)
            assertEquals(8, issued.token.length)
            assertTrue(issued.invite.pending)
            assertFailsWith<TenantDenied> { store.guestInfo(issued.token) }
            now += 3_600_000
            val access = store.activateGuest(issued.token, "origin")
            assertFalse(access.invite.pending)
            assertEquals(now + 3_600_000, access.invite.expiresAt)
            assertEquals(43, access.token.length)
            assertFailsWith<TenantDenied> { store.activateGuest(issued.token, "origin") }
            assertEquals(access.invite.id, store.guestInfo(access.token).id)
            now += 3_600_000
            assertFailsWith<TenantDenied> { store.guestInfo(access.token) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun explicitMergeKeepsTokensAndRequiresIdenticalPermissions() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-merge")
        try {
            val store = TenantStore(config(root))
            val admin = store.elevate(superToken, pin).token
            val phone = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Marco", null)
            val pc = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Marco", null)
            val a = store.myUser(phone.token).user.id
            val b = store.myUser(pc.token).user.id
            assertNotEquals(a, b)
            store.setRole(superToken, admin, FAMILY_TENANT, pc.deviceId, TenantRole.ADMIN, false)
            assertFailsWith<TenantConflict> { store.mergeUsers(superToken, admin, b, a) }
            store.setRole(superToken, admin, FAMILY_TENANT, pc.deviceId, TenantRole.MEMBER, false)
            val pending = store.pairDevice(pc.token)
            val merged = store.mergeUsers(superToken, admin, b, a)
            assertEquals(setOf(phone.deviceId, pc.deviceId), merged.devices.map { it.id }.toSet())
            assertEquals(a, store.myUser(pc.token).user.id)
            assertEquals(a, store.myUser(phone.token).user.id)
            assertFailsWith<TenantDenied> { store.activateUser(pending.code, "origin") }
            val restarted = TenantStore(config(root))
            assertEquals(a, restarted.myUser(pc.token).user.id)
            val lease = restarted.elevate(superToken, pin).token
            restarted.revokeUserDevice(superToken, lease, a, pc.deviceId)
            assertFailsWith<TenantDenied> { restarted.myUser(pc.token) }
            assertEquals(phone.deviceId, restarted.myUser(phone.token).devices.single().id)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun configuredMergeAcceptsDifferentMembershipsAndMultipleHomonyms() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-configured-merge")
        try {
            val store = TenantStore(config(root))
            val admin = store.elevate(superToken, pin).token
            val friends = store.create(superToken, admin, "Friends")
            val a = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Marco", null)
            val b = store.enrollOwnRadio(superToken, admin, friends.id, "Marco", null)
            val c = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Marco", null)
            val d = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "A34", null)
            store.setRole(superToken, admin, friends.id, b.deviceId, TenantRole.ADMIN, false)
            val target = store.myUser(a.token).user.id
            val sources = listOf(b,c,d).map { store.myUser(it.token).user.id }
            val memberships = listOf(Membership(FAMILY_TENANT, TenantRole.ADMIN), Membership(friends.id, TenantRole.MEMBER))
            val desired = UserMergeRequest(sources, "Marco", memberships, 5)
            val tooFew = assertFailsWith<UserMergeConflict> { store.mergeConfiguredUsers(superToken, admin, target, desired.copy(maxDevices=3)) }
            assertEquals("device_limit",tooFew.reason)
            val partial = assertFailsWith<UserMergeConflict> { store.mergeConfiguredUsers(superToken, admin, target, desired.copy(sourceIds=listOf(sources.first()))) }
            assertEquals("name_conflict",partial.reason)
            assertFailsWith<TenantDenied> { store.mergeConfiguredUsers(a.token, admin, target, desired) }
            val pending = store.pairDevice(b.token)
            val merged = store.mergeConfiguredUsers(superToken, admin, target, desired)
            assertEquals(4,merged.devices.size)
            assertEquals(memberships,merged.user.memberships)
            assertEquals(5,merged.user.maxDevices)
            assertEquals(1,store.allUsers(superToken,admin).size)
            assertFailsWith<TenantDenied> { store.activateUser(pending.code,"origin") }
            val restarted = TenantStore(config(root))
            for (radio in listOf(a,b,c,d)) {
                val profile = restarted.myUser(radio.token)
                assertEquals(target,profile.user.id)
                assertEquals(memberships,profile.user.memberships)
                assertEquals(radio.deviceId,profile.devices.single { it.current }.id)
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun existingMembershipsAndLegacyInviteRetirement() = runBlocking<Unit> {
        val root = Files.createTempDirectory("identity-membership")
        try {
            val store = TenantStore(config(root))
            val admin = store.elevate(superToken,pin).token
            val friends = store.create(superToken,admin,"Friends")
            val initial = store.createUser(superToken,admin,"Giada",listOf(Membership(FAMILY_TENANT)),3,true)
            val phone = store.activateUser(initial.invite.code,"phone")
            val pc = store.activateUser(store.pairDevice(phone.token).code,"pc")
            val obsolete = store.issue(superToken,admin,friends.id,TenantRole.MEMBER,false)
            val short = store.inviteNamedUser(superToken,admin,friends.id,"Tommy",TenantRole.ADMIN)
            val restarted = TenantStore(config(root))
            val lease = restarted.elevate(superToken,pin).token
            assertFailsWith<TenantDenied> { restarted.activate(obsolete.code,"Old","",null) }
            assertTrue(Files.exists(root.resolve("tenants.pre-v2.4.2.json")))
            assertEquals(listOf(short.invite.id),restarted.invites(superToken,lease,friends.id).map { it.id })
            assertEquals("Tommy",restarted.allUserInvites(superToken,lease).single().name)
            val delegated = restarted.activateUser(short.invite.code,"delegate")
            restarted.enrollPin(delegated.token,pin)
            val delegatedLease = restarted.elevate(delegated.token,pin).token
            assertFailsWith<TenantDenied> { restarted.addUserToTenant(delegated.token,delegatedLease,friends.id,initial.userId,TenantRole.MEMBER,false,true) }
            val added = restarted.addUserToTenant(superToken,lease,friends.id,initial.userId,TenantRole.MEMBER,false,true)
            assertEquals(2,added.devices.size)
            assertEquals(setOf(FAMILY_TENANT,friends.id),restarted.list(phone.token).map { it.tenant.id }.toSet())
            assertEquals(restarted.list(phone.token),restarted.list(pc.token))
            assertTrue(restarted.tenantUsers(delegated.token,delegatedLease,friends.id).all { it.user.memberships.all { m -> m.tenantId == friends.id } })
            assertFailsWith<TenantConflict> { restarted.addUserToTenant(superToken,lease,friends.id,initial.userId,TenantRole.MEMBER,false,false) }
            restarted.removeUserFromTenant(delegated.token,delegatedLease,friends.id,initial.userId)
            assertEquals(listOf(FAMILY_TENANT),restarted.list(pc.token).map { it.tenant.id })
            restarted.removeUserFromTenant(superToken,lease,FAMILY_TENANT,initial.userId)
            assertTrue(restarted.list(phone.token).isEmpty())
            assertEquals(initial.userId,restarted.myUser(pc.token).user.id)
            assertEquals(2,restarted.myUser(phone.token).devices.size)
            restarted.addUserToTenant(superToken,lease,friends.id,initial.userId,TenantRole.MEMBER,false,false)
            assertEquals(friends.id,restarted.list(pc.token).single().tenant.id)
            val pending = restarted.recoverUser(superToken,lease,initial.userId)
            restarted.cancelUserInvite(superToken,lease,pending.id)
            assertFailsWith<TenantDenied> { restarted.activateUser(pending.code,"revoked") }
            val persisted = TenantStore(config(root))
            assertEquals(friends.id,persisted.list(phone.token).single().tenant.id)
            assertEquals(initial.userId,persisted.myUser(pc.token).user.id)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun migrateMembershipsAndManageUsersWithoutDuplicatedDevicePermissions() = runBlocking<Unit> {
        val root = Files.createTempDirectory("user-authority")
        try {
            val store = TenantStore(config(root))
            val admin = store.elevate(superToken, pin).token
            val friends = store.create(superToken, admin, "Friends")
            val invite = store.createUser(superToken, admin, "Marco", listOf(Membership(FAMILY_TENANT), Membership(friends.id)), 4, true)
            val phone = store.activateUser(invite.invite.code, "phone")
            val pc = store.activateUser(store.pairDevice(phone.token).code, "pc")
            val old = store.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Legacy", null)
            val path = root.resolve("tenants.json")
            val snapshot = Json.parseToJsonElement(Files.readString(path)).jsonObject
            val users = snapshot.getValue("users").jsonArray.map { it.jsonObject }
            // Recreate a pre-v2.4.4 snapshot with duplicated permissions, plus an older
            // device that has no user record at all.
            val oldDevices = snapshot.getValue("devices").jsonArray.map { entry ->
                val d = entry.jsonObject
                val u = users.single { it.getValue("id") == d.getValue("userId") }
                JsonObject(d + ("memberships" to u.getValue("memberships")) +
                    ("userId" to if (d.getValue("id").jsonPrimitive.content == old.deviceId) JsonNull else d.getValue("userId")))
            }
            val oldData = JsonObject(snapshot + ("devices" to JsonArray(oldDevices)) +
                ("users" to JsonArray(users.filterNot { it.getValue("id").jsonPrimitive.content == old.deviceId }))).toString()
            Files.writeString(path, oldData)
            val migrated = TenantStore(config(root))
            assertEquals(oldData, Files.readString(root.resolve("tenants.pre-v2.4.4.json")))
            assertEquals(invite.userId, migrated.myUser(phone.token).user.id)
            assertEquals(invite.userId, migrated.myUser(pc.token).user.id)
            assertEquals(old.deviceId, migrated.myUser(old.token).user.id)
            assertEquals(FAMILY_TENANT, migrated.list(old.token).single().tenant.id)
            val lease = migrated.elevate(superToken, pin).token
            val updated = migrated.configureTenantUser(superToken, lease, friends.id, invite.userId, TenantRole.ADMIN, false, true)
            assertEquals(2, updated.devices.size)
            for (radio in listOf(phone, pc)) {
                val access = migrated.list(radio.token).single { it.tenant.id == friends.id }
                assertEquals(TenantRole.ADMIN, access.role)
                assertTrue(access.mayMultiRx)
            }
            val third = migrated.activateUser(migrated.pairDevice(pc.token).code, "third")
            assertEquals(migrated.list(pc.token), migrated.list(third.token))
            migrated.revokeTenantDevice(superToken, lease, friends.id, phone.deviceId)
            assertFailsWith<TenantDenied> { migrated.myUser(phone.token) }
            assertEquals(2, migrated.myUser(pc.token).devices.size)
            assertEquals(2, migrated.list(pc.token).size)
            migrated.removeUserFromTenant(superToken, lease, friends.id, invite.userId)
            assertEquals(listOf(FAMILY_TENANT), migrated.list(pc.token).map { it.tenant.id })
            assertEquals(migrated.list(pc.token), migrated.list(third.token))
            val persisted = Json.parseToJsonElement(Files.readString(path)).jsonObject
            assertTrue(persisted.getValue("devices").jsonArray.all { d -> d.jsonObject["memberships"]?.jsonArray?.isEmpty() != false })
            val restarted = TenantStore(config(root))
            assertEquals(migrated.list(pc.token), restarted.list(pc.token))
            assertEquals(old.deviceId, restarted.myUser(old.token).user.id)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun normalizationAndGlobalThrottle() {
        assertEquals("K7MR9X4T", ActivationCodes.normalize("k7mr-9x4t"))
        assertNull(ActivationCodes.normalize("O7MR9X4T"))
        val codes = ActivationCodes(superToken)
        val (raw, digest) = codes.issue(emptySet())
        assertEquals(digest, codes.digest(raw))
        assertNotEquals(digest, ActivationCodes("b".repeat(64)).digest(raw))
        val throttle = ActivationThrottle(perOrigin = 2, globalLimit = 3)
        throttle.failure("a", 0); throttle.failure("a", 0)
        assertFailsWith<TenantDenied> { throttle.check("a", 0) }
        throttle.check("b", 0)
        throttle.failure("b", 0)
        assertFailsWith<TenantDenied> { throttle.check("c", 0) }
        throttle.check("c", 60_000)
    }
}
