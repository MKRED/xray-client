package com.mkred.xrayclient.update

import com.mkred.xrayclient.core.LinkParser
import com.mkred.xrayclient.core.Net
import com.mkred.xrayclient.core.XrayConfig
import com.mkred.xrayclient.data.*
import com.mkred.xrayclient.service.VpnState
import com.mkred.xrayclient.service.VpnStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdatePathTest {
    private val route = AppRoute("b", "Работа", 0)
    private val data = AppData(mode = SelectionMode.ROUTES, updateViaVpn = true, updateRouteId = "b",
        routes = listOf(route.copy(id = "a"), route))
    private val vpn = VpnState(status = VpnStatus.CONNECTED, routeServers = mapOf("a" to "s1", "b" to "s2"))
    private val ports = mapOf("a" to 8001, "b" to 8002)
    private fun port(d: AppData = data, v: VpnState = vpn) = updatePort(d, v, 8000, ports)

    @Test fun selectedRouteOnly() {
        assertEquals(8002, port())
        assertEquals(8001, port(data.copy(updateRouteId = "a")))
        assertThrows(IllegalStateException::class.java) { updatePort(data, vpn, 8000, emptyMap()) }
    }

    @Test fun missingOrDeletedRoutePausesUpdates() {
        assertThrows(IllegalStateException::class.java) { port(data.copy(updateRouteId = null)) }
        assertThrows(IllegalStateException::class.java) { port(data.copy(routes = data.routes.take(1))) }
        assertThrows(IllegalStateException::class.java) { port(v = vpn.copy(routeServers = emptyMap())) }
    }

    @Test fun fallbackIsExplicit() {
        val down = vpn.copy(routeServers = mapOf("a" to "s1", "b" to null))
        assertThrows(IllegalStateException::class.java) { port(v = down) }
        val direct = data.copy(routes = listOf(route.copy(fallback = RouteFallback.DIRECT)))
        assertNull(port(direct, down))
        assertEquals(8002, port(direct))
        assertThrows(IllegalStateException::class.java) { port(direct, vpn.copy(routeServers = emptyMap())) }
    }

    @Test fun vpnOffOrBypassUsesDirect() {
        assertNull(port(v = VpnState()))
        assertNull(port(data.copy(updateViaVpn = false)))
        assertThrows(IllegalStateException::class.java) { port(v = VpnState(VpnStatus.CONNECTING)) }
        assertEquals(8000, port(data.copy(mode = SelectionMode.MANUAL), vpn.copy(routeServers = emptyMap())))
    }

    @Test fun proxiesUseDistinctAuthenticatedLoopbackInputsAndTheirOwnRules() {
        val p = LinkParser.parse("hy2://pw@host.test")!!
        val plan = XrayConfig.Routes(ports.mapValues { emptyList() })
        val config = JSONObject(XrayConfig.forVpn(listOf(p), localPort = 8000, routes = plan,
            targets = XrayConfig.routeTags(data, mapOf("b" to p)), routePorts = ports))
        val inputs = config.getJSONArray("inbounds")
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        for ((id, port) in ports) {
            val input = (0 until inputs.length()).map { inputs.getJSONObject(it) }.single { it.optInt("port") == port }
            assertEquals("127.0.0.1", input.getString("listen"))
            assertEquals(Net.proxyUser, input.getJSONObject("settings").getJSONArray("accounts").getJSONObject(0).getString("user"))
            val rule = (0 until rules.length()).map { rules.getJSONObject(it) }
                .first { it.optJSONArray("inboundTag")?.optString(0) == input.getString("tag") }
            assertEquals(XrayConfig.routeTag(id), rule.getString("balancerTag"))
        }
    }
}
