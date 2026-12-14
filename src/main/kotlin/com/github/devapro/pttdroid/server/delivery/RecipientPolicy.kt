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
    val accountId: String? = null,
    val legacyIdentity: Boolean = true,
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

    // A call reaches every connected radio of the selected account, regardless
    // of delivery platform classification or durable slot selection.
    fun alertTargets(devices:List<RadioDevice>,senderId:String,nickname:String,recipientId:String?=null):Set<String> {
        val senderAccount=devices.firstOrNull { it.id==senderId }?.accountId
        val matched=devices.filter { it.id!=senderId &&
            (senderAccount==null || it.accountId!=senderAccount) &&
            (if(recipientId!=null) it.accountId==recipientId else normalize(it.nickname)==normalize(nickname)) }
        if(recipientId==null && matched.any { !it.legacyIdentity } &&
            matched.map { it.accountId ?: it.id }.distinct().size>1) return emptySet()
        return matched.map { it.id }.toSet()
    }

    // Snapshot IDs at acceptance. A subsequent nickname change cannot add a candidate.
    // Unknown platform is not silently assigned to either class.
    fun direct(devices: List<RadioDevice>, senderId: String, nickname: String, recipientId: String? = null): List<DeliverySlot> {
        val target = normalize(nickname)
        require(target.isNotEmpty())
        val senderAccount = devices.firstOrNull { it.id == senderId }?.accountId
        val matched = devices.filter { it.id != senderId && it.deviceClass != null &&
            (if (recipientId != null) it.accountId == recipientId else normalize(it.nickname) == target) &&
            (senderAccount == null || it.accountId != senderAccount) }
        // Old radios may still send by name. Preserve legacy-only routing but
        // never allow an ambiguous nickname to select a registered account.
        if (recipientId == null && matched.any { !it.legacyIdentity } &&
            matched.map { it.accountId ?: it.id }.distinct().size > 1) return emptyList()
        return matched.groupBy { it.deviceClass!! }
            .map { (kind, members) -> DeliverySlot(kind.name, members.map { it.id }.toSet()) }
            .sortedBy { it.key }
    }
}
