package com.github.devapro.pttdroid.server.domain

import com.github.devapro.pttdroid.server.protocol.ErrorCodes
import com.github.devapro.pttdroid.server.protocol.Floor
import com.github.devapro.pttdroid.server.protocol.Welcome
import com.github.devapro.pttdroid.server.protocol.Peers
import com.github.devapro.pttdroid.server.protocol.ProtocolError
import io.ktor.websocket.Frame
import org.slf4j.LoggerFactory
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outcome of a talk-floor request, for logging by the caller. */
enum class FloorRequestResult { GRANTED, ALREADY_HELD_BY_SELF, BUSY }

/**
 * A single PTT channel: the set of sessions tuned to it, plus the talk floor.
 *
 * All mutation goes through [mutex]. Fan-out uses [PttSession.offer], which never suspends,
 * so broadcasting inside the lock cannot deadlock on a slow peer.
 */
class PttChannel(val id: Int, private val captureFactory: ((PttSession, String, List<PttSession>) -> ArchiveCapture?)? = null) {
    private var capture: ArchiveCapture? = null

    private val mutex = Mutex()
    private val sessions = LinkedHashMap<String, PttSession>()
    private var floorHolderId: String? = null
    private var floorEncoding = "pcm16le"
    private var streamId = 0
    private var deliveryId: String? = null
    private var deliveryStartedAtMs: Long? = null
    private val log = LoggerFactory.getLogger("PttAudio")
    private var burstStart = 0L
    private var burstBytes = 0L
    private var burstFrames = 0L
    private var burstPcmBytes = 0L
    private var burstName = ""

    private fun nextEncoding() = if (sessions.values.all { it.protocolVersion == 2 }) "opus" else "pcm16le"
    private fun codecLabel() = if (floorEncoding == "opus") "OPUS" else "PCM"
    private fun finishBurst(reason: String) {
        if (floorHolderId == null) return
        capture?.finish(reason)
        capture = null
        val finishedDeliveryId=deliveryId
        deliveryId=null
        deliveryStartedAtMs=null
        val elapsed = (System.nanoTime() - burstStart).coerceAtLeast(0L) / 1e9
        val audioSeconds = burstPcmBytes / 32000.0
        val kbps = if (audioSeconds > 0) burstBytes * 8 / audioSeconds / 1000 else 0.0
        log.info("TX END | CH {} | {} | {} | stream={} | duration_s={} | audio_s={} | packets={} | bytes={} | kbps={} | reason={} | delivery={}",
            id, burstName, codecLabel(), streamId, String.format(Locale.ROOT,"%.3f",elapsed), String.format(Locale.ROOT,"%.3f",audioSeconds), burstFrames, burstBytes, String.format(Locale.ROOT,"%.2f",kbps), reason,finishedDeliveryId)
    }

    suspend fun join(session: PttSession): Int = mutex.withLock {
        admitLocked(session)
        sessions.size
    }

    /**
     * Admits [session] only while the channel is below [capacity], and reports the new peer
     * count. Returns null when the channel is full.
     *
     * The check has to happen under the same lock as the insert: a capacity test outside it
     * lets a burst of simultaneous handshakes all read the same "not full yet" and pile in.
     */
    suspend fun tryJoin(session: PttSession, capacity: Int): Int? = mutex.withLock {
        if (sessions.size >= capacity) return@withLock null
        admitLocked(session)
        sessions.size
    }

    /**
     * Removes [sessionId]. If it held the floor, the floor is released and the remaining
     * peers are told. Returns the new peer count.
     */
    suspend fun leave(sessionId: String): Int = mutex.withLock {
        val removed = sessions.remove(sessionId) ?: return@withLock sessions.size
        capture?.left(removed)
        if (floorHolderId == sessionId) {
            finishBurst("disconnect")
            floorHolderId = null
            broadcastFloorLocked()
        }
        broadcastLocked(Peers(sessions.size, nextEncoding(), listenersLocked()))
        sessions.size
    }

