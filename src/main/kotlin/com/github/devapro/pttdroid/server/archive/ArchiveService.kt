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

internal class ArchiveService(private val config: ServerConfig) : AutoCloseable {
    private val log = LoggerFactory.getLogger("Archive")
    private val root = Path.of(config.archiveDataDir).toAbsolutePath().normalize()
    private val audio = root.resolve("audio")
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
    }

    fun path(r: ArchiveRecord): Path {
        require(UUID.fromString(r.id).toString() == r.id)
        return audio.resolve(r.id + if(r.codec=="opus") ".opus" else ".wav")
    }
    private fun part(r: ArchiveRecord) = path(r).resolveSibling(path(r).fileName.toString()+".part")
    private fun reserve(n: Long): Boolean {
        while(true) {
            val old = used.get()
            if(n > config.archiveMaxBytes - old) return false
            if(used.compareAndSet(old,old+n)) return true
        }
    }
    fun begin(tenant: String, tenantName: String, channel: Int, channelName: String, sender: PttSession, codec: String, peers: List<PttSession>): ArchiveCapture? {
        if (!accepting.get()) return null
        if (used.get() >= config.archiveMaxBytes) { failures.incrementAndGet(); return null }
        if (active.incrementAndGet() > 96) { active.decrementAndGet(); failures.incrementAndGet(); return null }
        val now = System.currentTimeMillis()
        val r = ArchiveRecord(UUID.randomUUID().toString(),now,tenantId=tenant,tenantName=tenantName,channelId=channel,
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

    fun stats(): ArchiveStats {
        val (count,duration,bytes)=db.totals()
        return ArchiveStats(count,duration,bytes,active.get(),failures.get(),config.archiveMaxBytes,Files.getFileStore(root).usableSpace)
    }
    @Synchronized fun delete(id: String): Boolean {
        val r=db.get(id) ?: return false
        if(r.status=="writing") return false
        db.save(r.copy(status="deleting"))
        val file=path(r)
        val size=if(Files.exists(file)) Files.size(file) else 0L
        Files.deleteIfExists(file); Files.deleteIfExists(part(r))
        used.addAndGet(-size)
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
