package com.avas.bedtime.notify

import java.util.UUID
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscordWebhookValidationTest {

    // Generated per run - never a real webhook.
    private val id = Random.nextLong(100_000_000_000L, 999_999_999_999L)
    private val secret = UUID.randomUUID().toString().replace("-", "") + "_-Ab"

    private fun valid(host: String = "discord.com") = "https://$host/api/webhooks/$id/$secret"

    @Test
    fun realWebhookShapesAreAccepted() {
        assertTrue(DiscordWebhookSender.isValidWebhookUrl(valid("discord.com")))
        assertTrue(DiscordWebhookSender.isValidWebhookUrl(valid("discordapp.com")))
        assertTrue(DiscordWebhookSender.isValidWebhookUrl(valid("DISCORD.COM")))
        assertTrue(DiscordWebhookSender.isValidWebhookUrl("  " + valid() + "  "))
        assertTrue(DiscordWebhookSender.isValidWebhookUrl("https://discord.com:443/api/webhooks/$id/$secret"))
    }

    @Test
    fun lookAlikeHostsAreRejected() {
        val bad = listOf(
            valid("discord.com.evil.example"),
            valid("evil.example"),
            valid("notdiscord.com"),
            valid("discord.com.evil"),
            valid("discord-com.example"),
            valid("xn--dscord-fxa.com"),
            "https://discord.com@evil.example/api/webhooks/$id/$secret",
            "https://evil.example@discord.com/api/webhooks/$id/$secret",
            "https://discord.com:444/api/webhooks/$id/$secret",
            "https://evil.example/https://discord.com/api/webhooks/$id/$secret",
            "https://evil.example/?u=discord.com/api/webhooks/$id/$secret",
            "https://discord.com.:8443/api/webhooks/$id/$secret"
        )
        bad.forEach { assertFalse("should reject $it", DiscordWebhookSender.isValidWebhookUrl(it)) }
    }

    @Test
    fun wrongSchemePathQueryOrFragmentIsRejected() {
        val bad = listOf(
            "http://discord.com/api/webhooks/$id/$secret",
            "ftp://discord.com/api/webhooks/$id/$secret",
            "https://discord.com/api/webhooks/$id/$secret?wait=true",
            "https://discord.com/api/webhooks/$id/$secret#frag",
            "https://discord.com/api/webhooks/not-a-number/$secret",
            "https://discord.com/api/webhooks/$id/",
            "https://discord.com/api/webhooks/$id",
            "https://discord.com/api/webhooks/$id/$secret/extra",
            "https://discord.com/api/v10/webhooks/$id/$secret",
            "https://discord.com/",
            "",
            "   ",
            "discord.com/api/webhooks/$id/$secret",
            "javascript:alert(1)"
        )
        bad.forEach { assertFalse("should reject $it", DiscordWebhookSender.isValidWebhookUrl(it)) }
    }
}
