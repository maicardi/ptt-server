package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.domain.PttSession
import com.github.devapro.pttdroid.server.domain.PttChannel
import com.github.devapro.pttdroid.server.domain.FloorRequestResult
import io.ktor.websocket.Frame
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import java.nio.file.Files
import kotlin.test.*

class TenantStoreTest {
    private val superToken = "a".repeat(64)
    private val pin = "006123"
    private fun config(root: java.nio.file.Path) = testConfig(accessToken = "legacy").copy(
        multiTenantEnabled = true, tenantDataDir = root.toString(), superAdminToken = superToken,
        adminPassword = pin,
    )
    @Test fun activeChannelLifecycleAndTenantIsolation() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenant-active-channels")
        try {
            val cfg = config(root)
            val s = TenantStore(cfg)
            val admin = s.elevate(superToken, pin).token
            val t = s.create(superToken, admin, "New tenant")
            val original = s.catalog(superToken, t.id)
            assertEquals(20, original.channels.size)
            assertEquals(listOf(ChannelInfo(1, "Canale 1")), original.channels.filter { it.enabled })
            val d = s.activate(s.issue(superToken, admin, t.id, TenantRole.MEMBER, false).code, "Radio", "", null)
            assertEquals("channel_disabled", s.admit(d.token,t.id,2,null,PttSession("disabled","Radio",8)) {})
            val protected = s.updateChannels(superToken, admin, t.id, ChannelUpdate(original.revision, listOf(ChannelEdit(1,"Private",true,"1234"))))!!
            val guest = s.issueGuest(superToken, admin, t.id, "Guest", GuestDestination.CHANNEL, "1", 1)
            var radioRevoked = false
            var guestRevoked = false
            var channel: PttChannel? = null
            assertNull(s.admit(d.token,t.id,1,"1234",PttSession("radio","Radio",8){radioRevoked=true}) {channel=it})
            assertNull(s.admitGuest(guest.token,t.id,1,null,PttSession("guest","Guest",8){guestRevoked=true}) {})
            val deleted = s.updateChannels(superToken, admin, t.id, ChannelUpdate(protected.revision,listOf(ChannelEdit(1,"",false,""))))!!
            assertTrue(radioRevoked)
            assertTrue(guestRevoked)
            assertEquals(0,channel!!.peerCount())
            assertTrue(deleted.channels.none { it.enabled || it.requiresPin })
            assertTrue(s.guests(superToken,admin,t.id).isEmpty())
            assertFailsWith<TenantDenied> { s.guestInfo(guest.token) }
            assertEquals(listOf(d.deviceId),s.devices(superToken,admin,t.id).map { it.id })
            assertNull(s.updateChannels(superToken,admin,t.id,ChannelUpdate(original.revision,listOf(ChannelEdit(1,"stale",true,"")))))
            val restored = s.updateChannels(superToken,admin,t.id,ChannelUpdate(deleted.revision,listOf(ChannelEdit(1,"Canale 1",true,""))))!!
            assertEquals(listOf(ChannelInfo(1,"Canale 1")),restored.channels.filter { it.enabled })
            assertNull(s.admit(d.token,t.id,1,null,PttSession("new","Radio",8)) {})
            assertEquals(restored,TenantStore(cfg).catalog(superToken,t.id))
            assertEquals(20,s.catalog(superToken,FAMILY_TENANT).channels.count { it.enabled })
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun isolation_roles_invites_and_revocation() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants")
        try {
            val cfg = config(root)
            val s = TenantStore(cfg)
            val admin = s.elevate(superToken, pin).token
            val friends = s.create(superToken, admin, "Amici")
            val familyInvite = s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false)
            val family = s.activate(familyInvite.code, "Parent", pin, null)
            assertFailsWith<TenantDenied> { s.activate(familyInvite.code, "Replay", pin, null) }
            val friendInvite = s.issue(superToken, admin, friends.id, TenantRole.ADMIN, false)
            val child = s.activate(friendInvite.code, "Child", pin, null)
            val childAdmin = s.elevate(child.token, pin).token
            assertFailsWith<TenantDenied> { s.catalog(child.token, FAMILY_TENANT) }
            assertFailsWith<TenantDenied> { s.catalog(family.token, friends.id) }
            assertFailsWith<TenantDenied> { s.catalog("legacy", FAMILY_TENANT) }
            assertFailsWith<TenantDenied> { s.create(child.token, childAdmin, "Forbidden") }
            assertFailsWith<TenantDenied> { s.issue(child.token, childAdmin, friends.id, TenantRole.ADMIN, false) }
            assertFailsWith<TenantDenied> { s.issue(child.token, childAdmin, FAMILY_TENANT, TenantRole.MEMBER, false) }
            assertEquals(20, s.catalog(child.token, friends.id).channels.size)
            val invite = s.issue(child.token, childAdmin, friends.id, TenantRole.MEMBER, false)
            val peer = s.activate(invite.code, "Peer", pin, null)
            var one: PttChannel? = null
            var two: PttChannel? = null
            var revoked = false
            val a = PttSession("a", "Parent", 8)
            val b = PttSession("b", "Peer", 8) { revoked = true }
            assertNull(s.admit(family.token, FAMILY_TENANT, 1, null, a) { one = it })
            assertNull(s.admit(peer.token, friends.id, 1, null, b) { two = it })
            assertNotSame(one, two)
            assertEquals(FloorRequestResult.GRANTED, one!!.requestFloor("a"))
            assertEquals(FloorRequestResult.GRANTED, two!!.requestFloor("b"))
            while (b.outgoing.tryReceive().isSuccess) {}
            assertTrue(one!!.relayAudio("a", Frame.Binary(true, byteArrayOf(1,2))))
            assertTrue(b.outgoing.tryReceive().isFailure)
            assertEquals(listOf("Parent"), s.presence(family.token, FAMILY_TENANT, emptyMap()).channels.single().listeners)
            assertEquals(listOf("Peer"), s.presence(child.token, friends.id, emptyMap()).channels.single().listeners)
            s.revoke(child.token, childAdmin, friends.id, peer.deviceId)
            assertTrue(revoked)
            assertEquals(0, two!!.peerCount())
            assertFailsWith<TenantDenied> { s.catalog(peer.token, friends.id) }
            assertEquals(1, one!!.peerCount())
            val rx = PttSession("rx", "Parent", 8, receiveOnly = true)
            assertEquals("multi_rx_forbidden", s.admit(family.token, FAMILY_TENANT, 2, null, rx) {})
            s.setMultiRx(superToken, admin, FAMILY_TENANT, family.deviceId, true)
            var rxChannel: PttChannel? = null
            assertNull(s.admit(family.token, FAMILY_TENANT, 2, null, rx) { rxChannel = it })
            assertEquals(FloorRequestResult.BUSY, rxChannel!!.requestFloor("rx"))
            assertEquals("device_already_connected", s.admit(family.token, FAMILY_TENANT, 3, null, PttSession("duplicate", "Parent", 8)) {})
            s.setMultiRx(superToken, admin, FAMILY_TENANT, family.deviceId, false)
            assertEquals(0, rxChannel!!.peerCount())
            assertEquals(1, one!!.peerCount())
            val extra = s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false)
            s.activate(extra.code, "Child", "", child.token)
            assertEquals(setOf(FAMILY_TENANT, friends.id), s.list(child.token).map { it.tenant.id }.toSet())
            val restarted = TenantStore(cfg)
            assertEquals(2, restarted.list(child.token).size)
            assertFailsWith<TenantDenied> { restarted.issue(child.token, childAdmin, friends.id, TenantRole.MEMBER, false) }
            val raw = Files.readString(root.resolve("tenants.json"))
            assertFalse(raw.contains(child.token)); assertFalse(raw.contains(familyInvite.code))
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun deviceDescriptionIsSelfReportedScopedAndPersistent() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants-description")
        try {
            val cfg = config(root)
            val s = TenantStore(cfg)
            val admin = s.elevate(superToken, pin).token
            val phone = s.activate(s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false).code, "Marco", "", null)
            val desktop = s.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Marco", null)
            val description = DeviceDescription("Android", "Example", "Phone")
            assertNull(s.devices(superToken, admin, FAMILY_TENANT).first { it.id == phone.deviceId }.description)
            s.describeDevice(phone.token, description)
            assertEquals(description, s.devices(superToken, admin, FAMILY_TENANT).first { it.id == phone.deviceId }.description)
            assertNull(s.devices(superToken, admin, FAMILY_TENANT).first { it.id == desktop.deviceId }.description)
            assertFailsWith<TenantDenied> { s.describeDevice(superToken, description) }
            assertFailsWith<TenantDenied> { s.describeDevice("invalid", description) }
            assertFailsWith<IllegalArgumentException> { s.describeDevice(phone.token, description.copy(model = "x".repeat(97))) }
            val restarted = TenantStore(cfg)
            val lease = restarted.elevate(superToken, pin).token
            assertEquals(description, restarted.devices(superToken, lease, FAMILY_TENANT).first { it.id == phone.deviceId }.description)
            restarted.revoke(superToken, lease, FAMILY_TENANT, phone.deviceId)
            restarted.describeDevice(phone.token, description)
            assertTrue(restarted.list(phone.token).isEmpty())
            assertEquals(phone.deviceId,restarted.myUser(phone.token).devices.single().id)
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun directSuperAdminRadioEnrollment() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants-own-radio")
        try {
            var now = 100L
            val cfg = config(root)
            val s = TenantStore(cfg) { now }
            val admin = s.elevate(superToken, pin).token
            val friends = s.create(superToken, admin, "Friends")
            val radio = s.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Desktop", null)
            assertNotEquals(superToken, radio.token)
            assertEquals(listOf(FAMILY_TENANT), s.list(radio.token).map { it.tenant.id })
            assertEquals(TenantRole.MEMBER, s.list(radio.token).single().role)
            assertFailsWith<TenantDenied> { s.catalog(radio.token, friends.id) }
            assertFailsWith<TenantDenied> { s.enrollOwnRadio(radio.token, admin, friends.id, "Desktop", radio.token) }
            assertFailsWith<TenantDenied> { s.enrollOwnRadio(superToken, admin, friends.id, "Desktop", superToken) }
            assertFailsWith<TenantDenied> { s.enrollOwnRadio(superToken, "", friends.id, "Desktop", radio.token) }
            val added = s.enrollOwnRadio(superToken, admin, friends.id, "Desktop", radio.token)
            assertEquals(radio, added)
            assertEquals(added, s.enrollOwnRadio(superToken, admin, friends.id, "Desktop", radio.token))
            assertEquals(1, s.devices(superToken, admin, friends.id).size)
            assertEquals(2, s.list(radio.token).size)
            assertTrue(s.invites(superToken, admin, friends.id).isEmpty())
            s.configure(superToken, admin, friends.id, "Friends", 1, false, false)
            assertFailsWith<TenantConflict> { s.enrollOwnRadio(superToken, admin, friends.id, "Other", null) }
            s.configure(superToken, admin, friends.id, "Friends", 1, false, true)
            assertFailsWith<TenantDenied> { s.enrollOwnRadio(superToken, admin, friends.id, "Desktop", radio.token) }
            now += 900_001
            assertFailsWith<TenantDenied> { s.enrollOwnRadio(superToken, admin, FAMILY_TENANT, "Desktop", radio.token) }
            assertEquals(listOf(FAMILY_TENANT), TenantStore(cfg).list(radio.token).map { it.tenant.id })
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun activationWithoutPinAndDeferredEnrollment() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants-deferred-pin")
        try {
            val cfg = config(root)
            val s = TenantStore(cfg)
            val admin = s.elevate(superToken, pin).token
            val group = s.create(superToken, admin, "Friends")
            val member = s.activate(s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false).code, "Member", "", null)
            assertEquals(20, s.catalog(member.token, FAMILY_TENANT).channels.size)
            assertFailsWith<TenantDenied> { s.enrollPin(member.token, pin) }
            assertFailsWith<TenantDenied> { s.elevate(member.token, pin) }
            val device = s.activate(s.issue(superToken, admin, group.id, TenantRole.ADMIN, false).code, "Admin", "", null)
            assertFalse(s.pinStatus(device.token))
            assertFailsWith<TenantDenied> { s.elevate(device.token, pin) }
            s.enrollPin(device.token, pin)
            assertTrue(s.pinStatus(device.token))
            assertFailsWith<TenantConflict> { s.enrollPin(device.token, "987654") }
            val restarted = TenantStore(cfg)
            assertTrue(restarted.pinStatus(device.token))
            val session = restarted.elevate(device.token, pin).token
            assertNotNull(restarted.issue(device.token, session, group.id, TenantRole.MEMBER, false))
            assertFailsWith<TenantDenied> { restarted.enrollPin(superToken, pin) }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun limits_and_atomic_redemption() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants-limits")
        try {
            val s = TenantStore(config(root))
            val admin = s.elevate(superToken, pin).token
            repeat(3) { s.create(superToken, admin, "Tenant $it") }
            assertFailsWith<TenantConflict> { s.create(superToken, admin, "Fifth") }
            assertFailsWith<IllegalArgumentException> { s.delete(superToken, admin, FAMILY_TENANT) }
            s.configure(superToken, admin, FAMILY_TENANT, "Family", 1, false, false)
            val i = s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false)
            val results = List(2) { async { runCatching { s.activate(i.code, "Device", pin, null) }.isSuccess } }.map { it.await() }
            assertEquals(1, results.count { it })
            val second = s.issue(superToken, admin, FAMILY_TENANT, TenantRole.MEMBER, false)
            assertFailsWith<TenantConflict> { s.activate(second.code, "Extra", pin, null) }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun pin_rate_limit_and_expiry() = runBlocking<Unit> {
        val root = Files.createTempDirectory("tenants-pin")
        try {
            var now = 100L
            val s = TenantStore(config(root)) { now }
            repeat(5) { assertFailsWith<TenantDenied> { s.elevate(superToken, "000000") } }
            assertFailsWith<TenantDenied> { s.elevate(superToken, pin) }
            now += 60_001L
            val admin = s.elevate(superToken, pin).token
            now += 900_001L
            assertFailsWith<TenantDenied> { s.create(superToken, admin, "Expired") }
        } finally { root.toFile().deleteRecursively() }
    }
}
