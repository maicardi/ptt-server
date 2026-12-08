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
}
