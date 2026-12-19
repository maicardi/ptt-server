package com.github.devapro.pttdroid.server.archive

import com.github.devapro.pttdroid.server.ServerConfig
import com.github.devapro.pttdroid.server.domain.ArchiveCapture
import com.github.devapro.pttdroid.server.domain.PttSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

internal class ArchiveService(private val config: ServerConfig,val policy:com.github.devapro.pttdroid.server.RuntimePolicy=com.github.devapro.pttdroid.server.RuntimePolicy(config)) : AutoCloseable {
    private val log = LoggerFactory.getLogger("Archive")
    private val root = Path.of(config.archiveDataDir).toAbsolutePath().normalize()
    private val audio = root.resolve("audio")
    private val directAudio=root.resolve("direct-audio")
    private val directUsed=AtomicLong()
    val directEnabled get()=config.archiveDirectEnabled && config.archiveDirectUsersInformed
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accepting = AtomicBoolean(true)
    private val active = AtomicInteger()
    private val failures = AtomicLong()
    private val used = AtomicLong()
    private val captures = ConcurrentHashMap<String,Capture>()
    val db: ArchiveDatabase

    init {
        require(config.archiveUsersInformed) { "Archive requires users to be informed before activation" }
        Files.createDirectories(audio)
        Files.createDirectories(directAudio)
        db = ArchiveDatabase(root.resolve("archive.db"))
        for (r in db.unfinished()) {
            try {
                if (r.status == "deleting") { Files.deleteIfExists(path(r)); Files.deleteIfExists(part(r)); db.remove(r.id); continue }
                val source = if (Files.exists(path(r))) path(r) else part(r)
                if (!Files.exists(source)) { db.remove(r.id); continue }
                val duration = ArchiveAudio.recover(source,r.codec=="opus")
                if (duration == 0L) { Files.deleteIfExists(source); db.remove(r.id); continue }
                if (source != path(r)) Files.move(source,path(r),StandardCopyOption.ATOMIC_MOVE)
                db.save(r.copy(endedAt = r.startedAt + duration,durationMs=duration,sizeBytes=Files.size(path(r)),status="partial",reason="server_restart"))
            } catch (e: Exception) { failures.incrementAndGet(); log.error("Archive recovery failed for {}",r.id,e) }
        }
        used.set(Files.walk(audio).use { files -> files.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() })
        directUsed.set(Files.walk(directAudio).use { files -> files.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() })
    }

    fun path(r: ArchiveRecord): Path {
        require(UUID.fromString(r.id).toString() == r.id)
        return (if(r.kind=="DIRECT") directAudio else audio).resolve(r.id + if(r.codec=="opus") ".opus" else ".wav")
    }
    private fun part(r: ArchiveRecord) = path(r).resolveSibling(path(r).fileName.toString()+".part")
    private fun reserve(n: Long): Boolean {
        while(true) {
            val old = used.get()
            if(n > policy.current.archiveMaxBytes - old) return false
            if(used.compareAndSet(old,old+n)) return true
        }
    }
    fun begin(tenant: String, tenantName: String, channel: Int, channelName: String, sender: PttSession, codec: String, peers: List<PttSession>): ArchiveCapture? {
        if (!accepting.get()) return null
        if (used.get() >= policy.current.archiveMaxBytes) { failures.incrementAndGet(); return null }
        if (active.incrementAndGet() > 96) { active.decrementAndGet(); failures.incrementAndGet(); return null }
        val now = sender.archiveStartedAt ?: System.currentTimeMillis()
        val r = ArchiveRecord(sender.archiveDeliveryId ?: UUID.randomUUID().toString(),now,tenantId=tenant,tenantName=tenantName,channelId=channel,
            channelName=channelName,deviceId=sender.archiveDeviceId,senderName=sender.name,codec=codec)
        val c = Capture(r,sender.id,peers)
        captures[r.id]=c
        scope.launch { try { write(c) } finally { captures.remove(r.id); active.decrementAndGet() } }
        return c
    }
    private inner class Capture(val record: ArchiveRecord, private val sender: String, initial: List<PttSession>) : ArchiveCapture {
        val queue = Channel<ByteArray>(128)
        val partial = AtomicBoolean()
        private val ended = AtomicBoolean()
        private val peers = LinkedHashMap<String,ArchivePeer>()
        val end = CompletableDeferred<ArchiveRecord>()
        init { initial.forEach { joinedAt(it,record.startedAt) } }
        private fun joinedAt(s: PttSession, at: Long) {
            if(s.id==sender) return
            if(peers.size>=2048) { partial.set(true); return }
            peers[s.id]=ArchivePeer(s.archiveDeviceId,s.name,s.receiveOnly,at)
        }
        val initialPeers = peers.values.toList()
        @Synchronized override fun joined(session: PttSession) { if(!ended.get()) joinedAt(session,System.currentTimeMillis()) }
        @Synchronized override fun left(session: PttSession) {
            if(!ended.get()) peers[session.id]?.let { peers[session.id]=it.copy(leftAt=System.currentTimeMillis()) }
        }
        override fun frame(payload: ByteArray) {
            if(!ended.get() && !queue.trySend(payload.copyOf()).isSuccess) partial.set(true)
        }
        @Synchronized override fun finish(reason: String) {
            if(!ended.compareAndSet(false,true)) return
            val now = System.currentTimeMillis()
            end.complete(record.copy(endedAt=now,reason=reason,peers=peers.values.map { it.copy(leftAt=it.leftAt ?: now) }))
            queue.close()
        }
    }

