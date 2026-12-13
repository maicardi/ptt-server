package com.github.devapro.pttdroid.server.routing

import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A durable personal identity, separate from the credentials of its radios. */
@Serializable
internal data class UserRecord(
    val id: String,
    val name: String,
    val memberships: List<Membership>,
    val maxDevices: Int? = 3,
    val selfPair: Boolean = true,
    val suspended: Boolean = false,
    val legacy: Boolean = false,
)

@Serializable
internal data class UserDeviceInfo(
    val id: String,
    val description: DeviceDescription? = null,
    val current: Boolean = false,
)

@Serializable
internal data class UserInfo(
    val user: UserRecord,
    val devices: List<UserDeviceInfo>,
)

@Serializable
internal data class UserMergeRequest(
    val sourceIds: List<String>,
    val name: String,
    val memberships: List<Membership>,
    val maxDevices: Int? = 3,
    val selfPair: Boolean = true,
    val suspended: Boolean = false,
)

internal class UserMergeConflict(val reason: String) : RuntimeException(reason)

@Serializable
internal data class UserActivationInvite(
    val id: String,
    val userId: String,
    val codeHash: String,
    val expiresAt: Long,
    val issuerDeviceId: String? = null,
    val issuerTenantId: String? = null,
)

@Serializable
internal data class IssuedUserInvite(val userId: String, val invite: IssuedInvite)

@Serializable
internal data class BrowserActivation(val kind: String, val token: String, val deviceId: String? = null) {
    override fun toString() = "BrowserActivation(kind=$kind, token=<redacted>)"
}

/** Short human-entered credentials are not device credentials. Use a server-keyed
 * verifier, so disclosure of tenants.json alone does not permit offline guesses.
 * The key is stable across restarts as long as the configured bootstrap key is.
 */
internal class ActivationCodes(serverSecret: String, private val random: SecureRandom = SecureRandom()) {
    private val key = SecretKeySpec(serverSecret.toByteArray(Charsets.UTF_8), "HmacSHA256")
    companion object {
        const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        const val LENGTH = 8
        const val VALIDITY_MS = 86_400_000L

        fun normalize(raw: String): String? {
            if (raw.length > 32 || raw.any { it.code > 127 }) return null
            val code = raw.filterNot { it == '-' || it == ' ' || it == '\t' }.uppercase(Locale.ROOT)
            return code.takeIf { it.length == LENGTH && it.all { c -> c in ALPHABET } }
        }
    }

    fun digest(normalized: String): String {
        require(normalize(normalized) == normalized)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return mac.doFinal(("wt-activation-v1:" + normalized).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun issue(occupied: Set<String>): Pair<String, String> {
        repeat(128) {
            val raw = buildString { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
            val hash = digest(raw)
            if (hash !in occupied) return raw to hash
        }
        throw TenantConflict()
    }
}

/** Called only under the authority lock. Both origin and global failed attempts
 * are bounded, including distributed guessing. No successes reset the global
 * counter; trusted callers cannot wash away other failures. Origin keys are
 * supplied by the transport, never an arbitrary client header.
 */
internal class ActivationThrottle(
    private val perOrigin: Int = 10,
    private val globalLimit: Int = 100,
    private val windowMs: Long = 60_000L,
) {
    private val failures = ArrayDeque<Pair<String, Long>>()

    private fun prune(now: Long) {
        while (failures.isNotEmpty() && now - failures.first().second >= windowMs) failures.removeFirst()
    }

    fun check(origin: String, now: Long) {
        prune(now)
        if (failures.size >= globalLimit || failures.count { it.first == origin } >= perOrigin) throw TenantDenied()
    }

    fun failure(origin: String, now: Long) {
        prune(now)
        if (failures.size < globalLimit) failures.addLast(origin to now)
    }
}
