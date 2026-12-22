package com.mkred.xrayclient.service

import com.mkred.xrayclient.core.XrayConfig
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Stats

/** Все методы вызываются под coreLock. Сохраняем соответствие до остановки
 * ядра, даже если между опросами подписка убрала один из серверов. */
internal class ServerTraffic {
    private data class Server(val id: String, val name: String)
    private val servers = mutableMapOf<String, Server>()
    private var active = emptySet<String>()

    fun select(profiles: Collection<Profile>) {
        active = profiles.mapTo(mutableSetOf()) { p ->
            XrayConfig.serverTag(p).also { servers[it] = Server(p.id, p.name) }
        }
    }

    fun read(raw: String, routing: Boolean, summary: (String, Long, Long) -> Unit): List<Stats.ServerTick> {
        val bytes = mutableMapOf<String, LongArray>()
        for (entry in raw.split(';')) {
            val parts = entry.split(',')
            if (parts.size != 3 || parts[0].startsWith("lo-")) continue
            val amount = parts[2].toLongOrNull() ?: continue
            val index = when (parts[1]) {
                "uplink" -> 0
                "downlink" -> 1
                else -> continue
            }
            bytes.getOrPut(parts[0]) { LongArray(2) }[index] += amount
        }
        if (routing) bytes.forEach { (tag, b) -> summary(tag, b[0], b[1]) }
        return (active + bytes.keys).mapNotNull { tag ->
            val p = servers[tag] ?: return@mapNotNull null // direct, block и служебные выходы
            val b = bytes[tag]
            val down = b?.get(1) ?: 0L
            val up = b?.get(0) ?: 0L
            Stats.ServerTick(p.id, p.name, down, up, tag in active && (!routing || down + up > 0))
        }
    }
}