    suspend fun requestFloor(sessionId: String): FloorRequestResult = mutex.withLock {
        val requester = sessions[sessionId] ?: return@withLock FloorRequestResult.BUSY
        if (requester.receiveOnly) {
            requester.send(ProtocolError("receive_only", "This connection is receive-only"))
            return@withLock FloorRequestResult.BUSY
        }
        val holder = floorHolderId
        when (holder) {
            null -> {
                // An old reliable sender persists PCM. New senders persist the same Opus
                // packets that they send live. A v1 listener still forces the existing PCM fallback.
                floorEncoding = if(requester.reliableGroup && !requester.reliableOpus) "pcm16le" else nextEncoding()
                deliveryId = if(requester.reliableGroup) java.util.UUID.randomUUID().toString() else null
                deliveryStartedAtMs = deliveryId?.let { System.currentTimeMillis() }
                streamId++
                floorHolderId = sessionId
                burstStart = System.nanoTime()
                burstBytes = 0; burstFrames = 0; burstPcmBytes = 0
                burstName = sessions[sessionId]?.name.orEmpty().replace(Regex("[\\r\\n\\t]"), " ")
                requester.archiveDeliveryId=deliveryId
                requester.archiveStartedAt=deliveryStartedAtMs
                try { capture = captureFactory?.invoke(requester, floorEncoding, sessions.values.toList()) }
                finally { requester.archiveDeliveryId=null;requester.archiveStartedAt=null }
                log.info("TX START | CH {} | {} | {} | stream={} | legacy_peers={} | delivery={}", id, burstName, codecLabel(), streamId, sessions.values.count { it.protocolVersion != 2 },deliveryId)
                broadcastFloorLocked()
                FloorRequestResult.GRANTED
            }
            sessionId -> {
                // Idempotent: re-state the floor to just this caller.
                sessions[sessionId]?.send(floorMessageFor(sessionId))
                FloorRequestResult.ALREADY_HELD_BY_SELF
            }
            else -> {
                sessions[sessionId]?.send(
                    ProtocolError(ErrorCodes.FLOOR_BUSY, "Channel $id is busy"),
                )
                FloorRequestResult.BUSY
            }
        }
    }

    /** Returns true when [sessionId] actually held the floor and it was released. */
    suspend fun releaseFloor(sessionId: String): Boolean = mutex.withLock {
        if (floorHolderId != sessionId) return@withLock false
        finishBurst("release")
        floorHolderId = null
        broadcastFloorLocked()
        true
    }

