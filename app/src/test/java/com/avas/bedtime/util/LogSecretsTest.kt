package com.avas.bedtime.util

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogSecretsTest {

    // ---- runtime redaction ----------------------------------------------------------

    private fun fakeToken() = UUID.randomUUID().toString().replace("-", "").take(20)
    private fun fakeWebhook() =
        "https://discord.com/api/webhooks/${(100000000000L..999999999999L).random()}/${fakeToken()}_-Zz"

    @Test
    fun plexTokenIsRedactedFromHeadersAndQueries() {
        val t = fakeToken()
        listOf(
            "X-Plex-Token: $t",
            "X-Plex-Token=$t",
            "GET /library/sections?X-Plex-Token=$t&x=1",
            "http://192.168.1.20:32400/identity?foo=1&token=$t",
            "unexpected end of stream on http://h/?X-Plex-Token=$t"
        ).forEach { line ->
            val out = SafeLog.redact(line)
            assertFalse("leaked in: $out", out.contains(t))
            assertTrue(out.contains("[redacted]"))
        }
    }

    @Test
    fun discordWebhookIsRedacted() {
        val hook = fakeWebhook()
        val token = hook.substringAfterLast('/')
        val out = SafeLog.redact("Discord webhook failed for $hook (attempt 1)")
        assertFalse(out.contains(token))
        assertFalse(out.contains(hook))
        assertTrue(out.contains("(attempt 1)"))
    }

    @Test
    fun ordinaryTextIsUntouched() {
        val text = "Playback error: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED on track 3"
        assertEquals(text, SafeLog.redact(text))
        assertEquals("", SafeLog.redact(null))
    }

    // ---- static scan: no Log call may interpolate a secret --------------------------

    private val forbiddenIdentifiers = Regex(
        "\\b(plexToken|serverAccessToken|pmsToken|authToken|accessToken|token|" +
            "discordWebhookUrl|webhookUrl|webhook|password|secret|url|uri)\\b"
    )

    private fun projectDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "src/main").isDirectory) return dir
            if (File(dir, "app/src/main").isDirectory) return File(dir, "app")
            dir = dir.parentFile
        }
        error("could not locate the app module")
    }

    private data class LogCall(val file: File, val line: Int, val callee: String, val args: String)

    private fun sources(): List<File> {
        val app = projectDir()
        return listOf("src/main/java", "src/debug/java")
            .map { File(app, it) }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    }

    private val callStart = Regex("\\b(?<!Safe)(Log\\.[vdiwe]|SafeLog\\.[we])\\(")

    private fun extractCalls(file: File): List<LogCall> {
        val text = file.readText()
        val out = mutableListOf<LogCall>()
        for (m in callStart.findAll(text)) {
            var depth = 1
            var i = m.range.last + 1
            var inString = false
            var inRaw = false
            while (i < text.length && depth > 0) {
                val c = text[i]
                when {
                    inRaw -> if (text.startsWith("\"\"\"", i)) { inRaw = false; i += 2 }
                    inString -> when (c) {
                        '\\' -> i++
                        '"' -> inString = false
                    }
                    text.startsWith("\"\"\"", i) -> { inRaw = true; i += 2 }
                    c == '"' -> inString = true
                    c == '(' -> depth++
                    c == ')' -> depth--
                }
                i++
            }
            val args = text.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
            val line = text.substring(0, m.range.first).count { it == '\n' } + 1
            out += LogCall(file, line, m.groupValues[1], args)
        }
        return out
    }

    /** Code outside string literals plus the expressions inside "${...}" / "$name" templates. */
    private fun codeParts(args: String): String {
        val code = StringBuilder()
        var i = 0
        var inString = false
        while (i < args.length) {
            val c = args[i]
            if (!inString) {
                if (c == '"') inString = true else code.append(c)
            } else {
                when {
                    c == '\\' -> i++
                    c == '"' -> inString = false
                    c == '$' && i + 1 < args.length && args[i + 1] == '{' -> {
                        var depth = 1
                        var j = i + 2
                        while (j < args.length && depth > 0) {
                            if (args[j] == '{') depth++ else if (args[j] == '}') depth--
                            j++
                        }
                        code.append(' ').append(args, i + 2, (j - 1).coerceAtLeast(i + 2)).append(' ')
                        i = j - 1
                    }
                    c == '$' && i + 1 < args.length && (args[i + 1].isLetter() || args[i + 1] == '_') -> {
                        var j = i + 1
                        while (j < args.length && (args[j].isLetterOrDigit() || args[j] == '_')) j++
                        code.append(' ').append(args, i + 1, j).append(' ')
                        i = j - 1
                    }
                }
            }
            i++
        }
        return code.toString()
    }

    private fun topLevelArgCount(args: String): Int {
        var depth = 0
        var count = 1
        var inString = false
        var i = 0
        while (i < args.length) {
            val c = args[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) count++
            }
            i++
        }
        return count
    }

    @Test
    fun scannerFindsTheCallsItIsSupposedToPolice() {
        val total = sources().flatMap { extractCalls(it) }
        assertTrue("expected many Log calls, found ${total.size}", total.size > 40)
    }

    @Test
    fun noLogCallInterpolatesATokenWebhookOrUrl() {
        val offenders = sources().flatMap { extractCalls(it) }.filter { call ->
            forbiddenIdentifiers.containsMatchIn(codeParts(call.args).replace(Regex("\\bTAG\\b"), ""))
        }
        assertTrue(
            "Log calls must not interpolate secrets:\n" +
                offenders.joinToString("\n") { "${it.file.name}:${it.line} ${it.callee}(${it.args.take(90)})" },
            offenders.isEmpty()
        )
    }

    @Test
    fun networkFilesNeverLogExceptionsThroughRawLog() {
        val networkFile = { f: File ->
            val p = f.invariantSeparatorsPath
            p.contains("/avas/bedtime/plex/") || p.contains("/avas/bedtime/notify/") ||
                p.endsWith("/player/PlaylistPlayer.kt")
        }
        val offenders = sources().filter(networkFile).flatMap { extractCalls(it) }
            .filter { it.callee.startsWith("Log.") }
            .filter { call ->
                topLevelArgCount(call.args) > 2 ||
                    Regex("\\.(message|localizedMessage|stackTrace)\\b").containsMatchIn(codeParts(call.args))
            }
        assertTrue(
            "Use SafeLog for exceptions on Plex/Discord paths:\n" +
                offenders.joinToString("\n") { "${it.file.name}:${it.line} ${it.callee}(${it.args.take(90)})" },
            offenders.isEmpty()
        )
    }
}
