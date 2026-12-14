package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Protocol
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class HysteriaTest {
    private val link = "hy2://user:p%40ss+@[::1]:8443/?sni=host.test&obfs=salamander&obfs-password=a%26b#Узел 2"

    @Test fun mixedSubscriptions() {
        val body = "$link\nhysteria2://pass@example.org\ntrojan://secret@host.test:443"
        for (text in listOf(body, Base64.getEncoder().encodeToString(body.toByteArray()))) {
            val profiles = LinkParser.parseMany(text)
            assertEquals(listOf(Protocol.HYSTERIA, Protocol.HYSTERIA, Protocol.TROJAN), profiles.map { it.protocol })
            val p = profiles.first()
            assertEquals("Узел 2", p.name)
            assertEquals("::1", p.address)
            assertEquals(8443, p.port)
            assertEquals(443, profiles[1].port)
            assertEquals("Hysteria 2 · TLS · QUIC", p.subtitle)
            assertFalse(XrayConfig.outbound(profiles[1]).getJSONObject("streamSettings").has("finalmask"))
        }
    }

    @Test fun outboundWithPin() {
        val pin = List(32) { "AB" }.joinToString(":")
        val p = LinkParser.parse(link.substringBefore('#') + "&pinSHA256=$pin&insecure=1")!!
        val out = XrayConfig.outbound(p)
        assertEquals("hysteria", out.getString("protocol"))
        assertEquals(2, out.getJSONObject("settings").getInt("version"))
        assertFalse(out.getJSONObject("settings").has("level"))
        val stream = out.getJSONObject("streamSettings")
        assertEquals("hysteria", stream.getString("network"))
        val hy = stream.getJSONObject("hysteriaSettings")
        assertEquals(2, hy.getInt("version"))
        assertEquals("user:p@ss+", hy.getString("auth"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("host.test", tls.getString("serverName"))
        assertEquals("h3", tls.getJSONArray("alpn").getString(0))
        assertEquals("ab".repeat(32), tls.getString("pinnedPeerCertSha256"))
        assertFalse(tls.has("allowInsecure"))
        val mask = stream.getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
        assertEquals("salamander", mask.getString("type"))
        assertEquals("a&b", mask.getJSONObject("settings").getString("password"))
    }

    @Test fun invalidLinks() {
        for (suffix in listOf(":0", ":65536", ":443-445", "/path", "?obfs=unknown",
            "?obfs=salamander", "?pinSHA256=bad")) {
            assertNull(suffix, LinkParser.parse("hy2://pass@host.test$suffix"))
        }
    }
}
