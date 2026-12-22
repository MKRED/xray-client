package com.mkred.xrayclient.service

import com.mkred.xrayclient.core.Blocks
import com.mkred.xrayclient.core.ServerSelector.RouteChoice
import com.mkred.xrayclient.data.*
import org.junit.Assert.*
import org.junit.Test

class RouteHistoryTest {
    private val history = RouteHistory()
    private val route = AppRoute("r", "Соц", 0, blocks = listOf(Blocks.ANY))
    private val server = Profile("А", Protocol.VLESS, "a.example", 443, "test", link = "")
    private fun confirm(p: Profile?, r: AppRoute = route) =
        history.confirmed(listOf(r), mapOf(r.id to p)).values

    @Test fun fallbackAndRecovery() {
        for ((policy, label) in listOf(RouteFallback.BLOCK to "Без интернета", RouteFallback.DIRECT to "Напрямую")) {
            history.clear()
            val r = route.copy(fallback = policy)
            assertTrue(confirm(server, r).isEmpty())
            val failure = confirm(null, r).single()
            assertEquals(SwitchEvent(failure.ts, "А", label, SwitchKind.FAIL, "Нет доступных серверов", "Соц"), failure)
            assertTrue(confirm(null, r).isEmpty())
            val recovery = confirm(server, r).single()
            assertEquals(SwitchEvent(recovery.ts, label, "А", SwitchKind.PRIORITY, "Сервер снова доступен", "Соц"), recovery)
        }
    }

    @Test fun changedFallbackKeepsPreviousAction() {
        confirm(null)
        val event = confirm(null, route.copy(fallback = RouteFallback.DIRECT)).single()
        assertEquals("Без интернета", event.from)
        assertEquals("Напрямую", event.to)
        assertEquals(SwitchKind.SETTINGS, event.kind)
    }

    @Test fun onlyConfirmedTargetsAppear() {
        confirm(server)
        val targets = mutableMapOf(route.id to server)
        history.confirmed(listOf(route), targets)
        targets[route.id] = server.copy(name = "Б", address = "b.example")
        // Неудачную попытку ядро не подтвердило.
        val next = server.copy(name = "В", address = "c.example")
        targets[route.id] = next
        val change = RouteChoice(route, next, SwitchKind.FASTER, "быстрее на 120 мс")
        val event = history.confirmed(listOf(route), targets, listOf(change)).getValue(route.id)
        assertEquals(SwitchEvent(event.ts, "А", "В", change.kind, change.reason, "Соц"), event)
        assertTrue(confirm(next.copy(name = "Переименован")).isEmpty())
    }

    @Test fun stableRouteIdsAndActualTargets() {
        val second = route.copy(id = "other")
        val routes = listOf(route, second)
        val old = mapOf(route.id to server, second.id to server)
        assertTrue(history.confirmed(routes, old).isEmpty())
        val changed = server.copy(flow = "xtls-rprx-vision")
        assertEquals(server.id, changed.id)
        val events = history.confirmed(routes, old + (second.id to changed))
        assertEquals(setOf(second.id), events.keys)
        assertTrue(history.confirmed(routes, old + (second.id to changed.copy(name = "Новое имя"))).isEmpty())
    }

    @Test fun routeRenameAndRemoval() {
        confirm(server)
        assertTrue(confirm(server, route.copy(name = "Чат")).isEmpty())
        assertEquals("«Чат» → А", history.summary())
        val event = history.confirmed(emptyList(), emptyMap()).getValue(route.id)
        assertEquals("Чат", event.routeName)
        assertEquals("Маршрут удалён", event.to)
        assertTrue(history.confirmed(emptyList(), emptyMap()).isEmpty())
    }
}
