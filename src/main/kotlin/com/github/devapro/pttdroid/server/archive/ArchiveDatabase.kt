package com.github.devapro.pttdroid.server.archive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.Connection

@Serializable internal data class ArchivePeer(
    val deviceId: String, val name: String, val receiveOnly: Boolean, val joinedAt: Long, val leftAt: Long? = null,
)
@Serializable internal data class ArchiveRecord(
    val id: String, val startedAt: Long, val endedAt: Long? = null,
    val tenantId: String, val tenantName: String, val channelId: Int, val channelName: String,
    val deviceId: String, val senderName: String, val codec: String, val durationMs: Long = 0,
    val sizeBytes: Long = 0, val status: String = "writing", val reason: String = "",
    val peers: List<ArchivePeer> = emptyList(),
    val kind:String="GROUP",val recipient:String?=null,
    // Live wall-clock interval differs from canonical encoded audio duration.
    val liveStartedAt:Long?=null,val liveEndedAt:Long?=null,
)
@Serializable internal data class ArchiveBrowser(val id: String, val name: String, val createdAt: Long, val lastAccess: Long)
@Serializable internal data class ArchiveFacet(val id: String, val name: String)
@Serializable internal data class ArchiveAudit(val at: Long, val browser: String, val action: String, val target: String)
@Serializable internal data class ArchivePage(val records: List<ArchiveRecord>, val total: Long)
@Serializable internal data class ArchiveStats(val recordings: Long, val audioMs: Long, val bytes: Long, val active: Int, val failures: Long, val maxBytes: Long, val freeBytes: Long)

