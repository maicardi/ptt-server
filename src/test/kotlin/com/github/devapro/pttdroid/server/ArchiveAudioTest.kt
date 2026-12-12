package com.github.devapro.pttdroid.server

import com.github.devapro.pttdroid.server.archive.ArchiveAudio
import com.github.devapro.pttdroid.server.archive.ArchiveDatabase
import com.github.devapro.pttdroid.server.archive.ArchiveRecord
import com.github.devapro.pttdroid.server.archive.ArchivePeer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class ArchiveAudioTest {
    @Test fun wavAndRecovery() {
        val p=Files.createTempFile("archive-test",".wav")
        try {
            ArchiveAudio(p,false).use { w ->
                assertTrue(w.append(ByteArray(1280)))
                assertFalse(w.append(ByteArray(3)))
                assertEquals(40L,w.durationMs)
            }
            val b=Files.readAllBytes(p)
            assertEquals("RIFF",String(b,0,4))
            assertEquals(1280,ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
            Files.write(p,byteArrayOf(1),java.nio.file.StandardOpenOption.APPEND)
            assertEquals(40L,ArchiveAudio.recover(p,false))
            assertEquals(1324L,Files.size(p))
        } finally { Files.deleteIfExists(p) }
    }
    @Test fun oggPagesAndRecovery() {
        val p=Files.createTempFile("archive-test",".opus")
        try {
            ArchiveAudio(p,true).use { w ->
                // TOC config 2, one 40 ms SILK packet. Container test, not codec-decoding test.
                assertTrue(w.append(byteArrayOf(16,0,0)))
                assertFalse(w.append(byteArrayOf(0,0)))
                assertEquals(40L,w.durationMs)
            }
            val b=Files.readAllBytes(p)
            assertEquals("OggS",String(b,0,4))
            assertTrue(String(b,Charsets.ISO_8859_1).contains("OpusHead"))
            Files.write(p,byteArrayOf(1,2,3),java.nio.file.StandardOpenOption.APPEND)
            assertEquals(40L,ArchiveAudio.recover(p,true))
            assertEquals(b.size.toLong(),Files.size(p))
        } finally { Files.deleteIfExists(p) }
    }
    @Test fun metadataFilteringAndPersistence() {
        val root=Files.createTempDirectory("archive-index")
        try {
            val p=root.resolve("archive.db")
            val r=ArchiveRecord("r",1000,1040,"tenant","Family",1,"General","device","Sender","pcm16le",40,1324,"complete","release",listOf(ArchivePeer("peer","Listener",true,1000,1040)))
            ArchiveDatabase(p).use { db ->
                db.save(r)
                assertEquals(1L,db.search(mapOf("peer" to "listener"),50,0).total)
                assertEquals(0L,db.search(mapOf("tenant" to "other"),50,0).total)
            }
            ArchiveDatabase(p).use { db -> assertEquals(r,db.get("r")); db.remove("r"); assertEquals(0L,db.totals().first) }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun canonicalArchiveIndependentOfDeliveryAndDeletion() {
        val root=Files.createTempDirectory("canonical-test")
        try {
            val config=testConfig().copy(archiveDataDir=root.resolve("archive").toString(),archiveUsersInformed=true,
                archiveDirectEnabled=true,archiveDirectUsersInformed=true,archiveMinFreeBytes=0)
            val id=java.util.UUID.randomUUID().toString()
            val record=ArchiveRecord(id,1000,tenantId="tenant",tenantName="Family",channelId=0,
                channelName="",deviceId="sender",senderName="Sender",codec="pcm16le",kind="DIRECT",recipient="giulia")
            val message=com.github.devapro.pttdroid.server.delivery.DeliveryMessage(id,"tenant","sender",
                com.github.devapro.pttdroid.server.delivery.DestinationKind.DIRECT,"giulia",1000)
            val kind=com.github.devapro.pttdroid.server.delivery.DestinationKind.DIRECT
            val pcm=ByteArray(2560){1}
            val queue=root.resolve("delivery.db")
            com.github.devapro.pttdroid.server.delivery.DeliveryStore(queue,100000).use { d ->
                assertEquals(com.github.devapro.pttdroid.server.delivery.AcceptResult.ACCEPTED,d.accept(message,pcm,
                    listOf(com.github.devapro.pttdroid.server.delivery.DeliverySlot("MOBILE",setOf("phone"))),1000,record))
                d.archiveRetry(id,2000)
                assertEquals(null,d.nextArchive(kind,1999))
            }
            com.github.devapro.pttdroid.server.delivery.DeliveryStore(queue,100000).use { d ->
                com.github.devapro.pttdroid.server.archive.ArchiveService(config).use { archive ->
                    val work=d.nextArchive(kind,2000)!!
                    assertTrue(archive.importCanonical(work.record,work.pcm))
                    assertEquals(80L,archive.db.get(id)!!.durationMs)
                    assertEquals(1L,archive.stats("DIRECT").recordings)
                    assertEquals(0L,archive.stats("GROUP").recordings)
                    assertTrue(archive.delete(id))
                    assertTrue(archive.importCanonical(record,pcm))
                    assertEquals(null,archive.db.get(id))
                    d.archiveImported(id)
                    assertEquals(null,d.nextArchive(kind,2001))
                    assertEquals(id,d.pending("tenant","phone",2001).single().id)
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun runtimePolicySurvivesRestart() {
        val root=Files.createTempDirectory("policy-test")
        try {
            val path=root.resolve("policy.json")
            val config=testConfig()
            val policy=RuntimePolicy(config,path)
            val changed=policy.current.copy(deliveryRetentionDays=12,archiveDirectRetentionDays=45)
            policy.update(changed)
            assertEquals(changed,RuntimePolicy(config,path).current)
            kotlin.test.assertFailsWith<IllegalArgumentException>{policy.update(changed.copy(deliveryRetentionDays=0))}
            assertEquals(changed,RuntimePolicy(config,path).current)
        } finally {root.toFile().deleteRecursively()}
    }
}
