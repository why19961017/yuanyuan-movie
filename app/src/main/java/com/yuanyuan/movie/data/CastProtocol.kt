package com.yuanyuan.movie.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

internal data class SsdpHit(val location: String, val usn: String, val st: String)
internal data class CastEndpoint(val url: String, val serviceType: String)
internal data class CastService(
    val friendlyName: String,
    val modelName: String,
    val controlUrl: String,
    val serviceType: String,
    val connectionManager: CastEndpoint?
)

internal object CastProtocol {
    const val HLS = "application/vnd.apple.mpegurl"
    const val HLS_LEGACY = "application/x-mpegurl"
    const val MP4 = "video/mp4"
    private val transport = Regex("urn:schemas-upnp-org:service:AVTransport:[1-9][0-9]*")
    private val connection = Regex("urn:schemas-upnp-org:service:ConnectionManager:[1-9][0-9]*")

    fun parseSsdp(text: String): SsdpHit? {
        if (!text.startsWith("HTTP/1.1 200", true) && !text.startsWith("HTTP/1.0 200", true)) return null
        val headers = text.lineSequence().drop(1).mapNotNull { line ->
            val index = line.indexOf(':')
            if (index <= 0) null else line.substring(0, index).trim().lowercase() to line.substring(index + 1).trim()
        }.toMap()
        val location = headers["location"]?.toHttpUrlOrNull()?.takeIf { it.noCredentials } ?: return null
        return SsdpHit(location.toString(), headers["usn"].orEmpty(), headers["st"].orEmpty())
    }

    fun parseDescription(xml: String, location: String, peerHost: String? = null): CastService? {
        val doc = parseXml(xml) ?: return null
        val description = location.toHttpUrlOrNull() ?: return null
        fun sameDevice(url: okhttp3.HttpUrl) =
            url.noCredentials && (url.host == description.host || url.host == peerHost)
        val base = doc.documentElement.childText("URLBase").toHttpUrlOrNull()
            ?.takeIf(::sameDevice) ?: description
        val devices = doc.getElementsByTagNameNS("*", "device")
        val root = devices.item(0) as? Element ?: return null
        val renderers = (0 until devices.length).mapNotNull { devices.item(it) as? Element }
            .sortedByDescending { ":device:MediaRenderer:" in it.childText("deviceType") }
        for (device in renderers) {
            val services = device.children("serviceList").firstOrNull()?.children("service").orEmpty()
            val endpoints = services.mapNotNull { service ->
                val type = service.childText("serviceType")
                if (!transport.matches(type) && !connection.matches(type)) return@mapNotNull null
                val path = service.childText("controlURL").ifBlank { return@mapNotNull null }
                val url = base.resolve(path)?.takeIf(::sameDevice)
                    ?: return@mapNotNull null
                CastEndpoint(url.toString(), type)
            }
            val av = endpoints.firstOrNull { transport.matches(it.serviceType) } ?: continue
            return CastService(
                device.childText("friendlyName").ifBlank { root.childText("friendlyName") }.ifBlank { description.host },
                device.childText("modelName").ifBlank { root.childText("modelName") },
                av.url,
                av.serviceType,
                endpoints.firstOrNull { connection.matches(it.serviceType) }
            )
        }
        return null
    }

    fun mimeType(url: String): String = when (url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()
        ?.substringAfterLast('.')?.lowercase()) {
        "m3u8", "m3u" -> HLS
        "mp4", "m4v" -> MP4
        "ts" -> "video/mp2t"
        else -> "video/*"
    }

    /** 电视拒绝 DIDL-Lite 时，按 UPnP 规范以空元数据重试。 */
    fun setUriEnvelope(serviceType: String, url: String, title: String, mime: String? = mimeType(url)): String {
        val didl = if (mime == null) "" else
            "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${escape(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${escape(mime)}:*\">${escape(url)}</res>" +
            "</item></DIDL-Lite>"
        return envelope(serviceType, "SetAVTransportURI", "<InstanceID>0</InstanceID>" +
            "<CurrentURI>${escape(url)}</CurrentURI><CurrentURIMetaData>${escape(didl)}</CurrentURIMetaData>")
    }

    fun playEnvelope(serviceType: String): String =
        envelope(serviceType, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    fun seekEnvelope(serviceType: String, positionMs: Long): String {
        val seconds = positionMs.coerceAtLeast(0) / 1000L
        val time = String.format(java.util.Locale.ROOT, "%02d:%02d:%02d",
            seconds / 3600L, seconds / 60L % 60L, seconds % 60L)
        return envelope(serviceType, "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$time</Target>")
    }

    private val relativeTime = Regex("""(\d{1,6}):([0-5]\d):([0-5]\d)(?:\.(\d+))?""")

    fun positionMs(value: String?): Long? {
        val match = relativeTime.matchEntire(value?.trim().orEmpty()) ?: return null
        val (hours, minutes, seconds, fraction) = match.destructured
        val millis = fraction.take(3).padEnd(3, '0').toLong()
        return (hours.toLong() * 3600L + minutes.toLong() * 60L + seconds.toLong()) * 1000L + millis
    }

    fun instanceEnvelope(serviceType: String, action: String): String =
        envelope(serviceType, action, "<InstanceID>0</InstanceID>")

    fun envelope(serviceType: String, action: String, inner: String = ""): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"${escape(serviceType)}\">$inner</u:$action></s:Body></s:Envelope>"

    fun parseXml(text: String): Document? {
        if (text.isBlank() || text.contains("<!DOCTYPE", true) || text.contains("<!ENTITY", true)) return null
        return runCatching {
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }.newDocumentBuilder().parse(InputSource(StringReader(text)))
        }.getOrNull()
    }

    fun xmlValue(doc: Document?, name: String): String? =
        doc?.getElementsByTagNameNS("*", name)?.item(0)?.textContent?.trim()

    private fun Element.childText(name: String) = children(name).firstOrNull()?.textContent?.trim().orEmpty()

    private fun Element.children(name: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.localName == name }

    private fun escape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}

internal val okhttp3.HttpUrl.noCredentials: Boolean
    get() = username.isEmpty() && password.isEmpty()
