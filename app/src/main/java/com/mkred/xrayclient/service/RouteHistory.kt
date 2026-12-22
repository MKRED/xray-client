package com.mkred.xrayclient.service

import com.mkred.xrayclient.core.ServerSelector.RouteChoice
import com.mkred.xrayclient.core.XrayConfig
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.SwitchEvent
import com.mkred.xrayclient.data.SwitchKind

/** Только состояния, принятые ядром. Запасное действие может измениться, пока сервер недоступен. */
internal class RouteHistory {
    private data class Target(val serverTag: String?, val label: String, val routeName: String)
    private var previous = emptyMap<String, Target>()

    fun clear() { previous = emptyMap() }

    fun label(id: String?): String = previous[id]?.label ?: "Напрямую"

    fun summary(): String = previous.values.joinToString(", ") { "«${it.routeName}» → ${it.label}" }

    fun confirmed(
        routes: List<AppRoute>,
        targets: Map<String, Profile?>,
        changes: List<RouteChoice> = emptyList(),
        cause: String? = null,
    ): Map<String, SwitchEvent> {
        val before = previous
        previous = routes.associate { route ->
            val server = targets[route.id]
            val fallback = if (route.fallback == RouteFallback.DIRECT) "Напрямую" else "Без интернета"
            route.id to Target(server?.let(XrayConfig::serverTag), server?.name ?: fallback, route.name)
        }
        val now = System.currentTimeMillis()
        val choices = changes.associateBy { it.route.id }
        val events = routes.mapNotNull { route ->
            val from = before[route.id] ?: return@mapNotNull null
            val to = previous.getValue(route.id)
            if (from.serverTag == to.serverTag && (from.serverTag != null || from.label == to.label)) return@mapNotNull null
            val choice = choices[route.id]
            val (kind, reason) = when {
                from.serverTag == null && to.serverTag == null ->
                    SwitchKind.SETTINGS to "Изменено запасное действие"
                to.serverTag == null && route.blocks.isEmpty() ->
                    SwitchKind.SETTINGS to "Нет блоков серверов"
                to.serverTag == null -> SwitchKind.FAIL to "Нет доступных серверов"
                from.serverTag == null -> SwitchKind.PRIORITY to "Сервер снова доступен"
                choice == null -> SwitchKind.SETTINGS to "Обновлены маршруты"
                cause != null -> SwitchKind.SETTINGS to "$cause · ${choice.reason}"
                else -> choice.kind to choice.reason
            }
            route.id to SwitchEvent(now, from.label, to.label, kind, reason, route.name)
        }.toMap(mutableMapOf())
        for ((id, old) in before) {
            if (id !in previous) events[id] = SwitchEvent(
                now, old.label, "Маршрут удалён", SwitchKind.SETTINGS, "Изменён список маршрутов", old.routeName,
            )
        }
        return events
    }
}
