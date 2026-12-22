package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.BlockType
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.SwitchKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerSelectorTest {
    private val a = LinkParser.parse("hy2://p@a.example")!!.copy(subscriptionId = "sub")
    private val b = LinkParser.parse("hy2://p@b.example")!!.copy(subscriptionId = "sub")
    private val upper = PriorityBlock("a", BlockType.SERVER, serverId = a.id, maxPingMs = 200)
    private val lower = PriorityBlock("b", BlockType.SERVER, serverId = b.id)

    @Test fun returnsToSlowerHigherBlockOnFirstEligibleCheck() = runBlocking {
        suspend fun checkUpper(ms: Long) = ServerSelector.prioritize(
            listOf(upper, lower), b, hashMapOf(a.id to ms, b.id to 20L), listOf(a, b),
        )
        assertNull(checkUpper(-1))
        assertNull(checkUpper(200))
        val choice = checkUpper(150)
        assertEquals(a, choice?.profile)
        assertEquals(SwitchKind.PRIORITY, choice?.kind)
    }

    @Test fun smallGainInsideSameBlockDoesNotSwitch() = runBlocking {
        val group = PriorityBlock("group", BlockType.SUBSCRIPTION, subscriptionId = "sub")
        assertNull(ServerSelector.prioritize(
            listOf(group), b, hashMapOf(a.id to 80L, b.id to 100L), listOf(a, b),
        ))
    }
}
