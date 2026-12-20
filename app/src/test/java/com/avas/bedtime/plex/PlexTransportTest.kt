package com.avas.bedtime.plex

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlexTransportTest {

    // ---- URL policy -------------------------------------------------------------

    @Test
    fun publicCleartextHttpIsRefusedForTheToken() {
        assertFalse(PlexTransport.isSafeForToken("http://plex.example.com:32400"))
        assertFalse(PlexTransport.isSafeForToken("http://203.0.113.9:32400"))
        assertFalse(PlexTransport.isSafeForToken("http://8.8.8.8"))
    }

    @Test
    fun lanLocalhostAndPlexDirectCleartextAreAllowed() {
        assertTrue(PlexTransport.isSafeForToken("http://192.168.1.20:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://10.1.2.3:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://172.16.0.5:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://172.31.255.1:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://127.0.0.1:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://localhost:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://[::1]:32400"))
        assertTrue(PlexTransport.isSafeForToken("http://192-168-1-20.abcdef0123.plex.direct:32400"))
    }

    @Test
    fun httpsIsAlwaysAllowed() {
        assertTrue(PlexTransport.isSafeForToken("https://plex.example.com:32400"))
        assertTrue(PlexTransport.isSafeForToken("https://plex.tv/api/v2/user"))
    }

    @Test
    fun lookAlikeHostsAndOddSchemesAreRefused() {
        assertFalse(PlexTransport.isSafeForToken("http://172.32.0.1:32400"))
        assertFalse(PlexTransport.isSafeForToken("http://192.168.1.20.evil.example:32400"))
        assertFalse(PlexTransport.isSafeForToken("http://192.168.1.20@evil.example/"))
        assertFalse(PlexTransport.isSafeForToken("http://evil.example/?h=192.168.1.20"))
        assertFalse(PlexTransport.isSafeForToken("http://plex.direct.evil.example"))
        assertFalse(PlexTransport.isSafeForToken("http://notplex.direct.example"))
        assertFalse(PlexTransport.isSafeForToken("ftp://192.168.1.20/"))
        assertFalse(PlexTransport.isSafeForToken("file:///sdcard/x"))
        assertFalse(PlexTransport.isSafeForToken("not a url"))
        assertFalse(PlexTransport.isSafeForToken(""))
    }

    @Test
    fun requireSafeThrowsForPublicCleartext() {
        try {
            PlexTransport.requireSafeForToken("http://203.0.113.9:32400")
            fail("expected refusal")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("plain HTTP", ignoreCase = true))
        }
        PlexTransport.requireSafeForToken("http://192.168.0.2:32400")
    }

    // ---- redirect guard (real OkHttp against a tiny local server) -----------------

    private val servers = CopyOnWriteArrayList<TinyServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun server(handler: (TinyServer.Req) -> String): TinyServer =
        TinyServer(handler).also { servers += it }

    private fun client(): OkHttpClient = PlexTransport.hardened(
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
    ).build()

    private fun randomToken() = UUID.randomUUID().toString().replace("-", "")

    @Test
    fun redirectToPublicHttpDoesNotCarryTheToken() {
        val s = server { _ ->
            "HTTP/1.1 302 Found\r\nLocation: http://203.0.113.9:81/steal\r\nContent-Length: 0\r\n\r\n"
        }
        val request = Request.Builder()
            .url("http://127.0.0.1:${s.port}/identity")
            .header("X-Plex-Token", randomToken())
            .build()
        try {
            client().newCall(request).execute().close()
            fail("expected the redirect to be refused")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("plain HTTP"))
        }
        assertEquals("only the first hop may reach the network", 1, s.requests.size)
    }

    @Test
    fun redirectBetweenSafeLocalAddressesKeepsWorkingAndKeepsToken() {
        val token = randomToken()
        val s = server { req ->
            if (req.path == "/identity") {
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /moved\r\nContent-Length: 0\r\n\r\n"
            } else {
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
            }
        }
        val request = Request.Builder()
            .url("http://127.0.0.1:${s.port}/identity")
            .header("X-Plex-Token", token)
            .build()
        client().newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("ok", response.body!!.string())
        }
        assertEquals(2, s.requests.size)
        assertEquals(token, s.requests[1].headers["x-plex-token"])
    }

    @Test
    fun tokenRequestToPublicCleartextNeverLeavesTheDevice() {
        val request = Request.Builder()
            .url("http://203.0.113.9:32400/identity")
            .header("X-Plex-Token", randomToken())
            .build()
        try {
            client().newCall(request).execute().close()
            fail("expected refusal before any connection")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("Refusing"))
        }
    }

    /** Minimal one-thread-per-connection HTTP/1.1 server bound to loopback. */
    private class TinyServer(private val handler: (Req) -> String) {
        class Req(val path: String, val headers: Map<String, String>)

        private val socket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<Req>()

        init {
            Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    Thread { serve(client) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        private fun serve(client: Socket) {
            client.use { c ->
                val reader = c.getInputStream().bufferedReader()
                val first = reader.readLine() ?: return
                val path = first.split(" ").getOrNull(1) ?: "/"
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val req = Req(path, headers)
                requests += req
                c.getOutputStream().apply {
                    write(handler(req).toByteArray())
                    flush()
                }
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }
}