internal class ArchiveDatabase(path: Path) : AutoCloseable {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath())
    init {
        db.createStatement().use { s ->
            s.execute("PRAGMA journal_mode=WAL")
            s.execute("PRAGMA synchronous=FULL")
            s.execute("PRAGMA busy_timeout=5000")
            s.execute("""CREATE TABLE IF NOT EXISTS recordings(id TEXT PRIMARY KEY, started INTEGER NOT NULL,
                tenant TEXT NOT NULL, channel INTEGER NOT NULL, sender TEXT NOT NULL, duration INTEGER NOT NULL,
                bytes INTEGER NOT NULL, status TEXT NOT NULL, metadata TEXT NOT NULL)""")
            s.execute("CREATE INDEX IF NOT EXISTS archive_date ON recordings(started DESC,id)")
            s.execute("CREATE INDEX IF NOT EXISTS archive_channel ON recordings(tenant,channel,started DESC)")
            s.execute("CREATE INDEX IF NOT EXISTS archive_sender ON recordings(sender,started DESC)")
            s.execute("CREATE TABLE IF NOT EXISTS browsers(id TEXT PRIMARY KEY, hash TEXT UNIQUE NOT NULL, name TEXT NOT NULL, created INTEGER NOT NULL, last INTEGER NOT NULL)")
            s.execute("CREATE TABLE IF NOT EXISTS audit(at INTEGER NOT NULL, browser TEXT NOT NULL, action TEXT NOT NULL, target TEXT NOT NULL)")
            s.execute("CREATE TABLE IF NOT EXISTS archive_deleted(id TEXT PRIMARY KEY)")
        }
    }

    @Synchronized fun save(r: ArchiveRecord) {
        db.prepareStatement("INSERT OR REPLACE INTO recordings VALUES(?,?,?,?,?,?,?,?,?)").use { q ->
            q.setString(1,r.id); q.setLong(2,r.startedAt); q.setString(3,r.tenantId); q.setInt(4,r.channelId)
            q.setString(5,r.senderName); q.setLong(6,r.durationMs); q.setLong(7,r.sizeBytes); q.setString(8,r.status)
            q.setString(9,json.encodeToString(ArchiveRecord.serializer(),r)); q.executeUpdate()
        }
    }
    @Synchronized fun get(id: String): ArchiveRecord? = db.prepareStatement("SELECT metadata FROM recordings WHERE id=?").use { q ->
        q.setString(1,id); q.executeQuery().use { if (it.next()) json.decodeFromString<ArchiveRecord>(it.getString(1)) else null }
    }
    @Synchronized fun remove(id: String) {
        db.prepareStatement("DELETE FROM recordings WHERE id=?").use { q -> q.setString(1,id); q.executeUpdate() }
    }
    @Synchronized fun tombstone(id:String) { db.prepareStatement("INSERT OR IGNORE INTO archive_deleted VALUES(?)").use { it.setString(1,id);it.executeUpdate() } }
    @Synchronized fun wasDeleted(id:String):Boolean = db.prepareStatement("SELECT 1 FROM archive_deleted WHERE id=?").use { it.setString(1,id);it.executeQuery().use { r->r.next() } }
    @Synchronized fun expired(kind:String,before:Long):List<String> = db.prepareStatement("SELECT id FROM recordings WHERE status NOT IN ('writing','deleting') AND coalesce(json_extract(metadata,'$.kind'),'GROUP')=? AND started<? LIMIT 100").use { q ->
        q.setString(1,kind);q.setLong(2,before);q.executeQuery().use { r->buildList { while(r.next()) add(r.getString(1)) } }
    }
    @Synchronized fun unfinished(): List<ArchiveRecord> = db.createStatement().use { s ->
        s.executeQuery("SELECT metadata FROM recordings WHERE status IN ('writing','deleting')").use { rs ->
            buildList { while (rs.next()) add(json.decodeFromString<ArchiveRecord>(rs.getString(1))) }
        }
    }
    @Synchronized fun search(filters: Map<String,String>, limit: Int, offset: Int): ArchivePage {
        val clauses = mutableListOf("status <> 'deleting'")
        val args = mutableListOf<Any>()
        fun exact(key: String, sql: String) { filters[key]?.takeIf { it.isNotBlank() }?.let { clauses.add(sql); args.add(it.take(128)) } }
        fun number(key: String, sql: String) { filters[key]?.toLongOrNull()?.let { clauses.add(sql); args.add(it) } }
        exact("kind","coalesce(json_extract(metadata,'$.kind'),'GROUP')=?")
        exact("recipient","instr(lower(coalesce(json_extract(metadata,'$.recipient'),'')),lower(?))>0")
        exact("tenant","tenant=?"); number("channel","channel=?")
        number("from","started>=?"); number("to","started<=?")
        number("min","duration>=?"); number("max","duration<=?")
        exact("sender","instr(lower(sender),lower(?))>0")
        exact("peer","EXISTS(SELECT 1 FROM json_each(metadata,'$.peers') p WHERE instr(lower(json_extract(p.value,'$.name')),lower(?))>0)")
        exact("q","instr(lower(metadata),lower(?))>0")
        val where = clauses.joinToString(" AND ")
        val sort = when(filters["sort"]) { "old" -> "started ASC"; "long" -> "duration DESC"; "short" -> "duration ASC"; else -> "started DESC" }
        fun bind(q: java.sql.PreparedStatement) { args.forEachIndexed { i,v -> q.setObject(i+1,v) } }
        val count = db.prepareStatement("SELECT count(*) FROM recordings WHERE "+where).use { q ->
            bind(q); q.executeQuery().use { it.next(); it.getLong(1) }
        }
        val rows = db.prepareStatement("SELECT metadata FROM recordings WHERE "+where+" ORDER BY "+sort+",id LIMIT ? OFFSET ?").use { q ->
            bind(q); q.setInt(args.size+1,limit); q.setInt(args.size+2,offset)
            q.executeQuery().use { rs -> buildList { while (rs.next()) add(json.decodeFromString<ArchiveRecord>(rs.getString(1))) } }
        }
        return ArchivePage(rows,count)
    }
    @Synchronized fun facets(): List<ArchiveFacet> = db.createStatement().use { s ->
        s.executeQuery("SELECT tenant,json_extract(metadata,'$.tenantName'),max(started) FROM recordings WHERE status <> 'deleting' GROUP BY tenant ORDER BY 2").use { r ->
            buildList { while(r.next()) add(ArchiveFacet(r.getString(1),r.getString(2))) }
        }
    }
    @Synchronized fun audits(): List<ArchiveAudit> = db.createStatement().use { s ->
        s.executeQuery("SELECT at,browser,action,target FROM audit ORDER BY rowid DESC LIMIT 200").use { r ->
            buildList { while(r.next()) add(ArchiveAudit(r.getLong(1),r.getString(2),r.getString(3),r.getString(4))) }
        }
    }
    @Synchronized fun renameBrowser(id: String, name: String) {
        db.prepareStatement("UPDATE browsers SET name=? WHERE id=?").use { q -> q.setString(1,name); q.setString(2,id); q.executeUpdate() }
    }
    @Synchronized fun totals(kind:String?=null): Triple<Long,Long,Long> = db.prepareStatement("SELECT count(*),coalesce(sum(duration),0),coalesce(sum(bytes),0) FROM recordings WHERE status NOT IN ('writing','deleting') AND (? IS NULL OR coalesce(json_extract(metadata,'$.kind'),'GROUP')=?)").use { q ->
        q.setString(1,kind);q.setString(2,kind);q.executeQuery().use { it.next(); Triple(it.getLong(1),it.getLong(2),it.getLong(3)) }
    }
    @Synchronized fun browser(hash: String): ArchiveBrowser? = db.prepareStatement("SELECT id,name,created,last FROM browsers WHERE hash=?").use { q ->
        q.setString(1,hash); q.executeQuery().use { if(it.next()) ArchiveBrowser(it.getString(1),it.getString(2),it.getLong(3),it.getLong(4)) else null }
    }
    @Synchronized fun browsers(): List<ArchiveBrowser> = db.createStatement().use { s ->
        s.executeQuery("SELECT id,name,created,last FROM browsers ORDER BY last DESC").use { r ->
            buildList { while(r.next()) add(ArchiveBrowser(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4))) }
        }
    }
    @Synchronized fun addBrowser(b: ArchiveBrowser, hash: String): Boolean {
        if (browsers().size >= 100) return false
        db.prepareStatement("INSERT INTO browsers VALUES(?,?,?,?,?)").use { q ->
            q.setString(1,b.id); q.setString(2,hash); q.setString(3,b.name); q.setLong(4,b.createdAt); q.setLong(5,b.lastAccess); q.executeUpdate()
        }
        return true
    }
    @Synchronized fun touch(id: String, now: Long) {
        db.prepareStatement("UPDATE browsers SET last=? WHERE id=?").use { q -> q.setLong(1,now); q.setString(2,id); q.executeUpdate() }
    }
    @Synchronized fun revoke(id: String) {
        db.prepareStatement("DELETE FROM browsers WHERE id=?").use { q -> q.setString(1,id); q.executeUpdate() }
    }
    @Synchronized fun audit(browser: String, action: String, target: String = "") {
        db.prepareStatement("INSERT INTO audit VALUES(?,?,?,?)").use { q ->
            q.setLong(1,System.currentTimeMillis()); q.setString(2,browser); q.setString(3,action); q.setString(4,target); q.executeUpdate()
        }
    }
    @Synchronized override fun close() { db.close() }
}
