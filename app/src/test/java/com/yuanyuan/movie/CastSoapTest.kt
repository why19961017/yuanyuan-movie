package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CastDevice
import com.yuanyuan.movie.data.CastEndpoint
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.data.CastResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CastSoapTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After fun stop() {
        CastManager.stop()
        waitUntil { !CastManager.busy }
    }

    @Test fun playRetriesTransitionAndAcceptsRendererConfirmedPlayback() {
        val requests = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        var play = 0
        CastHttpFixture().use { tv ->
            tv.route("/control") { call ->
                val action = call.soapAction()
                val xml = call.body
                requests.add(action to xml)
                when (action) {
                    "SetAVTransportURI" -> if ("<CurrentURIMetaData></CurrentURIMetaData>" in xml) call.reply()
                        else call.reply(500, fault(402))
                    "Play" -> if (++play == 1) call.reply(200, fault(701)) else call.reply()
                    "GetTransportInfo" -> call.reply(body = playing)
                    else -> call.reply()
                }
            }
            var result: CastResult? = null
            CastManager.cast(context, tv.device(), listOf("https://fixture.invalid/video.mp4?a=1&b=2"), "远远影视 · 第01集") {
                result = it
            }
            waitUntil { result != null }
            assertEquals(CastResult.PLAYING, result)
            assertEquals(listOf("SetAVTransportURI", "SetAVTransportURI", "Play", "Play", "GetTransportInfo"),
                requests.map { it.first })
            assertTrue(requests.first().second.contains("a=1&amp;b=2"))
            stop()
        }
    }

    @Test fun stoppedHlsRendererFallsBackToMatchingMp4() {
        val uris = Collections.synchronizedList(mutableListOf<String>())
        var acceptsCurrent = false
        CastHttpFixture().use { tv ->
            tv.route("/control") { call ->
                val action = call.soapAction()
                val body = call.body
                when (action) {
                    "SetAVTransportURI" -> {
                        val uri = body.substringAfter("<CurrentURI>").substringBefore("</CurrentURI>")
                        uris.add(uri)
                        acceptsCurrent = uri.endsWith(".mp4")
                        call.reply()
                    }
                    "GetTransportInfo" -> call.reply(body = if (acceptsCurrent) playing else
                        playing.replace("PLAYING", "STOPPED"))
                    else -> call.reply()
                }
            }
            var result: CastResult? = null
            val candidates = listOf("https://fixture.invalid/episode2.m3u8", "https://fixture.invalid/episode2.mp4")
            CastManager.cast(context, tv.device(), candidates, "第2集") { result = it }
            waitUntil { result != null }
            assertEquals(CastResult.PLAYING, result)
            assertEquals(candidates, uris)
            stop()
        }
    }

    @Test fun advertisedMp4IsTriedBeforeHlsAndUnknownPlaybackIsNotReportedPlaying() {
        val uris = Collections.synchronizedList(mutableListOf<String>())
        CastHttpFixture().use { tv ->
            tv.route("/connections") { call ->
                call.reply(body = "<GetProtocolInfoResponse><Sink>http-get:*:video/mp4:*</Sink></GetProtocolInfoResponse>")
            }
            tv.route("/control") { call ->
                val body = call.body
                if (call.soapAction() == "SetAVTransportURI") {
                    uris.add(body.substringAfter("<CurrentURI>").substringBefore("</CurrentURI>"))
                }
                call.reply()
            }
            var result: CastResult? = null
            val candidates = listOf("https://fixture.invalid/episode2.m3u8", "https://fixture.invalid/episode2.mp4")
            val cm = CastEndpoint(tv.url + "/connections", "urn:schemas-upnp-org:service:ConnectionManager:1")
            CastManager.cast(context, tv.device().copy(connectionManager = cm), candidates, "第2集") { result = it }
            waitUntil { result != null }
            assertEquals(CastResult.SENT, result)
            assertEquals(listOf(candidates.last()), uris)
            stop()
        }
    }

    @Test fun switchingTelevisionsUsesTheOldPositionAndKeepsTheSameMedia() {
        val media = "https://fixture.invalid/episode.mp4"
        val commands = Collections.synchronizedList(mutableListOf<Triple<String, String, String>>())
        CastHttpFixture().use { first ->
            CastHttpFixture().use { second ->
                listOf("first" to first, "second" to second).forEach { (name, fixture) ->
                    fixture.route("/control") { request ->
                        val action = request.soapAction()
                        commands.add(Triple(name, action, request.body))
                        request.reply(body = when (action) {
                            "GetTransportInfo" -> playing
                            "GetPositionInfo" -> "<GetPositionInfoResponse><TrackURI>$media</TrackURI>" +
                                "<RelTime>00:02:31.250</RelTime></GetPositionInfoResponse>"
                            else -> ""
                        })
                    }
                }
                var result: CastResult? = null
                CastManager.cast(context, first.device(), listOf(media), "第2集", 56_000L) { result = it }
                waitUntil { result != null }
                assertEquals(CastResult.PLAYING, result)
                assertTrue(commands.any { (tv, action, body) ->
                    tv == "first" && action == "Seek" && "<Target>00:00:56</Target>" in body
                })
                result = null
                var lastPosition: Long? = null
                CastManager.switchDevice(second.device()) { outcome, position ->
                    lastPosition = position
                    result = outcome
                }
                waitUntil { result != null }
                assertEquals(CastResult.PLAYING, result)
                assertEquals(151_250L, lastPosition)
                assertEquals(second.device().controlUrl, CastManager.current?.controlUrl)
                assertTrue(commands.any { (tv, action, body) ->
                    tv == "second" && action == "SetAVTransportURI" && "<CurrentURI>$media</CurrentURI>" in body
                })
                assertTrue(commands.any { (tv, action, body) ->
                    tv == "second" && action == "Seek" && "<Target>00:02:31</Target>" in body
                })
                val trace = commands.map { (tv, action) -> "$tv:$action" }
                assertTrue(trace.indexOf("first:GetPositionInfo") < trace.indexOf("first:Stop"))
                assertTrue(trace.indexOf("first:Stop") < trace.indexOf("second:SetAVTransportURI"))
                stop()
            }
        }
    }

    @Test fun resumeRetriesATransientSeekFailure() {
        var seekAttempts = 0
        CastHttpFixture().use { tv ->
            tv.route("/control") { request ->
                when (request.soapAction()) {
                    "GetTransportInfo" -> request.reply(body = playing)
                    "Seek" -> if (++seekAttempts == 1) request.reply(500, fault(701)) else request.reply()
                    else -> request.reply()
                }
            }
            var result: CastResult? = null
            CastManager.cast(context, tv.device(), listOf("https://fixture.invalid/movie.mp4"), "测试片", 57_000L) {
                result = it
            }
            waitUntil { result != null }
            assertEquals(CastResult.PLAYING, result)
            assertEquals(2, seekAttempts)
            stop()
        }
    }

    @Test fun resumeFailureAndUnknownZeroPositionAreReportedSeparately() {
        val media = "https://fixture.invalid/movie.mp4"
        CastHttpFixture().use { tv ->
            tv.route("/control") { request ->
                when (request.soapAction()) {
                    "GetTransportInfo" -> request.reply(body = playing)
                    "Seek" -> request.reply(500, fault(710))
                    "GetPositionInfo" -> request.reply(body = "<GetPositionInfoResponse><TrackURI>$media</TrackURI>" +
                        "<RelTime>00:00:00</RelTime></GetPositionInfoResponse>")
                    else -> request.reply()
                }
            }
            var result: CastResult? = null
            CastManager.cast(context, tv.device(), listOf(media), "测试片", 55_000L) { result = it }
            waitUntil { result != null }
            assertEquals(CastResult.RESUME_FAILED, result)
            assertEquals(tv.device(), CastManager.current)
            var stopped: com.yuanyuan.movie.data.CastStop? = null
            CastManager.stop { stopped = it }
            waitUntil { stopped != null }
            assertTrue(stopped!!.stopped)
            assertEquals(null, stopped!!.positionMs)
        }
    }

    @Test fun cancellingAConnectingSessionStopsTheAssignedRemoteMedia() {
        val transportRequested = java.util.concurrent.atomic.AtomicBoolean()
        val allowTransportReply = java.util.concurrent.CountDownLatch(1)
        val stopCount = java.util.concurrent.atomic.AtomicInteger()
        CastHttpFixture().use { tv ->
            tv.route("/control") { request ->
                when (request.soapAction()) {
                    "GetTransportInfo" -> {
                        transportRequested.set(true)
                        allowTransportReply.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        request.reply(body = playing)
                    }
                    "Stop" -> { stopCount.incrementAndGet(); request.reply() }
                    else -> request.reply()
                }
            }
            var result: CastResult? = null
            CastManager.cast(context, tv.device(), listOf("https://fixture.invalid/movie.mp4"), "测试片") { result = it }
            try {
                waitUntil { transportRequested.get() }
                CastManager.cancelConnection()
            } finally { allowTransportReply.countDown() }
            waitUntil { result != null && !CastManager.busy }
            assertEquals(CastResult.CANCELLED, result)
            assertEquals(1, stopCount.get())
        }
    }

    @Test fun rendererAdvertisedHlsReceivesTheDirectAddressFirst() {
        val media = "https://fixture.invalid/native.m3u8"
        val uris = Collections.synchronizedList(mutableListOf<String>())
        CastHttpFixture().use { tv ->
            tv.route("/connections") { call ->
                call.reply(body = "<GetProtocolInfoResponse><Sink>http-get:*:application/vnd.apple.mpegurl:*</Sink></GetProtocolInfoResponse>")
            }
            tv.route("/control") { call ->
                if (call.soapAction() == "SetAVTransportURI") {
                    uris.add(call.body.substringAfter("<CurrentURI>").substringBefore("</CurrentURI>"))
                }
                call.reply(body = if (call.soapAction() == "GetTransportInfo") playing else "")
            }
            val cm = CastEndpoint(tv.url + "/connections", "urn:schemas-upnp-org:service:ConnectionManager:1")
            var result: CastResult? = null
            CastManager.cast(context, tv.device().copy(connectionManager = cm, localAddress = tv.address, peer = tv.address),
                listOf(media), "第2集") { result = it }
            waitUntil { result != null }
            assertEquals(CastResult.PLAYING, result)
            assertEquals(listOf(media), uris)
            stop()
        }
    }

    private fun CastHttpFixture.device() = CastDevice(
        "测试电视", "FakeTV", url + "/control", "urn:schemas-upnp-org:service:AVTransport:1"
    )

    private fun CastHttpRequest.soapAction() = header("SOAPAction").orEmpty().substringAfter('#').removeSuffix("\"")
    private fun fault(code: Int) = "<Envelope><Body><Fault><detail><UPnPError>" +
        "<errorCode>$code</errorCode></UPnPError></detail></Fault></Body></Envelope>"

    private val playing = "<GetTransportInfoResponse><CurrentTransportState>PLAYING</CurrentTransportState>" +
        "<CurrentTransportStatus>OK</CurrentTransportStatus></GetTransportInfoResponse>"

    private fun waitUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 9_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done()) Thread.sleep(15)
        }
        assertTrue("本机电视交互未完成", done())
    }
}

