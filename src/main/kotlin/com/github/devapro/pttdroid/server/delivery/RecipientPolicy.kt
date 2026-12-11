package com.github.devapro.pttdroid.server.delivery

import java.util.Locale

internal enum class DeviceClass { MOBILE, DESKTOP }
internal enum class DestinationKind { GROUP, DIRECT }

/** Identity resolution is deliberately separate from durable delivery. */
internal data class RadioDevice(
    val id: String,
    val nickname: String,
    val deviceClass: DeviceClass?,
    val lastSeenMs: Long,
    val listening: Boolean,
    val ignoreSameName: Boolean = false,
)

@kotlinx.serialization.Serializable
internal data class DeliverySlot(val key: String, val candidates: Set<String>)

internal object RecipientPolicy {
    const val DEFAULT_GRACE_MS = 15 * 60 * 1000L
    fun normalize(name: String) = name.trim().lowercase(Locale.ROOT)

    // The caller supplies only currently authorized devices for the tenant/channel.
    // listening means an explicit subscription has not been withdrawn. Online devices
    // must have their timestamp refreshed before taking this snapshot.
    fun group(devices: List<RadioDevice>, senderId: String, senderName: String, now: Long,
              graceMs: Long = DEFAULT_GRACE_MS): List<DeliverySlot> {
        require(graceMs >= 0)
        return devices.filter {
            it.id != senderId && it.listening && it.lastSeenMs <= now &&
                now - it.lastSeenMs <= graceMs &&
                !(it.ignoreSameName && normalize(it.nickname) == normalize(senderName))
        }.distinctBy { it.id }.map { DeliverySlot("device:" + it.id, setOf(it.id)) }
    }

    // Snapshot IDs at acceptance. A subsequent nickname change cannot add a candidate.
    // Unknown platform is not silently assigned to either class.
    fun direct(devices: List<RadioDevice>, senderId: String, nickname: String): List<DeliverySlot> {
        val target = normalize(nickname)
        require(target.isNotEmpty())
        return devices.filter { it.id != senderId && normalize(it.nickname) == target && it.deviceClass != null }
            .groupBy { it.deviceClass!! }
            .map { (kind, members) -> DeliverySlot(kind.name, members.map { it.id }.toSet()) }
            .sortedBy { it.key }
    }
}
