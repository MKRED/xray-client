package com.mkred.xrayclient.update

import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.service.VpnState
import com.mkred.xrayclient.service.VpnStatus

/** null — явно разрешён прямой запрос. Ошибка запрещает любые запросы. */
internal fun updatePort(data: AppData, vpn: VpnState, proxy: Int?, ports: Map<String, Int>): Int? {
    if (!data.updateViaVpn || vpn.status == VpnStatus.DISCONNECTED) return null
    check(vpn.status == VpnStatus.CONNECTED) { "Дождитесь подключения VPN" }
    if (data.mode != SelectionMode.ROUTES) {
        check(vpn.routeServers.isEmpty()) { "Дождитесь смены режима VPN" }
        return checkNotNull(proxy) { "Прокси VPN недоступен" }
    }
    val route = data.routes.firstOrNull { it.id == data.updateRouteId }
        ?: error("Выберите маршрут для обновлений в настройках")
    check(route.id in vpn.routeServers) { "Маршрут ещё не готов" }
    if (vpn.routeServers[route.id] == null) {
        check(route.fallback == RouteFallback.DIRECT) { "В маршруте «${route.name}» нет доступных серверов" }
        return null
    }
    return checkNotNull(ports[route.id]) { "Прокси маршрута недоступен" }
}