    private suspend fun write(c: Capture) {
        val r=c.record
        val temp=part(r)
        var writer: ArchiveAudio?=null
        var reserved=0L
        var duration=0L
        var failed=false
        try {
            db.save(r.copy(peers=c.initialPeers))
            var nextSpaceCheck=0L
            for (payload in c.queue) {
                if(failed) continue
                try {
                    val now=System.currentTimeMillis()
                    if(now>=nextSpaceCheck) {
                        nextSpaceCheck=now+1000
                        check(Files.getFileStore(root).usableSpace >= config.archiveMinFreeBytes + 1_000_000)
                    }
                    val budget=payload.size.toLong()+512
                    check(reserve(budget)) { "Archive quota reached" }
                    reserved+=budget
                    val w=writer ?: ArchiveAudio(temp,r.codec=="opus").also { writer=it }
                    if(!w.append(payload)) c.partial.set(true)
                    duration=w.durationMs
                    val actual=w.size
                    used.addAndGet(actual-reserved)
                    reserved=actual
                } catch(e: Exception) {
                    failed=true; c.partial.set(true); failures.incrementAndGet()
                    log.warn("Archive recording incomplete: {}",r.id,e)
                }
            }
            val end=c.end.await()
            writer?.close(); writer=null
            if(duration<=0 || !Files.exists(temp)) {
                Files.deleteIfExists(temp)
                used.addAndGet(-reserved)
                db.remove(r.id)
                return
            }
            Files.move(temp,path(r),StandardCopyOption.ATOMIC_MOVE)
            val bytes=Files.size(path(r))
            used.addAndGet(bytes-reserved)
            db.save(end.copy(durationMs=duration,sizeBytes=bytes,
                status=if(c.partial.get() || failed || end.reason=="server_shutdown") "partial" else if(end.reason=="release") "complete" else "interrupted"))
        } catch(e: Exception) {
            failures.incrementAndGet()
            log.error("Archive finalization failed: {}",r.id,e)
        } finally { runCatching { writer?.close() } }
    }

