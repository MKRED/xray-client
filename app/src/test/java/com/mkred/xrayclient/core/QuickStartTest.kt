package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuickStartTest {
    private val now = 100_000_000L
    private val outside = LinkParser.parse("hy2://p@outside.example")!!
    private val a = LinkParser.parse("hy2://p@a.example")!!.copy(subscriptionId = "auto")
    private val b = LinkParser.parse("hy2://p@b.example")!!.copy(subscriptionId = "auto")
    private val all = listOf(outside, a, b)
    private val auto = PriorityBlock("group", BlockType.SUBSCRIPTION, subscriptionId = "auto")
    private val route = AppRoute("r", "Proxy", 0, listOf("app"), listOf(auto))
    private val data = AppData(mode = SelectionMode.ROUTES, routes = listOf(route))
    private val history = mapOf(outside.id to listOf(PingPoint(now, 1)),
        a.id to listOf(PingPoint(now, 150)), b.id to listOf(PingPoint(now, 42)))

    private fun quick(d: AppData, mobile: Boolean = false) = QuickStart(d, all, mobile, history, now)

    @Test fun routeNeverUsesUnrelatedServerEvenWithoutPings() {
        assertEquals(a, QuickStart(data, all, false, emptyMap(), now).routes()["r"])
        assertEquals(b, quick(data).routes()["r"])
        assertNull(QuickStart(data, listOf(outside), false, history, now).routes()["r"])
    }

    @Test fun latestSampleOnlyAndExpiryAt24Hours() {
        for (point in listOf(PingPoint(now, -1), PingPoint(now - 86_400_000L, 1), PingPoint(now + 1, 1))) {
            val samples = history + (b.id to listOf(PingPoint(now - 90_000_000L, 1), point))
            assertEquals(a, QuickStart(data, all, false, samples, now).routes()["r"])
        }
    }

    @Test fun modesRespectManualSelectionAndPriority() {
        assertEquals(a, quick(data.copy(mode = SelectionMode.MANUAL, selectedId = a.id)).single())
        assertEquals(outside, quick(data.copy(mode = SelectionMode.FASTEST)).single())
        val priority = data.copy(mode = SelectionMode.PRIORITY, blocks = listOf(auto))
        assertEquals(b, quick(priority).single())
        assertEquals(b, quick(priority.copy(metric = Metric.QUALITY)).single())
        assertEquals(a, QuickStart(priority, all, false, emptyMap(), now).single())
    }

    @Test fun mobileAndPingLimitAreCheckedPerBlock() {
        val first = PriorityBlock("first", BlockType.SERVER, serverId = a.id, mobileOnly = true)
        val config = data.copy(routes = listOf(route.copy(blocks = listOf(first, auto))))
        assertEquals(a, quick(config, true).routes()["r"])
        assertEquals(b, quick(config).routes()["r"])
        assertNull(quick(data.copy(routes = listOf(route.copy(blocks = listOf(auto.copy(maxPingMs = 42)))))).routes()["r"])
    }

    @Test fun priorityCannotUseAnUnrelatedServer() {
        val d = data.copy(mode = SelectionMode.PRIORITY, selectedId = outside.id)
        assertNull(quick(d).single())
        for (block in listOf(auto.copy(maxPingMs = 42), auto.copy(mobileOnly = true))) {
            assertNull(quick(d.copy(blocks = listOf(block))).single())
        }
        val priority = d.copy(blocks = listOf(auto))
        assertNull(QuickStart(priority, listOf(outside), false, emptyMap(), now).single())
        val failed = history + listOf(a, b).associate { it.id to listOf(PingPoint(now, -1)) }
        assertNull(QuickStart(priority, all, false, failed, now).single())
        assertFalse(Blocks.allows(priority, all, false, outside, 1))
        assertFalse(Blocks.allows(priority, listOf(outside), false, b, 42))
        assertTrue(Blocks.allows(priority, all, false, b, 42))
    }

    @Test fun priorityFallbackIsPinnedBeforeVpnStarts() {
        for (fallback in RouteFallback.entries) {
            val expected = if (fallback == RouteFallback.DIRECT) "direct" else "block"
            val target = XrayConfig.mainTag(null, fallback)
            assertEquals(expected, target)
            assertEquals(XrayConfig.serverTag(a), XrayConfig.mainTag(a, fallback))
            for (profiles in listOf(emptyList(), all)) {
                val config = XrayConfig.forVpn(profiles, targets = mapOf(XrayConfig.BALANCER to target))
                val balancer = JSONObject(config).getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
                assertEquals(XrayConfig.BALANCER, balancer.getString("tag"))
                val selectors = balancer.getJSONArray("selector")
                assertEquals(1, selectors.length())
                assertEquals(expected, selectors.getString(0))
            }
        }
    }

    @Test fun priorityFallbackIsIndependentAndDefaultsToBlock() {
        val json = AppStore.toJson(data.copy(mode = SelectionMode.PRIORITY, priorityFallback = RouteFallback.DIRECT))
        val restored = AppStore.fromJson(json)
        assertEquals(RouteFallback.DIRECT, restored.priorityFallback)
        assertEquals(RouteFallback.BLOCK, restored.routes.single().fallback)
        json.put("priorityFallback", "unknown")
        assertEquals(RouteFallback.BLOCK, AppStore.fromJson(json).priorityFallback)
        json.remove("priorityFallback")
        assertEquals(RouteFallback.BLOCK, AppStore.fromJson(json).priorityFallback)
    }

    @Test fun startupConfigPinsEveryBalancerIncludingFallbacks() {
        val routes = listOf(route, route.copy(id = "blocked", blocks = emptyList()),
            route.copy(id = "direct", blocks = emptyList(), fallback = RouteFallback.DIRECT))
        val config = data.copy(routes = routes, restRouteId = "blocked")
        val tags = XrayConfig.routeTags(config, quick(config).routes())
        assertEquals("block", tags[XrayConfig.REST])
        assertEquals("block", tags[XrayConfig.routeTag("blocked")])
        assertEquals("direct", tags[XrayConfig.routeTag("direct")])
        assertEquals(XrayConfig.serverTag(b), tags[XrayConfig.routeTag("r")])
        assertEquals(XrayConfig.serverTag(b), tags[XrayConfig.BALANCER])
        val plan = XrayConfig.Routes(routes.mapIndexed { i, r -> r.id to listOf(10001 + i) }.toMap())
        val root = JSONObject(XrayConfig.forVpn(all, routes = plan, targets = tags))
        assertEquals("block", root.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        val balances = root.getJSONObject("routing").getJSONArray("balancers")
        assertEquals(tags.size, balances.length())
        for (i in 0 until balances.length()) {
            val item = balances.getJSONObject(i)
            val selectors = item.getJSONArray("selector")
            assertEquals(1, selectors.length())
            assertEquals(tags.getValue(item.getString("tag")), selectors.getString(0))
        }
    }
}
