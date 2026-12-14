package com.yuanyuan.movie

import com.yuanyuan.movie.data.CastProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastProtocolTest {

    @Test
    fun parsesSsdpLocationCaseInsensitively() {
        val text = "HTTP/1.1 200 OK\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "LOCATION: http://192.168.1.23:49152/description.xml\r\n" +
            "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
            "USN: uuid:tv-001::urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
        val hit = CastProtocol.parseSsdp(text)
        assertEquals("http://192.168.1.23:49152/description.xml", hit?.location)
        assertEquals("uuid:tv-001::urn:schemas-upnp-org:device:MediaRenderer:1", hit?.usn)
    }

    @Test
    fun findsAvTransportControlUrl() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>客厅电视</friendlyName>
                <modelName>MiTV 6</modelName>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/upnp/control/AVTransport1</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val service = CastProtocol.parseDescription(xml, "http://192.168.1.23:49152/description.xml")
        assertEquals("客厅电视", service?.friendlyName)
        assertEquals("MiTV 6", service?.modelName)
        assertEquals("http://192.168.1.23:49152/upnp/control/AVTransport1", service?.controlUrl)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", service?.serviceType)
    }

    @Test
    fun rejectsDeviceWithoutAvTransport() {
        val xml = """<root><device><friendlyName>路由器</friendlyName></device></root>"""
        assertNull(CastProtocol.parseDescription(xml, "http://192.168.1.1/desc.xml"))
    }

    @Test
    fun usesEmbeddedRendererAndUrlBaseWithPrefixedDeviceXml() {
        val xml = """
            <u:root xmlns:u="urn:schemas-upnp-org:device-1-0">
              <u:URLBase>http://192.168.1.23:8200/dlna/</u:URLBase>
              <u:device><u:friendlyName>客厅网关</u:friendlyName>
                <u:deviceList><u:device>
                  <u:deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</u:deviceType>
                  <u:friendlyName>客厅电视</u:friendlyName>
                  <u:serviceList>
                    <u:service><u:serviceType>urn:schemas-upnp-org:service:AVTransport:2</u:serviceType>
                      <u:controlURL>avtransport</u:controlURL></u:service>
                    <u:service><u:serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</u:serviceType>
                      <u:controlURL>connections</u:controlURL></u:service>
                  </u:serviceList>
                </u:device></u:deviceList>
              </u:device>
            </u:root>
        """.trimIndent()
        val location = "http://192.168.1.23:49152/device/root.xml"
        val service = CastProtocol.parseDescription(xml, location)
        assertEquals("客厅电视", service?.friendlyName)
        assertEquals("http://192.168.1.23:8200/dlna/avtransport", service?.controlUrl)
        assertEquals("http://192.168.1.23:8200/dlna/connections", service?.connectionManager?.url)
        assertNull(CastProtocol.parseDescription(xml.replace(">avtransport<", ">http://192.0.2.9/av<"), location))
    }

    @Test
    fun rejectsExternalEntityAndDetectsMimeFromPathOnly() {
        assertNull(CastProtocol.parseXml("<!DOCTYPE device [<!ENTITY external SYSTEM 'file:///fixture'>]><device>&external;</device>"))
        assertEquals(CastProtocol.MP4, CastProtocol.mimeType("https://fixture.invalid/EP.MP4?old=ep.m3u8"))
    }

    @Test
    fun setUriEnvelopeEscapesUrlAndTitle() {
        val xml = CastProtocol.setUriEnvelope(
            "urn:schemas-upnp-org:service:AVTransport:1",
            "https://cdn.example.com/a.m3u8?x=1&y=2",
            "远远影视 · 第01集"
        )
        assertTrue(xml.contains("SetAVTransportURI"))
        assertTrue(xml.contains("a.m3u8?x=1&amp;y=2"))
        assertTrue(xml.contains("application/vnd.apple.mpegurl"))
        assertTrue(xml.contains("远远影视 · 第01集"))
    }
}
