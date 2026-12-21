package com.mkred.xrayclient.ui

import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Protocol
import com.mkred.xrayclient.service.VpnState
import com.mkred.xrayclient.service.VpnStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutesUiTest {
    private val route = AppRoute("a", "Нейро", 0)
    private val first = Profile("Берлин", Protocol.VLESS, "a.example", 443, "test", link = "")
    private val second = first.copy(name = "Париж", address = "b.example")
    private val profiles = listOf(first, second)
    private val delays = mapOf(first.id to 80L, second.id to 207L)
    private val vpn = VpnState(
        status = VpnStatus.CONNECTED,
        profileId = first.id,
        routeServers = mapOf(route.id to second.id, "b" to first.id),
    )

    @Test fun nameAndDelayFollowTheActiveServerOfThisRoute() {
        assertEquals(RouteNow.Up("Париж", 207L), routeNow(route, vpn, profiles, delays))
        val switched = vpn.copy(routeServers = mapOf(route.id to first.id))
        assertEquals(RouteNow.Up("Берлин", 80L), routeNow(route, switched, profiles, delays))
    }

    @Test fun serverNameIsVisibleBeforePingAndAfterRename() {
        val renamed = second.copy(name = "Франция")
        assertEquals(RouteNow.Up("Франция", null), routeNow(route, vpn, listOf(renamed), emptyMap()))
    }

    @Test fun onlyConfirmedFallbackIsShown() {
        assertNull(routeNow(route, vpn.copy(status = VpnStatus.DISCONNECTED), profiles, delays))
        assertNull(routeNow(route, vpn.copy(routeServers = emptyMap()), profiles, delays))
        val fallback = vpn.copy(routeServers = mapOf(route.id to null))
        assertEquals(RouteNow.Down, routeNow(route, fallback, profiles, delays))
    }

    @Test fun otherAppsShowTheirConfiguredRoute() {
        val data = AppData(routes = listOf(route))
        assertEquals("напрямую", restName(data))
        assertEquals("как «Нейро»", restName(data.copy(restRouteId = route.id)))
        assertEquals("напрямую", restName(data.copy(restRouteId = "deleted")))
    }
}
