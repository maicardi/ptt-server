package com.github.devapro.pttdroid.server.delivery

import kotlin.test.*

class RecipientIdentityTest {
    @Test fun explicitIdentitySurvivesRenameAndDoesNotIncludeHomonyms() {
        val sender = RadioDevice("sender", "Giulia", DeviceClass.MOBILE, 0, true, accountId = "alice", legacyIdentity = false)
        val phone = RadioDevice("phone", "Marco nuovo", DeviceClass.MOBILE, 0, true, accountId = "marco", legacyIdentity = false)
        val desktop = RadioDevice("desktop", "Marco nuovo", DeviceClass.DESKTOP, 0, true, accountId = "marco", legacyIdentity = false)
        val stranger = RadioDevice("other", "Marco nuovo", DeviceClass.MOBILE, 0, true, accountId = "other", legacyIdentity = false)
        val own = RadioDevice("own", "Giulia", DeviceClass.DESKTOP, 0, true, accountId = "alice", legacyIdentity = false)
        val devices = listOf(sender, phone, desktop, stranger, own)
        val slots = RecipientPolicy.direct(devices, sender.id, "Marco", "marco")
        assertEquals(mapOf("MOBILE" to setOf("phone"), "DESKTOP" to setOf("desktop")), slots.associate { it.key to it.candidates })
        assertTrue(RecipientPolicy.direct(devices, sender.id, "Marco nuovo").isEmpty())
        assertTrue(RecipientPolicy.direct(devices, sender.id, "Giulia", "alice").isEmpty())
        assertEquals(setOf("other"), RecipientPolicy.direct(devices, sender.id, "Marco nuovo", "other").single().candidates)
    }
}