    /** Import the authoritative complete PCM after durable acceptance. The caller retries
     * only pending imports. An explicit archive deletion never reappears on retry.
     */
    @Synchronized fun importCanonical(record:ArchiveRecord,pcm:ByteArray):Boolean {
        require(record.kind in setOf("GROUP","DIRECT") && record.codec in setOf("pcm16le","opus"))
        if(record.kind=="DIRECT" && !directEnabled) return false
        if(captures.containsKey(record.id)) return false
        if(db.wasDeleted(record.id)) return true
        val old=db.get(record.id)
        if(old?.reason=="canonical_delivery" && Files.isRegularFile(path(old))) return true
        if(old!=null && (old.tenantId!=record.tenantId || old.deviceId!=record.deviceId || old.kind!=record.kind || old.codec!=record.codec)) return false
        val counter=if(record.kind=="DIRECT") directUsed else used
        val limit=if(record.kind=="DIRECT") policy.current.archiveDirectMaxBytes else policy.current.archiveMaxBytes
        val oldBytes=if(Files.isRegularFile(path(record))) Files.size(path(record)) else 0L
        val opus=record.codec=="opus"
        val bytes=if(opus) com.github.devapro.pttdroid.server.delivery.DeliveryAudio.oggBytes(pcm) else pcm.size.toLong()+44
        val extra=(bytes-oldBytes).coerceAtLeast(0)
        if(Files.getFileStore(root).usableSpace<config.archiveMinFreeBytes+bytes) return false
        while(true) {
            val current=counter.get()
            if(extra>limit-current) return false
            if(counter.compareAndSet(current,current+extra)) break
        }
        val tmp=path(record).resolveSibling(record.id+".canonical.tmp")
        var moved=false
        try {
            var duration=0L
            ArchiveAudio(tmp,opus).use { writer ->
                if(opus) for(packet in com.github.devapro.pttdroid.server.delivery.DeliveryAudio.packets(pcm)) check(writer.append(packet))
                else check(writer.append(pcm))
                duration=writer.durationMs
            }
            Files.move(tmp,path(record),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            moved=true
            counter.addAndGet(bytes-oldBytes-extra)
            db.save(record.copy(endedAt=record.startedAt+duration,durationMs=duration,sizeBytes=bytes,
                status="complete",reason="canonical_delivery",peers=old?.peers ?: record.peers,
                liveStartedAt=old?.liveStartedAt ?: old?.startedAt,liveEndedAt=old?.liveEndedAt ?: old?.endedAt))
            log.info("ARCHIVE CANONICAL | id={} | kind={} | duration_ms={} | bytes={}",record.id,record.kind,duration,bytes)
            return true
        } catch(e:Exception) {
            failures.incrementAndGet();log.error("Canonical archive import failed: {}",record.id,e);return false
        } finally {
            if(!moved) counter.addAndGet(-extra)
            Files.deleteIfExists(tmp)
        }
    }
    fun expire(now:Long) {
        for((kind,days) in listOf("GROUP" to policy.current.archiveGroupRetentionDays,"DIRECT" to policy.current.archiveDirectRetentionDays)) {
            if(days>0) db.expired(kind,now-days*86400000L).forEach { delete(it) }
        }
    }
    fun stats(kind:String?=null): ArchiveStats {
        val (count,duration,bytes)=db.totals(kind)
        val max=when(kind) { "GROUP"->policy.current.archiveMaxBytes;"DIRECT"->policy.current.archiveDirectMaxBytes;else->policy.current.archiveMaxBytes+policy.current.archiveDirectMaxBytes }
        return ArchiveStats(count,duration,bytes,if(kind=="DIRECT") 0 else active.get(),failures.get(),max,Files.getFileStore(root).usableSpace)
    }
    @Synchronized fun delete(id: String): Boolean {
        val r=db.get(id) ?: return false
        if(r.status=="writing" || captures.containsKey(id)) return false
        db.tombstone(id)
        db.save(r.copy(status="deleting"))
        val file=path(r)
        val size=if(Files.exists(file)) Files.size(file) else 0L
        Files.deleteIfExists(file); Files.deleteIfExists(part(r))
        (if(r.kind=="DIRECT") directUsed else used).addAndGet(-size)
        db.remove(id)
        return true
    }
    override fun close() {
        accepting.set(false)
        captures.values.forEach { it.finish("server_shutdown") }
        runBlocking { withTimeoutOrNull(4000) { while(active.get()>0) delay(25) } }
        scope.cancel()
        db.close()
    }
}
