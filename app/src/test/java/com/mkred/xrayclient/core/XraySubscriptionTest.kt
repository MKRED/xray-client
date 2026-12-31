package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Protocol
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class XraySubscriptionTest {
    @Test fun importsUniqueOutboundsAndRestoresLinks() {
        val body = javaClass.getResource("/xray.json")!!.readText()
        val profiles = LinkParser.parseMany("\uFEFF$body")
        assertEquals(2, profiles.size)
        assertEquals(profiles, LinkParser.parseMany(Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray())))
        for (p in profiles) {
            assertTrue(p.link.startsWith("vless://"))
            assertEquals(p, LinkParser.parse(p.link))
            assertFalse(p.link.contains("ignored"))
        }
        val (first, second) = profiles
        assertEquals("🇳🇱 Тест + #1", first.name)
        assertEquals("2001:db8::1", first.address)
        assertEquals(443, first.port)
        assertEquals("xtls-rprx-vision", first.flow)
        val tcp = XrayConfig.outbound(first).getJSONObject("streamSettings")
        assertEquals(1200, tcp.getJSONObject("sockopt").getInt("tcpMaxSeg"))
        val r = tcp.getJSONObject("realitySettings")
        assertEquals("www.example.org", r.getString("serverName"))
        assertEquals("/a?x=1&y=#+", r.getString("spiderX"))
        assertEquals("ab12", r.getString("shortId"))
        assertTrue(r.getString("publicKey").isNotBlank())
        assertEquals("Proxy #2", second.name)
        assertEquals("h2,http/1.1", second.alpn)
        val x = XrayConfig.outbound(second).getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("front.example", x.getString("host"))
        assertEquals("/api/test ?a=1+2&b=%2F#3", x.getString("path"))
        assertEquals("packet-up", x.getString("mode"))
        val extra = x.getJSONObject("extra")
        assertTrue(extra.getBoolean("noSSEHeader"))
        assertEquals("a + b", extra.getJSONObject("headers").getString("X-Test"))
        assertEquals("2-4", extra.getJSONObject("xmux").getString("maxConcurrency"))
        assertFalse(extra.has("downloadSettings"))
    }

    @Test fun singleObjectWithMultipleServersAndUsers() {
        val list = LinkParser.parseMany("""
            {"outbounds":[
                {"protocol":"vless","settings":{"vnext":[
                  {"address":"a.test","port":443,"users":[{"id":"one"},{"id":"two"}]},
                  {"address":"b.test","port":443,"users":[{"id":"three"}]}
                ]},"streamSettings":{"network":"grpc","grpcSettings":{"serviceName":"a+b","multiMode":true}}},
                {"protocol":"trojan","settings":{"servers":[{"address":"c.test","port":443,"password":"a:@+# &"}]},
                 "streamSettings":{"network":"ws","security":"tls","wsSettings":{"headers":{"Host":"cdn.test"},"path":"/ws"}}}
            ]}
        """)
        assertEquals(listOf("one", "two", "three", "a:@+# &"), list.map { it.secret })
        assertEquals(listOf("a.test:443", "a.test:443 · 2", "b.test:443", "c.test:443"), list.map { it.name })
        assertEquals("a+b", list.first().serviceName)
        assertEquals("multi", list.first().mode)
        assertEquals(Protocol.TROJAN, list.last().protocol)
        assertEquals("cdn.test", list.last().host)
        assertEquals(list, list.map { LinkParser.parse(it.link) })
    }

    @Test fun skipsBrokenAndChainedServers() {
        val invalid = """{"outbounds":[
            {"protocol":"blackhole"},null,{"protocol":"vless","settings":{"address":"a","port":443}},
            {"protocol":"vless","settings":{"address":"a","port":0,"id":"test"}},
            {"protocol":"vless","settings":{"address":"a","port":443,"id":"test"},"streamSettings":{"security":"reality"}},
            {"protocol":"vless","settings":{"address":"a","port":443,"id":"test"},"streamSettings":{"sockopt":{"dialerProxy":"chain"}}}
        ]}"""
        for (body in listOf(invalid, "[]", "[{", "{}", "[null]", "{\"error\":\"https://example.org\"}")) {
            assertTrue(LinkParser.parseMany(body).isEmpty())
        }
    }
}
