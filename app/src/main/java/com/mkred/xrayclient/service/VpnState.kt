package com.mkred.xrayclient.service

import com.mkred.xrayclient.data.RouteFallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnStatus { DISCONNECTED, CONNECTING, CONNECTED }

data class VpnState(
    val status: VpnStatus = VpnStatus.DISCONNECTED,
    val profileId: String? = null,
    val profileName: String? = null,
    val connectedAt: Long = 0,
    val message: String? = null,
    /** Режим «Маршруты»: id маршрута → id его сервера, null — рабочих серверов нет. */
    val routeServers: Map<String, String?> = emptyMap(),
    /** Запасное действие, фактически установленное вместо основного сервера. */
    val priorityFallback: RouteFallback? = null,
)

/** Общее состояние VPN: сервис пишет, интерфейс читает. */
object VpnStateHolder {
    private val _state = MutableStateFlow(VpnState())
    val state: StateFlow<VpnState> = _state.asStateFlow()

    fun set(transform: (VpnState) -> VpnState) {
        _state.value = transform(_state.value)
    }
}
