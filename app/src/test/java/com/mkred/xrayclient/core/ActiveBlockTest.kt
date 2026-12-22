package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.BlockType
import com.mkred.xrayclient.data.PriorityBlock
import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveBlockTest {
    private val current = LinkParser.parse("hy2://p@current.example")!!
    private val other = LinkParser.parse("hy2://p@other.example")!!
    private val top = PriorityBlock("first", BlockType.MANUAL_SERVERS, maxPingMs = 100)
    private val lower = PriorityBlock("second", BlockType.SERVER, serverId = current.id)
    private val data = AppData(blocks = listOf(top, lower))
    private val usable = listOf(current, other)

    @Test fun onlyCurrentServerCountsEvenWhenAnotherServerPasses() {
        fun active(ms: Long) = Blocks.activeIndex(data.blocks, data, usable, false, current.id,
            mapOf(current.id to ms, other.id to 20L))

        assertEquals(1, active(150))
        assertEquals(1, active(100))
        assertEquals(0, active(99))
        assertEquals(-1, active(-1))
    }

    @Test fun routeUsesItsOwnBlockOrderAndNetworkConditions() {
        val route = listOf(lower.copy(id = "mobile", mobileOnly = true), top)
        val delays = mapOf(current.id to 50L)
        assertEquals(0, Blocks.activeIndex(route, data, usable, true, current.id, delays))
        assertEquals(1, Blocks.activeIndex(route, data, usable, false, current.id, delays))
        assertEquals(-1, Blocks.activeIndex(route, data, listOf(other), true, current.id, delays))
        assertEquals(-1, Blocks.activeIndex(route, data, usable, true, null, delays))
        assertEquals(-1, Blocks.activeIndex(route, data, usable, true, current.id, emptyMap()))
    }
}
