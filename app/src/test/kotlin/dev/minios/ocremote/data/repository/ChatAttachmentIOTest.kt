package dev.minios.ocremote.data.repository

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ChatAttachmentIOTest {
    @Test
    fun followsExternalImageRedirectWithoutAuthorizationAndRejectsUserInfo() = runTest {
        val bytes = byteArrayOf(1, 2, 3)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val fixture = "http://127.0.0.1:${listener.localPort}"
            val peer = FutureTask<Unit> {
                for (path in listOf("/start", "/asset.png", "/credentials")) {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader()
                        assertEquals(path, input.readLine().split(' ')[1])
                        while (true) {
                            val header = input.readLine() ?: error("Missing HTTP header boundary")
                            if (header.isEmpty()) break
                            check(!header.startsWith("Authorization:", ignoreCase = true))
                        }
                        val next = when (path) {
                            "/start" -> "/asset.png"
                            "/credentials" -> fixture.replace("://", "://fixture:marker@") + "/asset.png"
                            else -> null
                        }
                        val headers = if (next != null) {
                            "HTTP/1.1 302 Found\r\nLocation: $next\r\nContent-Length: 0"
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${bytes.size}"
                        }
                        socket.getOutputStream().apply {
                            write("$headers\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            if (next == null) write(bytes)
                            flush()
                        }
                    }
                }
            }
            thread(isDaemon = true, name = "Markdown image fixture") { peer.run() }
            val image = requireNotNull(downloadMarkdownImage("$fixture/start"))
            assertArrayEquals(bytes, image.bytes)
            assertEquals("image/png", image.mime)
            assertEquals("asset.png", image.filename)
            assertNull(downloadMarkdownImage("$fixture/credentials"))
            assertNull(downloadMarkdownImage("file:///android_asset/image.png"))
            peer.get(5, TimeUnit.SECONDS)
        }
    }
}
