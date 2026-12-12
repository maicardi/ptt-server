package com.github.devapro.pttdroid.server.delivery

import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.UUID
import kotlinx.serialization.Serializable

internal data class DeliveryMessage(
    val id: String, val tenantId: String, val senderId: String,
    val kind: DestinationKind, val destination: String, val createdAt: Long, val senderName: String? = null, val accessEpoch: Long? = null,
)
@Serializable internal data class PendingDelivery(val id: String, val slot: String, val createdAt: Long, val sha256: String, val bytes: Int, val senderId: String, val destination: String, val kind: String, val senderName: String? = null, val otherClassListened: Boolean = false, val accessEpoch: Long? = null, val codec: String = PCM_CODEC)
@Serializable internal data class SlotStatus(val slot: String, val deliveredBy: String?, val deliveredAt: Long?, val listenedAt: Long?)
@Serializable internal data class DeliveryStatus(val id: String, val expiresAt: Long, val slots: List<SlotStatus>)
@Serializable internal data class PendingDeviceOverview(val tenantId:String,val deviceId:String,val eligibleMessages:Long,val oldestCreatedAt:Long)
@Serializable internal data class DeliveryOverview(
    val messages:Long,val activeMessages:Long,val expiredMessages:Long,val audioBytes:Long,
    val pendingSlots:Long,val deliveredSlots:Long,val listenedSlots:Long,val expiredSlots:Long,
    val pendingDevices:List<PendingDeviceOverview>,
)
internal data class ArchiveWork(val record:com.github.devapro.pttdroid.server.archive.ArchiveRecord,val pcm:ByteArray)
internal enum class AcceptResult { ACCEPTED, ALREADY_ACCEPTED, CONFLICT, QUOTA_EXCEEDED }

/**
 * Independent transactional delivery storage. Canonical PCM or framed Opus, no live relay I/O.
 * One payload per message; candidate membership frozen on acceptance. All operations must
 * run on an IO dispatcher, after current authorization is checked by the eventual API.
 * No HTTP routes are exposed by this component.
 */
