package com.github.devapro.pttdroid.server.delivery

import java.nio.file.Files
import kotlin.test.*

class GroupPresenceTest {
    @Test fun graceUsesOriginalChannelAndExplicitWithdrawal() {
        val dir=Files.createTempDirectory("group-presence")
        try {
            DeliveryStore(dir.resolve("q.db"),100000).use { s ->
                s.presenceJoin("first","family",1,"phone","Marco",false,false,1000)
                s.presenceJoin("rx","family",1,"pc","Marco",true,false,1000)
                s.presenceLeave("first",2000)
                assertEquals(setOf("phone","pc"),s.groupPresenceAt("family",1,2000+900000,900000).map { it.id }.toSet())
                assertEquals(setOf("pc"),s.groupPresenceAt("family",1,2001+900000,900000).map { it.id }.toSet())
                s.presenceJoin("next","family",2,"phone","Marco",false,false,3000)
                assertEquals(setOf("phone","pc"),s.groupPresenceAt("family",1,2999,900000).map { it.id }.toSet())
                assertEquals(setOf("pc"),s.groupPresenceAt("family",1,3000,900000).map { it.id }.toSet())
                s.presenceWithdraw("family","pc",4000,true)
                assertTrue(s.groupPresenceAt("family",1,4000,900000).isEmpty())
                assertEquals(listOf("phone"),s.groupPresenceAt("family",2,4000,900000).map { it.id })
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun restartUsesLastDurableHeartbeat() {
        val dir=Files.createTempDirectory("group-restart")
        try {
            val path=dir.resolve("q.db")
            DeliveryStore(path,100000).use { s ->
                s.presenceJoin("session","family",1,"phone","Marco",false,false,1000)
                s.presenceHeartbeat(listOf("session"),2000)
            }
            DeliveryStore(path,100000).use { s ->
                assertEquals(1,s.groupPresenceAt("family",1,2100,100).size)
                assertTrue(s.groupPresenceAt("family",1,2101,100).isEmpty())
            }
        } finally { dir.toFile().deleteRecursively() }
    }
}
