package com.mkred.xrayclient.service

import com.mkred.xrayclient.core.XrayConfig
import com.mkred.xrayclient.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerTrafficTest {
    private val a = Profile("А", Protocol.VLESS, "a.example", 443, "test", link = "")
    private val b = a.copy(name = "Б", address = "b.example")

    @Test fun changeBetweenPollsKeepsEachServersBytes() {
        val meter = ServerTraffic()
        val ta = XrayConfig.serverTag(a)
        val tb = XrayConfig.serverTag(b)
        meter.select(listOf(a))
        meter.select(listOf(b))
        val ticks = meter.read(
            "$ta,uplink,9;$ta,downlink,110;$tb,downlink,40;$tb,uplink,8;lo-1,downlink,300;direct,uplink,99;",
            routing = false,
        ) { _, _, _ -> fail("Сводка нужна только в режиме маршрутов") }
        assertEquals(
            setOf(Stats.ServerTick(a.id, a.name, 110, 9, false), Stats.ServerTick(b.id, b.name, 40, 8, true)),
            ticks.toSet(),
        )
        assertEquals(Traffic(150, 17), Stats.addTraffic(ticks, 5))
        val rows = Stats.topServers(0).associateBy { it.id }
        assertEquals(Traffic(110, 9), rows.getValue(a.id).traffic)
        assertEquals(Traffic(40, 8), rows.getValue(b.id).traffic)
        assertEquals(5L, rows.getValue(b.id).seconds)
        assertEquals(0L, rows.getValue(a.id).seconds)
        meter.select(emptyList())
        val last = meter.read("$tb,downlink,7;", false) { _, _, _ -> }
        assertEquals(Traffic(7, 0), Stats.addTraffic(last, 0))
        assertEquals(5, Stats.speed.value.size)
        assertEquals(Traffic(157, 17), Stats.session.value)
    }

    @Test fun sharedTagNotCountedTwice() {
        val meter = ServerTraffic()
        meter.select(listOf(a, a, b))
        val ticks = meter.read("${XrayConfig.serverTag(a)},uplink,18;", true) { _, _, _ -> }
        assertEquals(2, ticks.size)
        assertEquals(Stats.ServerTick(a.id, a.name, 0, 18, true), ticks.single { it.active })
        assertEquals(b.id, ticks.single { !it.active }.id)
    }

    @Test fun historyPreservesMissingPartialAndZero() {
        val old = SwitchEvent(1, "А", "Б", SwitchKind.SETTINGS, "ручной выбор")
        for (event in listOf(old, old.copy(connections = 0), old.copy(connections = 9, closed = 3, routeName = "Чат"))) {
            val json = JSONObject(event.toJson().toString())
            assertEquals(event.connections != null, json.has("closed"))
            assertEquals(event, SwitchEvent.fromJson(json))
        }
    }
}