internal class DeliveryStore(
    path: Path,
    maxBytes: Long,
    retentionMs: Long = 7L * 24 * 60 * 60 * 1000,
    maxDurationMs: Long = 5L * 60 * 1000,
    private val policy:com.github.devapro.pttdroid.server.RuntimePolicy?=null,
) : AutoCloseable {
    init { require(maxBytes > 0 && retentionMs > 0 && maxDurationMs in 1000..3600000) }
    private val initialMaxBytes=maxBytes
    private val initialRetentionMs=retentionMs
    private val initialDurationMs=maxDurationMs
    private val maxBytes get()=policy?.current?.deliveryMaxBytes ?: initialMaxBytes
    private val retentionMs get()=policy?.current?.deliveryRetentionDays?.times(86400000L) ?: initialRetentionMs
    private val maxDurationMs get()=policy?.current?.deliveryMaxSeconds?.times(1000L) ?: initialDurationMs
    fun limits(config:com.github.devapro.pttdroid.server.ServerConfig)=policy?.current ?: com.github.devapro.pttdroid.server.RuntimePolicyValues.from(config)
    private val db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath())
    init {
        db.createStatement().use { s ->
            s.execute("PRAGMA journal_mode=WAL")
            s.execute("PRAGMA synchronous=FULL")
            s.execute("PRAGMA foreign_keys=ON")
            s.execute("PRAGMA busy_timeout=5000")
            s.execute("""CREATE TABLE IF NOT EXISTS messages(
                id TEXT PRIMARY KEY, tenant TEXT NOT NULL, sender TEXT NOT NULL,
                kind TEXT NOT NULL, destination TEXT NOT NULL, created INTEGER NOT NULL,
                accepted INTEGER NOT NULL, expires INTEGER NOT NULL, sha TEXT NOT NULL,
                bytes INTEGER NOT NULL, pcm BLOB, sender_name TEXT, access_epoch INTEGER)""")
            val hasSenderName = s.executeQuery("PRAGMA table_info(messages)").use { r ->
                var found = false
                while (r.next()) if (r.getString("name") == "sender_name") found = true
                found
            }
            if (!hasSenderName) s.execute("ALTER TABLE messages ADD COLUMN sender_name TEXT")
            fun hasColumn(table: String, column: String): Boolean = s.executeQuery("PRAGMA table_info($table)").use { r ->
                var found=false; while(r.next()) if(r.getString("name")==column) found=true; found
            }
            if(!hasColumn("messages","access_epoch")) s.execute("ALTER TABLE messages ADD COLUMN access_epoch INTEGER")
            // Separate BLOB prevents old binaries from ever treating compressed bytes as PCM.
            if(!hasColumn("messages","codec")) s.execute("ALTER TABLE messages ADD COLUMN codec TEXT NOT NULL DEFAULT 'pcm16le'")
            if(!hasColumn("messages","opus")) s.execute("ALTER TABLE messages ADD COLUMN opus BLOB")
            if(!hasColumn("messages","legacy_sha")) s.execute("ALTER TABLE messages ADD COLUMN legacy_sha TEXT")
            if(!hasColumn("messages","legacy_bytes")) s.execute("ALTER TABLE messages ADD COLUMN legacy_bytes INTEGER")
            if(!hasColumn("messages","archive_metadata")) s.execute("ALTER TABLE messages ADD COLUMN archive_metadata TEXT")
            if(!hasColumn("messages","archive_retry_at")) s.execute("ALTER TABLE messages ADD COLUMN archive_retry_at INTEGER NOT NULL DEFAULT 0")
            s.execute("CREATE INDEX IF NOT EXISTS archive_pending ON messages(kind,accepted) WHERE archive_metadata IS NOT NULL")
            s.execute("""CREATE TABLE IF NOT EXISTS slots(
                message TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                slot TEXT NOT NULL, delivered_by TEXT, delivered_at INTEGER, listened_at INTEGER,
                PRIMARY KEY(message,slot))""")
            if(!hasColumn("slots","preferred_device")) s.execute("ALTER TABLE slots ADD COLUMN preferred_device TEXT")
            if(!hasColumn("slots","prefer_until")) s.execute("ALTER TABLE slots ADD COLUMN prefer_until INTEGER NOT NULL DEFAULT 0")
            s.execute("""CREATE TABLE IF NOT EXISTS candidates(
                message TEXT NOT NULL, slot TEXT NOT NULL, device TEXT NOT NULL,
                PRIMARY KEY(message,slot,device),
                FOREIGN KEY(message,slot) REFERENCES slots(message,slot) ON DELETE CASCADE)""")
            s.execute("CREATE INDEX IF NOT EXISTS pending_device ON candidates(device,message)")
            s.execute("""CREATE TABLE IF NOT EXISTS direct_starts(
                id TEXT PRIMARY KEY, tenant TEXT NOT NULL, sender TEXT NOT NULL,
                destination TEXT NOT NULL, created INTEGER NOT NULL, expires INTEGER NOT NULL,
                slots TEXT NOT NULL)""")
            s.execute("""CREATE TABLE IF NOT EXISTS direct_preview_preferences(
                message TEXT NOT NULL REFERENCES direct_starts(id) ON DELETE CASCADE,
                slot TEXT NOT NULL, device TEXT NOT NULL, PRIMARY KEY(message,slot))""")
            s.execute("""CREATE TABLE IF NOT EXISTS group_presence(
                session TEXT PRIMARY KEY, tenant TEXT NOT NULL, channel INTEGER NOT NULL,
                device TEXT NOT NULL, nickname TEXT NOT NULL, receive_only INTEGER NOT NULL,
                ignore_same_name INTEGER NOT NULL, joined INTEGER NOT NULL, last_seen INTEGER NOT NULL,
                left_at INTEGER, withdrawn_at INTEGER, access_epoch INTEGER)""")
            if(!hasColumn("group_presence","access_epoch")) s.execute("ALTER TABLE group_presence ADD COLUMN access_epoch INTEGER")
            s.execute("CREATE INDEX IF NOT EXISTS group_presence_lookup ON group_presence(tenant,channel,joined)")
            // Open rows left by a process crash get grace only from their last durable heartbeat.
            s.execute("UPDATE group_presence SET left_at=last_seen WHERE left_at IS NULL")
        }
    }

    private fun <T> transaction(block: () -> T): T {
        db.autoCommit = false
        try { val result = block(); db.commit(); return result }
        catch (e: Throwable) { db.rollback(); throw e }
        finally { db.autoCommit = true }
    }
    private fun digest(pcm: ByteArray) = MessageDigest.getInstance("SHA-256").digest(pcm)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Freeze eligible identities before any preview leaves the relay. The reservation is
     * independent of live sockets, survives restart, and never constitutes an audio ACK.
     */
    @Synchronized fun reserveDirect(message:DeliveryMessage,slots:List<DeliverySlot>,now:Long):Boolean = transaction {
        require(message.kind==DestinationKind.DIRECT && UUID.fromString(message.id).toString()==message.id)
        require(slots.isNotEmpty() && slots.size<=2 && slots.all { it.key in setOf("MOBILE","DESKTOP") && it.candidates.isNotEmpty() && message.senderId !in it.candidates })
        require(message.createdAt in (now-300000).coerceAtLeast(0)..now+300000)
        val already=db.prepareStatement("SELECT 1 FROM messages WHERE id=? UNION SELECT 1 FROM direct_starts WHERE id=?").use { q ->
            q.setString(1,message.id);q.setString(2,message.id);q.executeQuery().use {it.next()}
        }
        if(already) return@transaction false
        val count=db.prepareStatement("SELECT count(*) FROM direct_starts WHERE sender=? AND expires>?").use { q ->
            q.setString(1,message.senderId);q.setLong(2,now);q.executeQuery().use {it.next();it.getInt(1)}
        }
        if(count>=128) return@transaction false
        db.prepareStatement("INSERT INTO direct_starts VALUES(?,?,?,?,?,?,?)").use {q->
            q.setString(1,message.id);q.setString(2,message.tenantId);q.setString(3,message.senderId);q.setString(4,message.destination)
            q.setLong(5,message.createdAt);q.setLong(6,now+retentionMs)
            q.setString(7,kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(DeliverySlot.serializer()),slots));q.executeUpdate()==1
        }
    }

    @Synchronized fun hasDirectReservation(id:String):Boolean = db.prepareStatement("SELECT 1 FROM direct_starts WHERE id=?").use {q->q.setString(1,id);q.executeQuery().use {it.next()}}

    /** An offered live preview gives its device a short opportunity to persist and ACK.
     * This is neither delivery nor playback. A lost/revoked device cannot block the slot
     * indefinitely; all original candidates become eligible after the preference window.
     * Called under the same authorization lock as start and upload.
     */
    @Synchronized fun preferDirectPreview(message:DeliveryMessage,preferred:Map<String,String>,now:Long) = transaction {
        val reserved=reservedSlots(message,now) ?: return@transaction
        val valid=reserved.associateBy { it.key }
        db.prepareStatement("INSERT OR IGNORE INTO direct_preview_preferences VALUES(?,?,?)").use { q ->
            for((slot,device) in preferred) {
                if(device !in valid[slot]?.candidates.orEmpty()) continue
                q.setString(1,message.id);q.setString(2,slot);q.setString(3,device);q.addBatch()
            }
            q.executeBatch()
        }
        Unit
    }

    /** Null means an offline-origin message; a mismatched reservation is a conflict. */
    private fun reservedSlots(message:DeliveryMessage,now:Long):List<DeliverySlot>? =
        db.prepareStatement("SELECT tenant,sender,destination,created,expires,slots FROM direct_starts WHERE id=?").use {q->
            q.setString(1,message.id)
            q.executeQuery().use {r->
                if(!r.next()) null else {
                    require(message.kind==DestinationKind.DIRECT && r.getString(1)==message.tenantId && r.getString(2)==message.senderId &&
                        r.getString(3)==message.destination && r.getLong(4)==message.createdAt && r.getLong(5)>now) {"Direct reservation mismatch or expired"}
                    kotlinx.serialization.json.Json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(DeliverySlot.serializer()),r.getString(6))
                }
            }
        }

    @Synchronized fun accept(message: DeliveryMessage, pcm: ByteArray, slots: List<DeliverySlot>, now: Long, archiveRecord:com.github.devapro.pttdroid.server.archive.ArchiveRecord?=null, codec:String=PCM_CODEC): AcceptResult {
        require(UUID.fromString(message.id).toString() == message.id)
        require(message.tenantId.isNotBlank() && message.senderId.isNotBlank() && message.destination.isNotBlank())
        require(codec in setOf(PCM_CODEC,OPUS_CODEC) && pcm.isNotEmpty() && pcm.size.toLong() <= maxDurationMs * 32)
        require(slots.size <= 2048 && slots.map { it.key }.distinct().size == slots.size)
        require(slots.all { it.key.isNotBlank() && it.candidates.isNotEmpty() && it.candidates.size <= 2048 && message.senderId !in it.candidates })
        require(now >= 0 && now <= Long.MAX_VALUE - retentionMs)
        val hash = digest(pcm)
        return transaction {
            val existing = db.prepareStatement("SELECT tenant,sender,kind,destination,created,sha,codec FROM messages WHERE id=?").use { q ->
                q.setString(1,message.id)
                q.executeQuery().use { r ->
                    if (!r.next()) null else if (r.getString(1)==message.tenantId && r.getString(2)==message.senderId &&
                        r.getString(3)==message.kind.name && r.getString(4)==message.destination && r.getLong(5)==message.createdAt &&
                        r.getString(6)==hash && r.getString(7)==codec) AcceptResult.ALREADY_ACCEPTED else AcceptResult.CONFLICT
                }
            }
            if (existing != null) return@transaction existing
            val audio=DeliveryAudio.inspect(pcm,codec,maxDurationMs)
            val fixed=try { reservedSlots(message,now) } catch(_:IllegalArgumentException) { return@transaction AcceptResult.CONFLICT }
            val effectiveSlots=fixed ?: slots
            if(message.kind==DestinationKind.DIRECT && effectiveSlots.isEmpty()) return@transaction AcceptResult.CONFLICT
            val used = db.createStatement().use { s -> s.executeQuery("SELECT coalesce(sum(bytes),0) FROM messages WHERE (pcm IS NOT NULL OR opus IS NOT NULL)").use { r -> r.next(); r.getLong(1) } }
            if (pcm.size.toLong() > maxBytes - used) return@transaction AcceptResult.QUOTA_EXCEEDED
            db.prepareStatement("INSERT INTO messages(id,tenant,sender,kind,destination,created,accepted,expires,sha,bytes,pcm,sender_name,access_epoch,codec,opus,legacy_sha,legacy_bytes) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use { q ->
                q.setString(1,message.id); q.setString(2,message.tenantId); q.setString(3,message.senderId)
                q.setString(4,message.kind.name); q.setString(5,message.destination); q.setLong(6,message.createdAt)
                q.setLong(7,now); q.setLong(8,now+retentionMs); q.setString(9,hash); q.setInt(10,pcm.size)
                q.setBytes(11,pcm.takeIf { codec==PCM_CODEC }); q.setString(12,message.senderName); if(message.accessEpoch==null) q.setNull(13,java.sql.Types.BIGINT) else q.setLong(13,message.accessEpoch)
                q.setString(14,codec); q.setBytes(15,pcm.takeIf { codec==OPUS_CODEC }); q.setString(16,audio.legacySha); q.setInt(17,audio.legacyBytes); q.executeUpdate()
            }
            if(archiveRecord!=null) {
                require(archiveRecord.id==message.id && archiveRecord.tenantId==message.tenantId && archiveRecord.deviceId==message.senderId && archiveRecord.kind==message.kind.name)
                db.prepareStatement("UPDATE messages SET archive_metadata=? WHERE id=?").use { q ->
                    q.setString(1,kotlinx.serialization.json.Json.encodeToString(com.github.devapro.pttdroid.server.archive.ArchiveRecord.serializer(),archiveRecord.copy(codec=codec)));q.setString(2,message.id);q.executeUpdate()
                }
            }
            for (slot in effectiveSlots) {
                db.prepareStatement("INSERT INTO slots(message,slot) VALUES(?,?)").use { q ->
                    q.setString(1,message.id); q.setString(2,slot.key); q.executeUpdate()
                }
                db.prepareStatement("INSERT INTO candidates VALUES(?,?,?)").use { q ->
                    for (device in slot.candidates) { q.setString(1,message.id); q.setString(2,slot.key); q.setString(3,device); q.addBatch() }
                    q.executeBatch()
                }
            }
            if(fixed!=null) {
                db.prepareStatement("""UPDATE slots SET preferred_device=(SELECT p.device FROM direct_preview_preferences p
                    WHERE p.message=slots.message AND p.slot=slots.slot), prefer_until=?
                    WHERE message=?""").use { q ->
                    q.setLong(1,now+30_000L);q.setString(2,message.id);q.executeUpdate()
                }
            }
            db.prepareStatement("DELETE FROM direct_starts WHERE id=?").use { q -> q.setString(1,message.id);q.executeUpdate() }
            AcceptResult.ACCEPTED
        }
    }

    @Synchronized fun pending(tenant: String, device: String, now: Long, limit: Int = 50, groupEpochs:Map<Int,Long>?=null, opus:Boolean=false): List<PendingDelivery> {
        val policy=if(groupEpochs==null) "" else " AND (m.kind='DIRECT'"+groupEpochs.keys.joinToString(""){" OR (m.destination=? AND m.access_epoch=? AND m.kind='GROUP')"}+")"
        return db.prepareStatement("""SELECT m.id,s.slot,m.created,${if(opus) "m.sha,m.bytes" else "coalesce(m.legacy_sha,m.sha),coalesce(m.legacy_bytes,m.bytes)"},m.sender,m.destination,m.kind,m.sender_name,
            CASE WHEN m.kind='DIRECT' THEN EXISTS(SELECT 1 FROM slots other WHERE other.message=m.id AND other.slot<>s.slot AND other.listened_at IS NOT NULL) ELSE 0 END,m.access_epoch,m.codec
            FROM messages m
            JOIN slots s ON s.message=m.id JOIN candidates c ON c.message=s.message AND c.slot=s.slot
            WHERE m.tenant=? AND c.device=? AND s.delivered_by IS NULL AND m.expires>? AND (m.pcm IS NOT NULL OR m.opus IS NOT NULL)
            AND (s.preferred_device IS NULL OR s.preferred_device=c.device OR s.prefer_until<=?)
            $policy ORDER BY m.created,m.id,s.slot LIMIT ?""").use { q ->
            q.setString(1,tenant); q.setString(2,device); q.setLong(3,now); q.setLong(4,now)
            var idx=5
            groupEpochs?.forEach { (channel,epoch)->q.setString(idx++,channel.toString());q.setLong(idx++,epoch) }
            q.setInt(idx,limit.coerceIn(1,100))
            q.executeQuery().use { r -> buildList { while(r.next()) add(PendingDelivery(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getInt(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getBoolean(10),r.getLong(11).let { if(r.wasNull()) null else it },if(opus) r.getString(12) else PCM_CODEC)) } }
        }
    }

    @Synchronized fun payload(tenant: String, device: String, id: String, slot: String, now: Long, opus:Boolean=false): ByteArray? =
        db.prepareStatement("""SELECT m.pcm,m.opus FROM messages m JOIN slots s ON s.message=m.id
            JOIN candidates c ON c.message=s.message AND c.slot=s.slot
            WHERE m.tenant=? AND c.device=? AND m.id=? AND s.slot=? AND s.delivered_by IS NULL AND m.expires>?
            AND (s.preferred_device IS NULL OR s.preferred_device=c.device OR s.prefer_until<=?)""").use { q ->
            q.setString(1,tenant); q.setString(2,device); q.setString(3,id); q.setString(4,slot); q.setLong(5,now); q.setLong(6,now)
            q.executeQuery().use { r -> if(r.next()) r.getBytes(1) ?: r.getBytes(2)?.let { if(opus) it else DeliveryAudio.legacyPcm(it) } else null }
        }

    /** Only the first successful ACK wins a slot; repeated ACK by that winner is idempotent. */
    @Synchronized fun acknowledge(tenant: String, device: String, id: String, slot: String, sha256: String, now: Long): Boolean =
        transaction {
            val eligible = db.prepareStatement("""SELECT s.delivered_by,m.expires FROM slots s
                JOIN messages m ON m.id=s.message JOIN candidates c ON c.message=s.message AND c.slot=s.slot
                WHERE m.tenant=? AND c.device=? AND m.id=? AND s.slot=? AND (m.sha=? OR m.legacy_sha=?)
                AND (s.delivered_by IS NOT NULL OR s.preferred_device IS NULL OR s.preferred_device=c.device OR s.prefer_until<=?)""").use { q ->
                q.setString(1,tenant); q.setString(2,device); q.setString(3,id); q.setString(4,slot); q.setString(5,sha256); q.setString(6,sha256); q.setLong(7,now)
                q.executeQuery().use { r -> if(r.next()) Pair(r.getString(1),r.getLong(2)) else null }
            } ?: return@transaction false
            if (eligible.first != null) return@transaction eligible.first == device
            if (eligible.second <= now) return@transaction false
            db.prepareStatement("UPDATE slots SET delivered_by=?,delivered_at=? WHERE message=? AND slot=? AND delivered_by IS NULL").use { q ->
                q.setString(1,device); q.setLong(2,now); q.setString(3,id); q.setString(4,slot); q.executeUpdate()==1
            }
        }

    @Synchronized fun listened(tenant: String, device: String, id: String, slot: String, now: Long): Boolean =
        db.prepareStatement("""UPDATE slots SET listened_at=coalesce(listened_at,?)
            WHERE message=? AND slot=? AND delivered_by=? AND EXISTS(SELECT 1 FROM messages WHERE id=? AND tenant=?)""").use { q ->
            q.setLong(1,now); q.setString(2,id); q.setString(3,slot); q.setString(4,device); q.setString(5,id); q.setString(6,tenant)
            q.executeUpdate()==1
        }

    /** Register a session only after authenticated channel admission. A new primary tuning
     * invalidates grace on the previous primary channel, without touching separate Multi-RX.
     */
    @Synchronized fun presenceJoin(session: String, tenant: String, channel: Int, device: String,
        nickname: String, receiveOnly: Boolean, ignoreSameName: Boolean, now: Long, accessEpoch: Long? = null) = transaction {
        if(!receiveOnly) db.prepareStatement("""UPDATE group_presence SET withdrawn_at=?
            WHERE device=? AND receive_only=0 AND withdrawn_at IS NULL AND (tenant<>? OR channel<>?)""").use { q ->
            q.setLong(1,now);q.setString(2,device);q.setString(3,tenant);q.setInt(4,channel);q.executeUpdate()
        }
        db.prepareStatement("""INSERT INTO group_presence(session,tenant,channel,device,nickname,receive_only,
            ignore_same_name,joined,last_seen,access_epoch) VALUES(?,?,?,?,?,?,?,?,?,?)""").use { q ->
            q.setString(1,session);q.setString(2,tenant);q.setInt(3,channel);q.setString(4,device);q.setString(5,nickname)
            q.setBoolean(6,receiveOnly);q.setBoolean(7,ignoreSameName);q.setLong(8,now);q.setLong(9,now);if(accessEpoch==null) q.setNull(10,java.sql.Types.BIGINT) else q.setLong(10,accessEpoch);q.executeUpdate()
        }
        Unit
    }

    @Synchronized fun presenceHeartbeat(sessions: List<String>, now: Long) {
        if(sessions.isEmpty()) return
        transaction {
            db.prepareStatement("UPDATE group_presence SET last_seen=max(last_seen,?) WHERE session=? AND left_at IS NULL").use { q ->
                for(id in sessions) { q.setLong(1,now);q.setString(2,id);q.addBatch() }
                q.executeBatch()
            }
        }
    }

    @Synchronized fun presenceLeave(session: String, now: Long, withdrawn: Boolean = false) {
        db.prepareStatement("""UPDATE group_presence SET left_at=coalesce(left_at,?),
            last_seen=CASE WHEN left_at IS NULL THEN max(last_seen,?) ELSE last_seen END,
            withdrawn_at=CASE WHEN ? THEN coalesce(withdrawn_at,?) ELSE withdrawn_at END WHERE session=?""").use { q ->
            q.setLong(1,now);q.setLong(2,now);q.setBoolean(3,withdrawn);q.setLong(4,now);q.setString(5,session);q.executeUpdate()
        }
    }

    @Synchronized fun presenceWithdraw(tenant: String, device: String, now: Long, receiveOnly: Boolean = false) {
        db.prepareStatement("""UPDATE group_presence SET withdrawn_at=?
            WHERE tenant=? AND device=? AND withdrawn_at IS NULL AND (?=0 OR receive_only=1)""").use { q ->
            q.setLong(1,now);q.setString(2,tenant);q.setString(3,device);q.setBoolean(4,receiveOnly);q.executeUpdate()
        }
    }

    /**
     * Explicit user withdrawal, keyed by an authenticated historical session. A delayed
     * request never withdraws a newer tuning. Messages already delivered, or recorded before
     * the withdrawal, are preserved. Pending group slots created during offline grace after
     * a deliberate departure are removed only if no other eligible tuning covers that instant.
     */
    @Synchronized fun withdrawSession(tenant: String, device: String, session: String,
        requestedAt: Long, now: Long, graceMs: Long): Boolean = transaction {
        require(requestedAt>=0 && now>=0 && graceMs>=0)
        val admission=db.prepareStatement("""SELECT channel,receive_only,joined FROM group_presence
            WHERE tenant=? AND device=? AND session=?""").use { q ->
            q.setString(1,tenant);q.setString(2,device);q.setString(3,session)
            q.executeQuery().use { r -> if(r.next()) Triple(r.getInt(1),r.getBoolean(2),r.getLong(3)) else null }
        } ?: return@transaction false
        val (channel,rx,joined)=admission
        val cutoff=requestedAt.coerceIn(joined,now.coerceAtLeast(joined))
        // Same-channel reconnects older than the nominated session are covered too. A
        // subsequent explicit reconnect, even before a queued retry arrives, stays subscribed.
        db.prepareStatement("""UPDATE group_presence SET withdrawn_at=CASE WHEN withdrawn_at IS NULL
            THEN ? ELSE min(withdrawn_at,?) END
            WHERE tenant=? AND device=? AND channel=? AND receive_only=? AND joined<=?
            AND (joined<? OR session=?)""").use { q ->
            q.setLong(1,cutoff);q.setLong(2,cutoff);q.setString(3,tenant);q.setString(4,device)
            q.setInt(5,channel);q.setBoolean(6,rx);q.setLong(7,joined);q.setLong(8,joined);q.setString(9,session)
            q.executeUpdate()
        }
        // A later successful admission may still qualify. Only remove this device's own
        // unacknowledged group slot when no eligible row remains; direct slots are untouched.
        db.prepareStatement("""DELETE FROM slots WHERE delivered_by IS NULL AND slot=?
            AND message IN (SELECT m.id FROM messages m WHERE m.tenant=? AND m.kind='GROUP'
            AND m.destination=? AND m.created>=?
            AND NOT EXISTS (SELECT 1 FROM group_presence p WHERE p.tenant=m.tenant
                AND p.channel=? AND p.device=? AND p.access_epoch=m.access_epoch
                AND p.joined<=m.created AND (p.withdrawn_at IS NULL OR p.withdrawn_at>m.created)
                AND (p.left_at IS NULL OR p.left_at>=m.created-?)))""").use { q ->
            q.setString(1,"device:"+device);q.setString(2,tenant);q.setString(3,channel.toString())
            q.setLong(4,cutoff);q.setInt(5,channel);q.setString(6,device);q.setLong(7,graceMs);q.executeUpdate()
        }
        true
    }

    /** Historical recipient lookup, not current socket presence. Authorization/PIN checks
     * at acceptance and download remain the responsibility of the eventual group API.
     */
    @Synchronized fun groupPresenceAt(tenant: String, channel: Int, at: Long, graceMs: Long, accessEpoch: Long? = null): List<RadioDevice> {
        require(at>=0 && graceMs>=0)
        return db.prepareStatement("""SELECT device,nickname,ignore_same_name,left_at FROM group_presence
            WHERE tenant=? AND channel=? AND joined<=? AND (withdrawn_at IS NULL OR withdrawn_at>?)
            AND (left_at IS NULL OR left_at>=?) AND (? IS NULL OR access_epoch=?) ORDER BY joined DESC""").use { q ->
            q.setString(1,tenant);q.setInt(2,channel);q.setLong(3,at);q.setLong(4,at);q.setLong(5,(at-graceMs).coerceAtLeast(0)); if(accessEpoch==null) {q.setNull(6,java.sql.Types.BIGINT);q.setNull(7,java.sql.Types.BIGINT)} else {q.setLong(6,accessEpoch);q.setLong(7,accessEpoch)}
            q.executeQuery().use { r -> buildList {
                while(r.next()) {
                    val left = r.getLong(4).let { if(r.wasNull()) null else it }
                    add(RadioDevice(r.getString(1),r.getString(2),null,minOf(at,left ?: at),true,r.getBoolean(3)))
                }
            }.distinctBy { it.id } }
        }
    }

    /** Sender must have previously been admitted as a primary radio under the current PIN policy.
     * No receiver grace limit for the sender; an explicit withdrawal or retune ends eligibility.
     */
    @Synchronized fun senderTunedAt(tenant: String, channel: Int, device: String, at: Long, epoch: Long): Boolean =
        db.prepareStatement("""SELECT 1 FROM group_presence WHERE tenant=? AND channel=? AND device=?
            AND receive_only=0 AND access_epoch=? AND joined<=? AND (withdrawn_at IS NULL OR withdrawn_at>?) LIMIT 1""").use { q ->
            q.setString(1,tenant);q.setInt(2,channel);q.setString(3,device);q.setLong(4,epoch);q.setLong(5,at);q.setLong(6,at)
            q.executeQuery().use { it.next() }
        }

    @Synchronized fun destinationPolicy(tenant: String, id: String): Pair<Int,Long?>? =
        db.prepareStatement("SELECT destination,access_epoch FROM messages WHERE tenant=? AND id=? AND kind='GROUP'").use { q ->
            q.setString(1,tenant);q.setString(2,id)
            q.executeQuery().use { r -> if(r.next()) {
                val channel=r.getString(1).toInt()
                val epoch=r.getLong(2).let { if(r.wasNull()) null else it }
                channel to epoch
            } else null }
        }

    /** Unheard direct messages only, deduplicated across device-class slots for each contact.
     * A message already listened to on any class is no longer waiting for that person.
     * Device counts retain the separate delivery/playback obligations. */
    @Synchronized fun directUnheard(tenant:String,now:Long):Map<String,Set<String>> =
        db.prepareStatement("""SELECT c.device,m.id FROM messages m JOIN slots s ON s.message=m.id
            JOIN candidates c ON c.message=s.message AND c.slot=s.slot
            WHERE m.tenant=? AND m.kind='DIRECT' AND m.expires>? AND s.listened_at IS NULL
            AND (s.delivered_by=c.device OR (s.delivered_by IS NULL AND (m.pcm IS NOT NULL OR m.opus IS NOT NULL)))
            AND NOT EXISTS(SELECT 1 FROM slots a WHERE a.message=m.id AND a.listened_at IS NOT NULL)
            """).use { q ->
            q.setString(1,tenant);q.setLong(2,now)
            q.executeQuery().use { rows ->
                val result=mutableMapOf<String,MutableSet<String>>()
                while(rows.next()) result.getOrPut(rows.getString(1)){mutableSetOf()}.add(rows.getString(2))
                result
            }
        }

    /** Recent group-radio activity for authorized contact-list presentation only. */
    @Synchronized fun recentPresence(tenant:String,since:Long):Map<String,Long> =
        db.prepareStatement("SELECT device,max(last_seen) FROM group_presence WHERE tenant=? AND last_seen>=? GROUP BY device").use { q ->
            q.setString(1,tenant);q.setLong(2,since)
            q.executeQuery().use { r -> buildMap { while(r.next()) put(r.getString(1),r.getLong(2)) } }
        }

    @Synchronized fun prunePresence(before: Long): Int =
        db.prepareStatement("DELETE FROM group_presence WHERE left_at IS NOT NULL AND left_at<?").use { q ->
            q.setLong(1,before);q.executeUpdate()
        }

    /** Administrative metadata only. Candidate counts may overlap for a direct slot. */
    @Synchronized fun overview(now:Long):DeliveryOverview {
        val totals=db.prepareStatement("""SELECT count(*),
            coalesce(sum(CASE WHEN expires>? AND (pcm IS NOT NULL OR opus IS NOT NULL) THEN 1 ELSE 0 END),0),
            coalesce(sum(CASE WHEN expires<=? THEN 1 ELSE 0 END),0),
            coalesce(sum(CASE WHEN (pcm IS NOT NULL OR opus IS NOT NULL) THEN bytes ELSE 0 END),0) FROM messages""").use { q ->
            q.setLong(1,now);q.setLong(2,now)
            q.executeQuery().use { r -> r.next();LongArray(4){r.getLong(it+1)} }
        }
        val slots=db.prepareStatement("""SELECT
            coalesce(sum(CASE WHEN s.delivered_by IS NULL AND m.expires>? AND (m.pcm IS NOT NULL OR m.opus IS NOT NULL) THEN 1 ELSE 0 END),0),
            coalesce(sum(CASE WHEN s.delivered_by IS NOT NULL THEN 1 ELSE 0 END),0),
            coalesce(sum(CASE WHEN s.listened_at IS NOT NULL THEN 1 ELSE 0 END),0),
            coalesce(sum(CASE WHEN s.delivered_by IS NULL AND m.expires<=? THEN 1 ELSE 0 END),0)
            FROM slots s JOIN messages m ON m.id=s.message""").use { q ->
            q.setLong(1,now);q.setLong(2,now)
            q.executeQuery().use { r -> r.next();LongArray(4){r.getLong(it+1)} }
        }
        val devices=db.prepareStatement("""SELECT m.tenant,c.device,count(DISTINCT m.id),min(m.created)
            FROM candidates c JOIN slots s ON s.message=c.message AND s.slot=c.slot
            JOIN messages m ON m.id=s.message
            WHERE s.delivered_by IS NULL AND m.expires>? AND (m.pcm IS NOT NULL OR m.opus IS NOT NULL)
            GROUP BY m.tenant,c.device ORDER BY min(m.created),m.tenant,c.device LIMIT 500""").use { q ->
            q.setLong(1,now)
            q.executeQuery().use { r -> buildList { while(r.next()) add(PendingDeviceOverview(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4))) } }
        }
        return DeliveryOverview(totals[0],totals[1],totals[2],totals[3],slots[0],slots[1],slots[2],slots[3],devices)
    }

    @Synchronized fun status(tenant: String, sender: String, id: String): DeliveryStatus? {
        val expires = db.prepareStatement("SELECT expires FROM messages WHERE tenant=? AND sender=? AND id=?").use { q ->
            q.setString(1,tenant); q.setString(2,sender); q.setString(3,id)
            q.executeQuery().use { r -> if(r.next()) r.getLong(1) else null }
        } ?: return null
        val rows = db.prepareStatement("SELECT slot,delivered_by,delivered_at,listened_at FROM slots WHERE message=? ORDER BY slot").use { q ->
            q.setString(1,id)
            q.executeQuery().use { r -> buildList {
                while(r.next()) {
                    val delivered = r.getLong(3).let { if(r.wasNull()) null else it }
                    val listened = r.getLong(4).let { if(r.wasNull()) null else it }
                    add(SlotStatus(r.getString(1),r.getString(2),delivered,listened))
                }
            } }
        }
        return DeliveryStatus(id,expires,rows)
    }

    /** Independent archive import journal, committed with the original delivery payload. */
    @Synchronized fun nextArchive(kind:DestinationKind,now:Long):ArchiveWork? = db.prepareStatement("SELECT archive_metadata,coalesce(pcm,opus) FROM messages WHERE kind=? AND archive_metadata IS NOT NULL AND (pcm IS NOT NULL OR opus IS NOT NULL) AND expires>? AND archive_retry_at<=? ORDER BY accepted,id LIMIT 1").use { q ->
        q.setString(1,kind.name);q.setLong(2,now);q.setLong(3,now);q.executeQuery().use { r -> if(r.next()) ArchiveWork(kotlinx.serialization.json.Json.decodeFromString(com.github.devapro.pttdroid.server.archive.ArchiveRecord.serializer(),r.getString(1)),r.getBytes(2)) else null }
    }
    @Synchronized fun archiveRetry(id:String,at:Long) { db.prepareStatement("UPDATE messages SET archive_retry_at=? WHERE id=?").use { q->q.setLong(1,at);q.setString(2,id);q.executeUpdate() } }
    @Synchronized fun archiveImported(id:String) { db.prepareStatement("UPDATE messages SET archive_metadata=NULL WHERE id=?").use { q->q.setString(1,id);q.executeUpdate() } }

    /** Retain metadata and deduplication tombstones; expired audio no longer occupies logical quota. */
    @Synchronized fun expireAudio(now: Long): Int {
        db.prepareStatement("DELETE FROM direct_starts WHERE expires<=?").use { q -> q.setLong(1,now);q.executeUpdate() }
        return db.prepareStatement("UPDATE messages SET pcm=NULL,opus=NULL WHERE expires<=? AND (pcm IS NOT NULL OR opus IS NOT NULL)").use { q ->
            q.setLong(1,now); q.executeUpdate()
        }
    }

    @Synchronized override fun close() { db.close() }
}
