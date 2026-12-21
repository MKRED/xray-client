package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.Metric
import com.mkred.xrayclient.data.PingPoint
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.data.Stats

/** Один снимок истории на подключение. Никаких сетевых запросов до запуска VPN. */
internal class QuickStart(
    private val data: AppData,
    private val usable: List<Profile>,
    private val mobile: Boolean,
    history: Map<String, List<PingPoint>> = Stats.pings.value,
    private val now: Long = System.currentTimeMillis(),
) {
    private val delays = buildMap {
        for (p in usable) {
            val last = history[p.id]?.lastOrNull() ?: continue
            if (now - last.ts in 0L until 86_400_000L) put(p.id, last.delay)
        }
    }

    fun single(): Profile? = when (data.mode) {
        SelectionMode.MANUAL -> usable.firstOrNull { it.id == data.selectedId } ?: usable.firstOrNull()
        SelectionMode.PRIORITY -> fromBlocks(data.blocks)
        SelectionMode.FASTEST -> fromBlocks(listOf(Blocks.ANY)) ?: usable.firstOrNull()
        SelectionMode.ROUTES -> error("Для маршрутов серверы выбираются отдельно")
    }

    fun routes(): Map<String, Profile?> = data.routes.associate { it.id to fromBlocks(it.blocks) }

    private fun fromBlocks(blocks: List<PriorityBlock>): Profile? {
        for (block in blocks) {
            if (Blocks.skipReason(block, mobile) != null) continue
            val candidates = Blocks.candidates(block, data, usable)
            val known = candidates.filter { Blocks.passes(block, delays[it.id]) }
            val best = when (data.metric) {
                Metric.LATENCY -> known.minByOrNull { delays.getValue(it.id) }
                Metric.QUALITY -> known.maxByOrNull { Quality.of(it, delays, now = now, d = data).score }
            }
            if (best != null) return best
            // Не подменяем непроверенный приоритетный блок общим списком.
            candidates.firstOrNull { it.id !in delays }?.let { return it }
        }
        return null
    }
}
