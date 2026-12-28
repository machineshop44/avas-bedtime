package com.avas.bedtime.ui

import com.avas.bedtime.data.BedtimeSettings
import com.avas.bedtime.data.secretsChanged
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsDraftTest {

    @Test
    fun lateStorageEchoesDoNotOverwriteTyping() {
        val draft = SettingsDraft("")
        draft.edit("h")
        draft.edit("ht")
        draft.edit("htt")
        draft.syncStored("h")
        assertEquals("htt", draft.text)
    }

    @Test
    fun untouchedFieldPicksUpStoredValue() {
        val stored = UUID.randomUUID().toString()
        val draft = SettingsDraft("")
        draft.syncStored(stored)
        assertEquals(stored, draft.text)
    }

    @Test
    fun secretOnlyEditsAreDetected() {
        val base = BedtimeSettings()
        val value = UUID.randomUUID().toString()
        assertTrue(secretsChanged(base, base.copy(discordWebhookUrl = value)))
        assertTrue(secretsChanged(base, base.copy(plexToken = value)))
        assertTrue(secretsChanged(base, base.copy(serverAccessToken = value)))
        assertFalse(secretsChanged(base, base.copy(childName = "Test")))
    }
}
