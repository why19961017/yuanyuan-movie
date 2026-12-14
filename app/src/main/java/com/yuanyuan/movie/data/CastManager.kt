package com.yuanyuan.movie.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class CastDevice(
    val name: String,
    val model: String,
    val controlUrl: String,
    val serviceType: String,
    val connectionManager: CastEndpoint? = null,
    val network: Network? = null,
    val localAddress: Inet4Address? = null,
    val peer: Inet4Address? = null
) {
    val avTransport get() = CastEndpoint(controlUrl, serviceType)
}

internal enum class CastResult {
    PLAYING, SENT, RESUME_FAILED, UNREACHABLE, TIMED_OUT, REJECTED, INVALID_MEDIA, CANCELLED, SWITCH_STOP_FAILED;
    val connected get() = this == PLAYING || this == SENT || this == RESUME_FAILED
}

internal data class CastStop(val stopped: Boolean, val positionMs: Long?)

/** 会话由主线程串行管理，设备发现和控制请求在后台执行。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object CastManager {
    private val controlScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lanClient by lazy {
        Http.base.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .followRedirects(false)
            .connectTimeout(2, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }
    private data class Lan(val network: Network?, val address: Inet4Address?)

    private class Session(
        val context: Context, val device: CastDevice, val urls: List<String>, val title: String,
        val startPositionMs: Long, val cached: OfflineCastMedia?, val smoothHls: Boolean,
        var onResult: ((CastResult) -> Unit)?
    ) {
        val id = UUID.randomUUID().toString()
        var job: Job? = null
        var connected = false
        var stopping = false
        var hostRequested = false
        var remoteSet = false
        var remoteUri: String? = null
        @Volatile var relay: CastRelay? = null

        fun complete(result: CastResult) {
            val callback = onResult
            onResult = null
            callback?.invoke(result)
        }
    }

    private var session: Session? = null
    val current get() = session?.takeIf { it.connected && !it.stopping }?.device
    val busy get() = session != null

    fun discover(context: Context, onDevice: (CastDevice) -> Unit, onDone: () -> Unit): Job {
        val app = context.applicationContext
        return controlScope.launch {
            withContext(Dispatchers.IO) {
                val lock = runCatching {
                    app.getSystemService(WifiManager::class.java).createMulticastLock("${app.packageName}:cast-discovery").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.getOrNull()
                try {
                    withTimeoutOrNull(7_500) {
                        val seen = Collections.synchronizedSet(HashSet<String>())
                        val devices = HashSet<String>() // 只在主线程访问
                        val loads = Semaphore(6)
                        coroutineScope {
                            for (lan in lans(app)) launch {
                                scan(lan, seen, loads) { device ->
                                    withContext(Dispatchers.Main) {
                                        if (devices.add(device.controlUrl)) onDevice(device)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    lock?.release()
                }
            }
            onDone()
        }
    }

    @Suppress("DEPRECATION")
    private fun lans(context: Context): List<Lan> = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.allNetworks.sortedByDescending { it == manager.activeNetwork }.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
            val ip = manager.getLinkProperties(network)?.linkAddresses
                ?.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return@mapNotNull null
            Lan(network, ip)
        }.distinctBy { it.address }.take(2)
    }.getOrDefault(emptyList()).ifEmpty { listOf(Lan(null, null)) }

    private suspend fun scan(
        lan: Lan, seen: MutableSet<String>, loads: Semaphore, onDevice: suspend (CastDevice) -> Unit
    ) = coroutineScope {
        try {
            DatagramSocket(null).use { socket ->
                lan.network?.bindSocket(socket)
                socket.bind(InetSocketAddress(lan.address, 0))
                socket.soTimeout = 200
                val group = InetAddress.getByName("239.255.255.250")
                val search = listOf(
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:schemas-upnp-org:service:AVTransport:1",
                    "ssdp:all"
                ).map { target ->
                    ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $target\r\n\r\n").toByteArray()
                }
                fun send() = search.forEach { socket.send(DatagramPacket(it, it.size, group, 1900)) }
                val start = SystemClock.elapsedRealtime()
                send()
                var repeated = false
                val buffer = ByteArray(8_192)
                val descriptionClient = clientFor(lan.network)
                while (isActive && SystemClock.elapsedRealtime() - start < 3_500) {
                    if (!repeated && SystemClock.elapsedRealtime() - start >= 950) {
                        repeated = true
                        send()
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                    val peer = packet.address as? Inet4Address ?: continue
                    if (peer.isLoopbackAddress || peer.isMulticastAddress || peer.isAnyLocalAddress) continue
                    val hit = CastProtocol.parseSsdp(String(buffer, 0, packet.length, Charsets.UTF_8)) ?: continue
                    val add = synchronized(seen) { seen.size < 40 && seen.add("$peer|${hit.location}") }
                    if (!add) continue
                    launch {
                        loads.withPermit {
                            val device = networkResult { describe(hit, peer, lan, descriptionClient) }
                            if (device != null) onDevice(device)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { }
    }

    private suspend fun describe(hit: SsdpHit, peer: Inet4Address, lan: Lan, client: OkHttpClient): CastDevice? {
        val url = hit.location.toHttpUrlOrNull() ?: return null
        val address = peer.hostAddress ?: return null
        if (url.host != address) {
            if (url.host.all { it == '.' || it.isDigit() }) return null
            val resolved = lan.network?.getAllByName(url.host) ?: InetAddress.getAllByName(url.host)
            if (peer !in resolved) return null
        }
        val pinned = client.newBuilder().followRedirects(true).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != url.host && hostname != address) throw UnknownHostException(hostname)
                return listOf(peer)
            }
        }).build()
        val (xml, finalUrl) = pinned.newCall(Request.Builder().url(url).build())
            .apply { timeout().timeout(2, TimeUnit.SECONDS) }
            .awaitBody { response ->
                if (response.isSuccessful) boundedXml(response)?.let { it to response.request.url } else null
            } ?: return null
        val service = CastProtocol.parseDescription(xml, finalUrl.toString(), address) ?: return null
        val local = lan.address ?: DatagramSocket().use {
            it.connect(peer, 1900)
            it.localAddress as? Inet4Address
        }
        fun pin(endpoint: String) = endpoint.toHttpUrlOrNull()?.newBuilder()?.host(address)?.build()?.toString()
        val controlUrl = pin(service.controlUrl) ?: return null
        val connectionManager = service.connectionManager?.let { cm ->
            pin(cm.url)?.let { cm.copy(url = it) }
        }
        return CastDevice(service.friendlyName, service.modelName, controlUrl, service.serviceType,
            connectionManager, lan.network, local, peer)
    }

    fun cast(
        context: Context, device: CastDevice, urls: List<String>, title: String, startPositionMs: Long = 0L,
        cached: OfflineCastMedia? = null,
        smoothHls: Boolean = false,
        onDone: (CastResult) -> Unit
    ) {
        if (busy) {
            onDone(CastResult.CANCELLED)
            return
        }
        val next = Session(context.applicationContext, device, urls.toList(), title, startPositionMs, cached, smoothHls, onDone)
        session = next
        next.hostRequested = device.localAddress != null && device.peer != null &&
            CastRelayService.start(context, next.id)
        next.job = controlScope.launch {
            val result = withContext(Dispatchers.IO) {
                val connected = withTimeoutOrNull(30_000) { connect(next) } ?: CastResult.TIMED_OUT
                if (!connected.connected || startPositionMs <= 0L) return@withContext connected
                val positioned = withTimeoutOrNull(6_000) { seekForResume(next, connected) }
                if (positioned == true) connected else CastResult.RESUME_FAILED
            }
            if (!result.connected) {
                withContext(Dispatchers.IO) { release(next) }
                session = null
            } else {
                next.connected = true
            }
            if (next.relay == null) stopHost(next)
            next.complete(result)
        }
    }

    fun cancelConnection() {
        if (session?.connected == false) stop()
    }

    fun switchDevice(device: CastDevice, shouldConnect: () -> Boolean = { true }, onDone: (CastResult, Long?) -> Unit) {
        val previous = session?.takeIf { it.connected && !it.stopping }
        if (previous == null || device.controlUrl == previous.device.controlUrl) {
            onDone(CastResult.CANCELLED, null)
            return
        }
        stop { last ->
            if (!last.stopped) onDone(CastResult.SWITCH_STOP_FAILED, last.positionMs)
            else if (!shouldConnect()) onDone(CastResult.CANCELLED, last.positionMs)
            else cast(previous.context, device, previous.urls, previous.title,
                last.positionMs ?: previous.startPositionMs, previous.cached, previous.smoothHls) {
                onDone(it, last.positionMs)
            }
        }
    }

    private suspend fun connect(session: Session): CastResult {
        val sources = session.urls.mapNotNull { it.toHttpUrlOrNull()?.takeIf { url -> url.noCredentials } }
            .distinct().take(3)
        if (sources.isEmpty() && session.cached == null) return CastResult.INVALID_MEDIA
        val device = session.device
        val client = clientFor(device.network)
        val advertised = device.connectionManager?.let { cm ->
            val reply = soap(client, cm, "GetProtocolInfo", CastProtocol.envelope(cm.serviceType, "GetProtocolInfo"), 2)
            CastProtocol.xmlValue(reply?.xml, "Sink")?.split(',')?.mapNotNull {
                it.split(':', limit = 4).getOrNull(2)?.trim()?.lowercase()
            }.orEmpty()
        }.orEmpty()
        session.cached?.let { media ->
            val localAddress = device.localAddress
            val peer = device.peer
            if (!session.hostRequested || localAddress == null || peer == null) return CastResult.UNREACHABLE
            val relay = networkResult { CastRelay.openCached(localAddress, peer, media) }
                ?: return CastResult.INVALID_MEDIA
            session.relay = relay
            return handOff(session, client, relay.url, session.title, media.mime, advertised)
        }
        fun mime(url: HttpUrl) = CastProtocol.mimeType(url.toString())
        val nativeHls = advertised.any { "mpegurl" in it }
        val ordered = if (CastProtocol.MP4 in advertised && !nativeHls) {
            sources.sortedByDescending { mime(it) == CastProtocol.MP4 }
        } else sources
        val preferred = ordered.map {
            it to (session.hostRequested && mime(it) == CastProtocol.HLS && (session.smoothHls || !nativeHls))
        }
        val fallback = if (session.hostRequested) preferred.mapNotNull { (url, relay) ->
            if (mime(url) in setOf(CastProtocol.HLS, CastProtocol.MP4)) url to !relay else null
        } else emptyList()
        for ((source, throughPhone) in preferred + fallback) {
            val relay = if (throughPhone) {
                val localAddress = device.localAddress ?: continue
                val peer = device.peer ?: continue
                networkResult {
                    withTimeoutOrNull(7_000) {
                        CastRelay.open(localAddress, peer, source, mime(source) == CastProtocol.HLS,
                            smooth = session.smoothHls)
                    }
                } ?: continue
            } else null
            session.relay = relay
            val result = handOff(session, client, relay?.url ?: source.toString(), session.title, mime(source), advertised)
            if (result.connected) return result
            relay?.close()
            session.relay = null
            if (result == CastResult.UNREACHABLE) return result
        }
        return CastResult.REJECTED
    }

    private suspend fun handOff(session: Session, client: OkHttpClient, url: String, title: String,
                                mime: String, advertised: List<String>): CastResult {
        val av = session.device.avTransport
        val types = if (mime == CastProtocol.HLS) {
            listOf(CastProtocol.HLS, CastProtocol.HLS_LEGACY).sortedByDescending { it in advertised }
        } else listOf(mime)
        for (type in types + listOf(null)) {
            if (mime == CastProtocol.HLS && type != null) session.relay?.playlistMime = type
            val set = soap(client, av, "SetAVTransportURI", CastProtocol.setUriEnvelope(av.serviceType, url, title, type))
                ?: return CastResult.UNREACHABLE
            if (set.ok) {
                session.remoteSet = true
                session.remoteUri = url
                break
            }
            if (type == null) return CastResult.REJECTED
        }
        var play = soap(client, av, "Play", CastProtocol.playEnvelope(av.serviceType))
        if (play?.error == 701 || play?.error == 705) {
            delay(450)
            play = soap(client, av, "Play", CastProtocol.playEnvelope(av.serviceType))
        }
        delay(500)
        var transport = transportInfo(client, av)
        if (transport.state == "PLAYING" && !transport.failed &&
            session.relay?.startedMedia != false) return CastResult.PLAYING
        if (play == null) return CastResult.UNREACHABLE
        if (transport.failed || !play.ok) return CastResult.REJECTED
        if (transport.state == null && session.relay == null) return CastResult.SENT
        delay(1_500)
        transport = transportInfo(client, av)
        return when {
            transport.failed -> CastResult.REJECTED
            transport.state == "PLAYING" && session.relay?.startedMedia != false -> CastResult.PLAYING
            transport.stopped -> CastResult.REJECTED
            else -> CastResult.SENT
        }
    }

    private suspend fun seekForResume(session: Session, connected: CastResult): Boolean {
        val device = session.device
        val client = clientFor(device.network)
        val av = device.avTransport
        val command = CastProtocol.seekEnvelope(av.serviceType, session.startPositionMs)
        for (attempt in 0..2) {
            if (attempt > 0) delay(600)
            if (connected != CastResult.PLAYING || attempt > 0) {
                val transport = transportInfo(client, av)
                if (transport.failed || transport.stopped) return false
                if (transport.state == "TRANSITIONING" && attempt < 2) continue
            }
            val response = soap(client, av, "Seek", command, 2)
            if (response?.ok == true) return true
            if (response != null && response.error != 701 && response.error != 705) return false
        }
        return false
    }

    private data class TransportInfo(val state: String?, val failed: Boolean) {
        val stopped get() = state == "STOPPED" || state == "NO_MEDIA_PRESENT"
    }

    /** 投屏中由手机端控制电视的播放/暂停/进度。返回是否已送达。 */
    fun resume(): Boolean = transport("Play")

    fun pause(): Boolean = transport("Pause")

    fun seek(positionMs: Long): Boolean {
        val active = session ?: return false
        if (!active.connected || active.stopping) return false
        val av = active.device.avTransport
        controlScope.launch {
            withContext(Dispatchers.IO) {
                soap(clientFor(active.device.network), av, "Seek",
                    CastProtocol.seekEnvelope(av.serviceType, positionMs.coerceAtLeast(0L)), 2)
            }
        }
        return true
    }

    private fun transport(action: String): Boolean {
        val active = session ?: return false
        if (!active.connected || active.stopping) return false
        val av = active.device.avTransport
        controlScope.launch {
            withContext(Dispatchers.IO) {
                soap(clientFor(active.device.network), av, action,
                    CastProtocol.instanceEnvelope(av.serviceType, action), 2)
            }
        }
        return true
    }

    private suspend fun transportInfo(client: OkHttpClient, av: CastEndpoint): TransportInfo {
        val result = soap(client, av, "GetTransportInfo", CastProtocol.instanceEnvelope(av.serviceType, "GetTransportInfo"), 2)
        return TransportInfo(CastProtocol.xmlValue(result?.xml, "CurrentTransportState")?.uppercase(),
            CastProtocol.xmlValue(result?.xml, "CurrentTransportStatus").equals("ERROR_OCCURRED", true))
    }

    fun stop(onDone: (CastStop) -> Unit = {}) {
        val ending = session ?: return
        if (ending.stopping) return
        ending.stopping = true
        controlScope.launch {
            ending.job?.cancelAndJoin()
            val result = withContext(Dispatchers.IO) {
                val position = if (ending.connected) readPosition(ending) else null
                CastStop(release(ending), position)
            }
            session = null
            stopHost(ending)
            ending.complete(CastResult.CANCELLED)
            onDone(result)
        }
    }

    private suspend fun readPosition(session: Session): Long? {
        val device = session.device
        val av = device.avTransport
        val response = soap(clientFor(device.network), av, "GetPositionInfo",
            CastProtocol.instanceEnvelope(av.serviceType, "GetPositionInfo"), 2)?.takeIf { it.ok } ?: return null
        val track = CastProtocol.xmlValue(response.xml, "TrackURI")?.toHttpUrlOrNull()
        if (track != null && track != session.remoteUri?.toHttpUrlOrNull()) return null
        val position = CastProtocol.positionMs(CastProtocol.xmlValue(response.xml, "RelTime"))
        // 一些电视在未开始计时时回报零。保留投屏前已知的非零进度。
        return position?.takeUnless { it == 0L && session.startPositionMs > 0L }
    }

    private suspend fun release(ending: Session): Boolean = try {
        val av = ending.device.avTransport
        !ending.remoteSet || soap(clientFor(ending.device.network), av, "Stop",
            CastProtocol.instanceEnvelope(av.serviceType, "Stop"))?.ok == true
    } finally {
        ending.relay?.close()
        ending.relay = null
    }

    private fun stopHost(ending: Session) {
        if (!ending.hostRequested) return
        ending.hostRequested = false
        CastRelayService.stop(ending.context)
    }

    fun hostIdleForMs(id: String): Long? =
        session?.takeIf { it.id == id && it.hostRequested }?.let { it.relay?.idleForMs() ?: 0L }

    fun stopFromHost(id: String) {
        if (session?.let { it.id == id && it.hostRequested } == true) stop()
    }

    private data class SoapReply(val ok: Boolean, val xml: org.w3c.dom.Document?, val error: Int?)

    private suspend fun soap(client: OkHttpClient, endpoint: CastEndpoint, action: String,
                             xml: String, seconds: Long = 4): SoapReply? = networkResult {
        val request = Request.Builder().url(endpoint.url)
            .header("SOAPAction", "\"${endpoint.serviceType}#$action\"")
            .header("Connection", "close")
            .post(xml.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).apply { timeout().timeout(seconds, TimeUnit.SECONDS) }.awaitBody { response ->
            val doc = boundedXml(response)?.let(CastProtocol::parseXml)
            val error = CastProtocol.xmlValue(doc, "errorCode")?.toIntOrNull()
            val fault = (doc?.getElementsByTagNameNS("*", "Fault")?.length ?: 0) > 0
            SoapReply(response.isSuccessful && !fault && error == null, doc, error)
        }
    }

    private fun boundedXml(response: okhttp3.Response): String? =
        response.peekBody(256L * 1024 + 1).let { if (it.contentLength() <= 256 * 1024) it.string() else null }

    private fun clientFor(network: Network?): OkHttpClient = if (network == null) lanClient else lanClient.newBuilder()
        .socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
        })
        .build()

    private inline fun <T> networkResult(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
