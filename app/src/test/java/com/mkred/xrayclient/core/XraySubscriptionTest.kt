package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.Protocol
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.util.Base64

class XraySubscriptionTest {
    @Test fun importsOneRowPerConfigAndRestoresItsWholePlan() {
        val body = javaClass.getResource("/xray.json")!!.readText()
        val profiles = LinkParser.parseMany("\uFEFF$body")
        assertEquals(2, profiles.size)
        assertEquals(profiles, LinkParser.parseMany(Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray())))
        for (p in profiles) {
            assertTrue(p.link.startsWith("xray-json://"))
            assertEquals(p, LinkParser.parse(p.link))
            assertFalse(p.jsonProfile!!.contains("ignored"))
        }
        val (first, second) = profiles
        assertEquals("🇳🇱 Тест + #1", first.name)
        assertEquals("2001:db8::1", first.address)
        assertEquals(443, first.port)
        assertEquals("xtls-rprx-vision", first.flow)
        assertEquals("JSON / VLESS / TCP", first.subtitle)
        assertEquals("Повтор", second.name)
        assertNotEquals(first.id, second.id)
        assertEquals(first.id, LinkParser.parseMany(body.replace("Тест", "Обновлено")).first().id)
        val config = XrayConfig.outbound(first)
        assertEquals("crossway-profile", config.getString("protocol"))
        val group = config.getJSONObject("settings")
        assertEquals(1, group.getJSONArray("balancers").length())
        val nodes = group.getJSONArray("outbounds")
        assertEquals(2, nodes.length())
        val tcp = nodes.getJSONObject(0).getJSONObject("streamSettings")
        assertEquals(1200, tcp.getJSONObject("sockopt").getInt("tcpMaxSeg"))
        val r = tcp.getJSONObject("realitySettings")
        assertEquals("www.example.org", r.getString("serverName"))
        assertEquals("/a?x=1&y=#+", r.getString("spiderX"))
        assertEquals("ab12", r.getString("shortId"))
        assertTrue(r.getString("publicKey").isNotBlank())
        assertEquals("Proxy #2", nodes.getJSONObject(1).getString("tag"))
        val stream = nodes.getJSONObject(1).getJSONObject("streamSettings")
        assertEquals("h2,http/1.1", stream.getJSONObject("tlsSettings").getJSONArray("alpn").join(",").replace("\"",""))
        val x = stream.getJSONObject("xhttpSettings")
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
        val profile = list.single()
        assertEquals("a.test:443", profile.name)
        assertEquals(profile, LinkParser.parse(profile.link))
        val nodes = JSONObject(profile.jsonProfile!!).getJSONArray("nodes")
        val members = (0 until nodes.length()).map { LinkParser.parse(nodes.getJSONObject(it).getString("link"))!! }
        assertEquals(listOf("one", "two", "three", "a:@+# &"), members.map { it.secret })
        assertEquals("a+b", members.first().serviceName)
        assertEquals("multi", members.first().mode)
        assertEquals(Protocol.TROJAN, members.last().protocol)
        assertEquals("cdn.test", members.last().host)
    }

    @Test fun rejectsNestedProfiles() {
        for (uri in listOf("xray-json://nested", "freedom://direct")) {
            val data = """{"nodes":[{"tag":"proxy","link":"$uri"}]}"""
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(data.toByteArray())
            assertNull(LinkParser.parse("xray-json://$payload"))
        }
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
