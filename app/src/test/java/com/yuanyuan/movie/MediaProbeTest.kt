package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

class MediaProbeTest {

    private suspend fun serve(status: String, contentType: String, body: String, block: suspend (String) -> Unit) {
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getInputStream().bufferedReader().readLine()
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 $status\r\nContent-Type: $contentType\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(bytes)
                    out.flush()
                }
            }
        }.apply { isDaemon = true }.start()
        try {
            block("http://127.0.0.1:$port/test.m3u8")
        } finally {
            server.close()
        }
    }

    @Test
    fun acceptsRealHlsPlaylist() = runBlocking {
        serve("200 OK", "application/vnd.apple.mpegurl", "#EXTM3U\n#EXTINF:4,\nseg.ts\n") { url ->
            assertTrue(CmsApi.probePlayable(url))
        }
    }

    @Test
    fun rejectsNonPlaylistContent() = runBlocking {
        serve("200 OK", "text/html", "<html>404</html>") { url ->
            assertFalse(CmsApi.probePlayable(url))
        }
    }
}