/** HTTP 端点全在本机，测试不连接电视或在线片源。 */
internal class CastHttpFixture : Closeable {
    val address = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val server = ServerSocket().apply { bind(InetSocketAddress(address, 0)) }
    val url = "http://127.0.0.1:${server.localPort}"
    private val routes = ConcurrentHashMap<String, (CastHttpRequest) -> Unit>()

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                socket.use {
                    try {
                        val request = CastHttpRequest(it)
                        routes[request.path]?.invoke(request) ?: request.reply(404)
                    } catch (_: IOException) { }
                }
            }
        }
    }

    fun route(path: String, block: (CastHttpRequest) -> Unit) { routes[path] = block }
    override fun close() { server.close() }
}

internal class CastHttpRequest(socket: Socket) {
    private val output = socket.getOutputStream()
    private val headers = HashMap<String, String>()
    val responseHeaders = LinkedHashMap<String, String>()
    val method: String
    val path: String
    val body: String

    init {
        socket.soTimeout = 2_000
        val input = socket.source().buffer()
        val request = input.readUtf8LineStrict(8_192).split(' ')
        method = request[0]
        path = request[1].substringBefore('?')
        while (true) {
            val line = input.readUtf8LineStrict(8_192)
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        body = input.readUtf8(header("Content-Length")?.toLong() ?: 0L)
    }

    fun header(key: String) = headers[key.lowercase()]

    fun reply(code: Int = 200, body: String = "", mime: String = "text/xml", length: Int? = null) {
        replyBytes(body.toByteArray(Charsets.UTF_8), code, mime, length = length)
    }

    fun replyBytes(bytes: ByteArray, code: Int = 200, mime: String = "application/octet-stream",
                   offset: Int = 0, count: Int = bytes.size, length: Int? = null) {
        val head = buildString {
            append("HTTP/1.1 $code Fixture\r\nConnection: close\r\n")
            append("Content-Length: ${length ?: count}\r\nContent-Type: $mime\r\n")
            responseHeaders.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD") output.write(bytes, offset, count)
        output.flush()
    }
}