    /**
     * Relays an audio frame to every other session on this channel. Returns false when the
     * sender does not hold the floor, in which case nothing is relayed.
     *
     * Each peer gets its OWN [Frame.Binary] instance. Ktor's JVM [Frame] wraps its payload in a
     * `buffer: ByteBuffer` field created once per instance (`ByteBuffer.wrap(data)`), and that
     * field carries mutable read state (position/limit). Handing the SAME `Frame.Binary` to
     * every peer's outbound queue means every peer's writer coroutine — each running
     * concurrently, one per session — reads that one shared `ByteBuffer` while serializing to
     * its own socket, corrupting or truncating whichever write loses the race. This only shows
     * up at 3+ participants (2+ other peers racing), which is why a 2-user channel always
     * looked fine.
     *
     * No array copy is needed: [frame]'s `data` is a fresh `ByteArray` produced once per
     * inbound frame by Ktor's `WebSocketReader`/`SimpleFrameCollector` (never pooled or reused
     * across frames), and constructing a new `Frame.Binary` per peer gives each one its own
     * `ByteBuffer.wrap(data)` with an independent position/limit — reading through a
     * `ByteBuffer` never mutates the backing array. Sharing the payload array across the N new
     * instances is therefore safe and keeps this per-audio-frame path allocation-light (one
     * `Frame.Binary` per peer, no `ByteArray` copies).
     */
    suspend fun relayAudio(sessionId: String, frame: Frame.Binary, maxBytes: Int = 8192): Boolean = mutex.withLock {
        if (floorHolderId != sessionId) return@withLock false
        val payload = frame.data
        val opus = floorEncoding == "opus"
        if (payload.isEmpty() || payload.size > maxBytes ||
            (opus && payload.size > 1275) || (!opus && payload.size % 2 != 0)) {
            sessions[sessionId]?.let {
                if (it.shouldReportError()) it.send(ProtocolError(ErrorCodes.FRAME_TOO_LARGE, "Invalid audio payload for $floorEncoding"))
            }
            return@withLock true // handled, not a floor violation
        }
        capture?.frame(payload)
        burstBytes += payload.size.toLong()
        burstFrames++
        burstPcmBytes += if (opus) 1280L else payload.size.toLong()
        // Every v2 downlink packet identifies its codec and talk burst even if a control
        // message was evicted from a slow receiver's outbound queue.
        val header = byteArrayOf(
            if (opus) 1 else 0,
            (streamId ushr 24).toByte(), (streamId ushr 16).toByte(),
            (streamId ushr 8).toByte(), streamId.toByte(),
        )
        val tagged = header + payload
        for ((peerId, peer) in sessions) {
            if (peerId == sessionId) continue
            if (peer.ignoreSameName && peer.name.trim().equals(sessions[sessionId]?.name?.trim(), ignoreCase = true)) continue
            if (peer.protocolVersion == 2) peer.offer(Frame.Binary(frame.fin, tagged))
            else if (!opus) peer.offer(Frame.Binary(frame.fin, payload))
            // A legacy peer joining mid-Opus burst sees a busy floor, but receives
            // no compressed audio. It participates in PCM at the next floor grant.
        }
        true
    }

    suspend fun revokeAll() = mutex.withLock {
        finishBurst("revoke")
        val previous = sessions.values.toList()
        sessions.clear()
        floorHolderId = null
        previous.forEach { it.revoke() }
    }

    private fun listenersLocked() = sessions.values.map { it.name }.distinctBy { it.trim().lowercase() }.sortedBy { it.lowercase() }
    suspend fun listeners(): List<String> = mutex.withLock { listenersLocked() }

    suspend fun peerCount(): Int = mutex.withLock { sessions.size }

    suspend fun isEmpty(): Boolean = mutex.withLock { sessions.isEmpty() }

    suspend fun floorHolder(): String? = mutex.withLock { floorHolderId }

    // --- helpers; all require [mutex] to be held -----------------------------------------

    private fun admitLocked(session: PttSession) {
        sessions[session.id] = session
        capture?.joined(session)
        // Enqueue welcome and the current floor atomically before any audio can be relayed.
        session.send(Welcome(session.id, id, sessions.size, protocolVersion = session.protocolVersion, nextEncoding = nextEncoding(), listeners = listenersLocked()))
        if (floorHolderId != null) session.send(floorMessageFor(session.id))
        broadcastLocked(Peers(sessions.size, nextEncoding(), listenersLocked()), exceptId = session.id)
    }

    private fun floorMessageFor(recipientId: String): Floor {
        val holderId = floorHolderId
        return Floor(
            holderId = holderId,
            holderName = holderId?.let { sessions[it]?.name },
            isSelf = holderId != null && holderId == recipientId,
            encoding = if (holderId == null) nextEncoding() else floorEncoding,
            streamId = streamId,
            deliveryId = deliveryId,
            deliveryStartedAtMs = deliveryStartedAtMs,
        )
    }

    /** `isSelf` differs per recipient, so each session gets its own rendering. */
    private fun broadcastFloorLocked() {
        for ((recipientId, session) in sessions) {
            session.send(floorMessageFor(recipientId))
        }
    }

    /**
     * [exceptId] exists for the join case: the protocol promises `welcome` is the first thing
     * a client sees, and the joiner's own count is already in it. Sending them a `peers` from
     * inside their join would land ahead of the welcome and make that promise false.
     */
    private fun broadcastLocked(message: Peers, exceptId: String? = null) {
        for ((id, session) in sessions) {
            if (id != exceptId) session.send(message)
        }
    }
}
