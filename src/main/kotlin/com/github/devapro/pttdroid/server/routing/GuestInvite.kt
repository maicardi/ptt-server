package com.github.devapro.pttdroid.server.routing

import kotlinx.serialization.Serializable

/** Browser credentials are never interchangeable with enrolled radio credentials. */
@Serializable
internal enum class GuestDestination { CHANNEL, DIRECT }

@Serializable
internal data class GuestInvite(
    val id: String,
    val tenantId: String,
    val name: String,
    val kind: GuestDestination,
    val destination: String,
    val expiresAt: Long,
    val tokenHash: String,
    val targetDeviceIds: Set<String> = emptySet(),
    val channelEpoch: Long? = null,
    val activationHash: String? = null,
    val durationHours: Long? = null,
    val issuerDeviceId: String? = null,
) {
    fun active(now: Long): Boolean = now < expiresAt
    val pending: Boolean get() = activationHash != null
    override fun toString(): String = "GuestInvite(id=$id, kind=$kind, expiresAt=$expiresAt)"
}

@Serializable
internal data class GuestInviteInfo(
    val id: String,
    val name: String,
    val kind: GuestDestination,
    val destination: String,
    val expiresAt: Long,
    val pending: Boolean = false,
    val durationHours: Long? = null,
)

@Serializable
internal data class IssuedGuestInvite(val invite: GuestInviteInfo, val token: String) {
    override fun toString(): String = "IssuedGuestInvite(invite=$invite, token=<redacted>)"
}

internal fun GuestInvite.info() = GuestInviteInfo(id, name, kind, destination, expiresAt, pending, durationHours)

internal object GuestDuration {
    private val allowed = setOf(1L, 3L, 24L, 168L, 720L, 8760L)
    fun expiry(now: Long, hours: Long): Long {
        require(hours in allowed)
        return Math.addExact(now, Math.multiplyExact(hours, 3_600_000L))
    }
}
