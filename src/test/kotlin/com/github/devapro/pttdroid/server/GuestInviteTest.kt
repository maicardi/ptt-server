package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.routing.*
import com.github.devapro.pttdroid.server.domain.PttSession
import com.github.devapro.pttdroid.server.domain.PttChannel
import com.github.devapro.pttdroid.server.domain.FloorRequestResult
import com.github.devapro.pttdroid.server.delivery.DeliveryStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class GuestInviteTest {
    private val secret = "a".repeat(64)
    private val pin = "006123"
    private fun config(root: java.nio.file.Path) = testConfig(accessToken = "legacy").copy(
        multiTenantEnabled = true, tenantDataDir = root.toString(), superAdminToken = secret, adminPassword = pin,
    )

    @Test fun channelGrantIsScopedPersistentAndRevocable() = runBlocking<Unit> {
        val root = Files.createTempDirectory("guest-channel")
        try {
            var now = 100L
            val cfg = config(root)
            val s = TenantStore(cfg) { now }
            val admin = s.elevate(secret, pin).token
            val other = s.create(secret, admin, "Other")
            val channel = s.catalog(secret, FAMILY_TENANT)
            s.updateChannels(secret, admin, FAMILY_TENANT, ChannelUpdate(channel.revision, listOf(ChannelEdit(1, "Private", true, "1234"))))
            val guest = s.issueGuest(secret, admin, FAMILY_TENANT, "Guest", GuestDestination.CHANNEL, "1", 1)
            assertEquals(now + 3_600_000L, guest.invite.expiresAt)
            assertFalse(Files.readString(root.resolve("tenants.json")).contains(guest.token))
            assertEquals(guest.invite, TenantStore(cfg) { now }.guestInfo(guest.token))
            assertFailsWith<TenantDenied> { s.list(guest.token) }
            assertFailsWith<IllegalArgumentException> { s.issueGuest(secret, admin, FAMILY_TENANT, "Guest", GuestDestination.CHANNEL, "1", 2) }
            assertEquals("unauthorized", s.admitGuest(guest.token, other.id, 1, null, PttSession("other", "Guest", 8)) {})
            assertEquals("unauthorized", s.admitGuest(guest.token, FAMILY_TENANT, 2, null, PttSession("wrong", "Guest", 8)) {})
            assertEquals("unauthorized", s.admitGuest(guest.token, FAMILY_TENANT, 1, null, PttSession("spoof", "Spoof", 8)) {})
            var revoked = false
            var joined: PttChannel? = null
            assertNull(s.admitGuest(guest.token, FAMILY_TENANT, 1, null, PttSession("guest", "Guest", 8) { revoked = true }) { joined = it })
            assertEquals(FloorRequestResult.GRANTED, joined!!.requestFloor("guest"))
            assertEquals("unauthorized", s.admitGuest(guest.token, FAMILY_TENANT, 1, null, PttSession("duplicate", "Guest", 8)) {})
            s.revokeGuest(secret, admin, FAMILY_TENANT, guest.invite.id)
            assertTrue(revoked)
            assertEquals(0, joined!!.peerCount())
            assertFailsWith<TenantDenied> { s.guestInfo(guest.token) }
            val expiring = s.issueGuest(secret, admin, FAMILY_TENANT, "Guest", GuestDestination.CHANNEL, "1", 1)
            now += 3_600_000L
            assertFailsWith<TenantDenied> { s.guestInfo(expiring.token) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun protectedChannelPolicyChangeInvalidatesInvite() = runBlocking<Unit> {
        val root = Files.createTempDirectory("guest-policy")
        try {
            val s = TenantStore(config(root))
            val admin = s.elevate(secret, pin).token
            val guest = s.issueGuest(secret, admin, FAMILY_TENANT, "Guest", GuestDestination.CHANNEL, "1", 24)
            val catalog = s.catalog(secret, FAMILY_TENANT)
            s.updateChannels(secret, admin, FAMILY_TENANT, ChannelUpdate(catalog.revision, listOf(ChannelEdit(1, "Private", true, "1234"))))
            assertFailsWith<TenantDenied> { s.guestStatus(guest.token) }
            assertEquals("unauthorized", s.admitGuest(guest.token, FAMILY_TENANT, 1, null, PttSession("guest", "Guest", 8)) {})
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun directGuestIsVisibleOnlyToAssignedUser() = runBlocking<Unit> {
        val root = Files.createTempDirectory("guest-direct")
        try {
            DeliveryStore(root.resolve("delivery.db"), 10_000_000L).use { delivery ->
                val s = TenantStore(config(root), delivery = delivery)
                val admin = s.elevate(secret, pin).token
                val target = s.enrollOwnRadio(secret, admin, FAMILY_TENANT, "Target", null)
                val other = s.enrollOwnRadio(secret, admin, FAMILY_TENANT, "Other", null)
                s.describeDevice(target.token, DeviceDescription("Android"))
                s.describeDevice(other.token, DeviceDescription("Desktop"))
                val guest = s.issueGuest(secret, admin, FAMILY_TENANT, "Visitor", GuestDestination.DIRECT, "Target", 168)
                s.guestDeliveryAuthorized(guest.token) { g, devices ->
                    assertEquals(guest.invite.id, g.id)
                    assertEquals(setOf(target.deviceId), devices.map { it.id }.toSet())
                }
                s.deliveryAuthorized(target.token, FAMILY_TENANT) { _, devices -> assertTrue(devices.any { it.id == guest.invite.id }) }
                s.deliveryAuthorized(other.token, FAMILY_TENANT) { _, devices -> assertFalse(devices.any { it.id == guest.invite.id }) }
                assertFailsWith<TenantDenied> { s.deliveryAuthorized(guest.token, FAMILY_TENANT) { _, _ -> Unit } }
                assertFailsWith<IllegalArgumentException> { s.issueGuest(secret, admin, FAMILY_TENANT, "Other", GuestDestination.DIRECT, "Target", 1) }
                s.revokeGuest(secret, admin, FAMILY_TENANT, guest.invite.id)
                assertFailsWith<TenantDenied> { s.guestDeliveryAuthorized(guest.token) { _, _ -> Unit } }
            }
        } finally { root.toFile().deleteRecursively() }
    }
}
