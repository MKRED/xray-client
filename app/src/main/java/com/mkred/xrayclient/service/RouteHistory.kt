package com.mkred.xrayclient.service

import com.mkred.xrayclient.core.ServerSelector.RouteChoice
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.SwitchEvent
import com.mkred.xrayclient.data.SwitchKind

/** Только состояния, принятые ядром. Запасное действие может измениться, пока сервер недоступен. */
internal class RouteHistory {
    private data class Target(val serverId: String?, val label: String)
    private var previous = emptyMap<String, Target>()

    fun clear() { previous = emptyMap() }

    fun confirmed(
        routes: List<AppRoute>,
        targets: Map<String, Profile?>,
        changes: List<RouteChoice> = emptyList(),
        cause: String? = null,
    ): List<SwitchEvent> {
        val before = previous
        previous = routes.associate { route ->
            val server = targets[route.id]
            val fallback = if (route.fallback == RouteFallback.DIRECT) "Напрямую" else "Без интернета"
            route.id to Target(server?.id, server?.name ?: fallback)
        }
        val now = System.currentTimeMillis()
        val choices = changes.associateBy { it.route.id }
        return routes.mapNotNull { route ->
            val from = before[route.id] ?: return@mapNotNull null
            val to = previous.getValue(route.id)
            if (from == to || (from.serverId != null && from.serverId == to.serverId)) return@mapNotNull null
            val choice = choices[route.id]
            val (kind, reason) = when {
                from.serverId == null && to.serverId == null ->
                    SwitchKind.SETTINGS to "Изменено запасное действие"
                to.serverId == null && route.blocks.isEmpty() ->
                    SwitchKind.SETTINGS to "Нет блоков серверов"
                to.serverId == null -> SwitchKind.FAIL to "Нет доступных серверов"
                from.serverId == null -> SwitchKind.PRIORITY to "Сервер снова доступен"
                choice == null -> SwitchKind.SETTINGS to "Обновлены маршруты"
                cause != null -> SwitchKind.SETTINGS to "$cause · ${choice.reason}"
                else -> choice.kind to choice.reason
            }
            SwitchEvent(now, from.label, to.label, kind, reason, route.name)
        }
    }
}
