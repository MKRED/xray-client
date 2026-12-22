package com.mkred.xrayclient.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.mkred.xrayclient.R
import com.mkred.xrayclient.core.AppUids
import com.mkred.xrayclient.core.AutoCheck
import com.mkred.xrayclient.core.Blocks
import com.mkred.xrayclient.core.LocalNet
import com.mkred.xrayclient.core.Net
import com.mkred.xrayclient.core.NetworkState
import com.mkred.xrayclient.core.QuickStart
import com.mkred.xrayclient.core.ServerSelector
import com.mkred.xrayclient.core.XrayConfig
import com.mkred.xrayclient.core.XrayCore
import com.mkred.xrayclient.data.AppData
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.data.SplitMode
import com.mkred.xrayclient.data.Stats
import com.mkred.xrayclient.data.SwitchEvent
import com.mkred.xrayclient.data.SwitchKind
import com.mkred.xrayclient.log.AppLog
import com.mkred.xrayclient.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xraycore.Closure
import xraycore.Core
import xraycore.Shutdown

class XrayVpnService : VpnService() {

    companion object {
        private const val TAG = "XrayVpn"
        /** Полная проверка всех серверов: при включённом экране не чаще, чем раз в 3 мин. */
        private const val FULL_CHECK_SEC = 180
        /** При выключенном экране: текущий — раз в минуту, все — раз в 5 мин. */
        private const val SCREEN_OFF_CHECK_SEC = 60
        private const val FULL_CHECK_SCREEN_OFF_SEC = 300
        /** Опрос счётчиков трафика при выключенном экране. */
        private const val TRAFFIC_SCREEN_OFF_MS = 5_000L
        /** Статистика на диск раз в 5 мин, плюс при выключении экрана и отключении VPN. */
        private const val STATS_SAVE_MS = 300_000L
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_RESELECT = "reselect"
        private const val ACTION_RETUNNEL = "retunnel"
        private const val ACTION_RELOAD = "reload"
        private const val ACTION_GEO = "geo"
        private const val CHANNEL = "vpn"
        private const val NOTIFICATION_ID = 1

        fun start(ctx: Context) = send(ctx, ACTION_START)
        fun stop(ctx: Context) = send(ctx, ACTION_STOP)

        /** Пересобрать выбор сервера сейчас (например, после смены режима). */
        fun reselect(ctx: Context) {
            if (VpnStateHolder.state.value.status != VpnStatus.DISCONNECTED) send(ctx, ACTION_RESELECT)
        }

        /** Пересоздать VPN-интерфейс (после смены списка приложений), не отключаясь. */
        fun retunnel(ctx: Context) {
            if (VpnStateHolder.state.value.status == VpnStatus.CONNECTED) send(ctx, ACTION_RETUNNEL)
        }

        /** Изменились правила маршрутизации (QUIC, обход РФ): заменить их в работающем ядре. */
        fun reload(ctx: Context) {
            if (VpnStateHolder.state.value.status == VpnStatus.CONNECTED) send(ctx, ACTION_RELOAD)
        }

        /** Скачаны свежие базы обхода РФ: перечитать их в действующих правилах. */
        fun reloadGeo(ctx: Context) {
            if (VpnStateHolder.state.value.status == VpnStatus.CONNECTED) send(ctx, ACTION_GEO)
        }

        private fun send(ctx: Context, action: String) {
            val i = Intent(ctx, XrayVpnService::class.java).setAction(action)
            if (action == ACTION_START) ContextCompat.startForegroundService(ctx, i) else ctx.startService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var tun: ParcelFileDescriptor? = null
    private var controller: Core? = null
    private var current: Profile? = null
    /** Ядро запущено в режиме «Маршруты». */
    private var routing = false
    /** Сервер каждого маршрута по порядку маршрутов; null — рабочих нет, действует запасной вариант. */
    private val routeHistory = RouteHistory()
    private var trafficByServer = ServerTraffic()
    private var aliases = emptyMap<String, String?>()
    private var activeTags = emptyMap<String, String>()
    private val routeTargets = LinkedHashMap<String, Profile?>()
    /** Трафик по исходящим с прошлой сводки (маршруты): тег → (отправлено, получено). */
    private val tagTraffic = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
    private var monitor: Job? = null
    private var notifier: Job? = null
    private var traffic: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastMobile: Boolean? = null
    /** Порт локального прокси для запросов приложения через туннель. */
    private var localPort: Int? = null
    /** Защищает ядро: нельзя читать счётчики, пока оно останавливается. */
    private val coreLock = Any()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.i(TAG, "Команда: ${intent?.action ?: "запуск системой"}")
        when (intent?.action) {
            ACTION_STOP -> {
                scope.launch { shutdown() }
                return START_NOT_STICKY
            }
            ACTION_RESELECT -> scope.launch { reselect("изменены настройки") }
            ACTION_RETUNNEL -> scope.launch { retunnel() }
            ACTION_RELOAD -> scope.launch { reloadCore() }
            ACTION_GEO -> scope.launch { reloadGeo() }
            // ACTION_START, а также запуск системой («Постоянная VPN»)
            else -> {
                startForegroundCompat(getString(R.string.app_name), "Подключение…")
                scope.launch { connect() }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        AppLog.w(TAG, "Система отозвала VPN")
        // Система отозвала VPN (например, включили другой VPN)
        scope.launch { shutdown() }
    }

    override fun onDestroy() {
        AutoCheck.stop()
        com.mkred.xrayclient.core.SpeedSweep.stop()
        unwatchScreen()
        unwatchNetwork()
        stopCore()
        runCatching { tun?.close() }
        scope.cancel()
        VpnStateHolder.set { VpnState(message = it.message) }
        super.onDestroy()
    }

    // ---- подключение ----

    private suspend fun connect() = lock.withLock {
        if (tun != null) return@withLock
        VpnStateHolder.set { it.copy(status = VpnStatus.CONNECTING, message = "Выбор сервера…") }

        val data = AppStore.data.value
        AppLog.i(TAG, "Подключение: режим ${data.mode}, серверов ${AppStore.usable.value.size} из ${AppStore.profiles.value.size}")
        ServerSelector.reset()
        routeTargets.clear()
        routeHistory.clear()
        val quick = QuickStart(data, AppStore.usable.value, NetworkState.isMobile())
        val profile: Profile?
        val reason: String
        if (data.mode == SelectionMode.ROUTES) {
            when {
                !AppUids.supported -> { fail("Маршруты работают на Android 10 и новее"); return@withLock }
                data.routes.isEmpty() -> { fail("Добавьте маршрут на вкладке «Режим»"); return@withLock }
                AppStore.usable.value.isEmpty() -> { fail("Нет серверов — добавьте подписку"); return@withLock }
            }
            routeTargets.putAll(quick.routes())
            profile = mainProfile()
            reason = routesSummary()
        } else {
            profile = quick.single()
            if (profile == null && data.mode != SelectionMode.PRIORITY) {
                fail("Нет серверов — добавьте подписку")
                return@withLock
            }
            reason = if (data.mode == SelectionMode.MANUAL) "ручной выбор" else "быстрый старт"
        }

        AppLog.i(TAG, "Начальный выбор: $reason")
        val iface = runCatching { establish() }
            .onFailure { AppLog.e(TAG, "establish()", it) }
            .getOrNull() ?: run {
            fail("Не удалось создать VPN-интерфейс")
            return@withLock
        }
        tun = iface
        controller = XrayCore.newCore().also { XrayCore.live = it }
        localPort = runCatching { Net.freePort() }.getOrNull()

        if (!startCore(profile)) {
            fail(VpnStateHolder.state.value.message ?: "Xray не запустился: проверьте сервер")
            return@withLock
        }
        Stats.startSession()
        Stats.recordSwitch(
            SwitchEvent(
                System.currentTimeMillis(), null, profile?.name ?: VpnStateHolder.state.value.priorityFallback?.title ?: "нет серверов", SwitchKind.CONNECT,
                "режим «${modeName(data.mode)}» · $reason",
            ),
        )
        startMonitor()
    }

    private fun establish(): ParcelFileDescriptor? = Builder()
        .setSession(getString(R.string.app_name))
        .setMtu(XrayConfig.MTU)
        .addAddress("10.10.14.1", 30)
        .addAddress("fd00:10:10:14::1", 126)
        .applyRoutes()
        .addDnsServer("1.1.1.1")
        .addDnsServer("8.8.8.8")
        .applySplitTunneling()
        .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setMetered(false) }
        .establish()

    /**
     * Весь трафик в туннель; с «Локальной сетью мимо VPN» — кроме частных адресов,
     * чтобы роутер, принтер, NAS и телевизоры были доступны напрямую и не обрывались
     * при переключении сервера.
     */
    private fun Builder.applyRoutes(): Builder {
        if (!AppStore.data.value.bypassLan) {
            addRoute("0.0.0.0", 0)
            addRoute("::", 0)
            return this
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addRoute("0.0.0.0", 0)
            addRoute("::", 0)
            (LocalNet.V4 + LocalNet.V6).map(LocalNet::parse).forEach {
                excludeRoute(android.net.IpPrefix(it.address, it.prefix))
            }
        } else {
            (LocalNet.complement(LocalNet.V4, 32) + LocalNet.complement(LocalNet.V6, 128))
                .forEach { addRoute(it.address, it.prefix) }
        }
        AppLog.i(TAG, "Локальная сеть — мимо VPN")
        return this
    }

    /**
     * Какие приложения идут через VPN. Само приложение (и ядро Xray внутри него)
     * всегда идёт мимо туннеля, иначе трафик ядра зациклится.
     * Android не позволяет смешивать allowed и disallowed в одном интерфейсе.
     */
    private fun Builder.applySplitTunneling(): Builder {
        val d = AppStore.data.value
        if (d.mode == SelectionMode.ROUTES && AppUids.supported) return applyRouteApps()
        val apps = d.splitApps - packageName
        when (d.splitMode) {
            SplitMode.ONLY_SELECTED -> {
                var added = 0
                apps.forEach { pkg ->
                    runCatching { addAllowedApplication(pkg); added++ }
                        .onFailure { AppLog.w(TAG, "Приложение не найдено: $pkg") }
                }
                if (added == 0) {
                    AppLog.w(TAG, "Список «только выбранные» пуст — через VPN пойдут все приложения")
                    addDisallowedApplication(packageName)
                } else {
                    AppLog.i(TAG, "Через VPN только выбранные приложения: $added")
                }
            }
            SplitMode.BYPASS_SELECTED -> {
                addDisallowedApplication(packageName)
                var added = 0
                apps.forEach { pkg ->
                    runCatching { addDisallowedApplication(pkg); added++ }
                        .onFailure { AppLog.w(TAG, "Приложение не найдено: $pkg") }
                }
                AppLog.i(TAG, "Мимо VPN приложений: $added")
            }
            SplitMode.ALL -> {
                addDisallowedApplication(packageName)
                AppLog.i(TAG, "Через VPN все приложения")
            }
        }
        return this
    }

    /**
     * Маршруты: в туннель идут только приложения маршрутов, если «Остальные» — напрямую;
     * иначе все. Какое приложение куда — решает ядро по правилам с uid.
     */
    private fun Builder.applyRouteApps(): Builder {
        val d = AppStore.data.value
        if (d.routes.any { it.id == d.restRouteId }) {
            addDisallowedApplication(packageName)
            AppLog.i(TAG, "Маршруты: через VPN все приложения, остальные — как «${d.routes.first { it.id == d.restRouteId }.name}»")
            return this
        }
        var added = 0
        (d.routes.flatMap { it.apps }.distinct() - packageName).forEach { pkg ->
            runCatching { addAllowedApplication(pkg); added++ }
                .onFailure { AppLog.w(TAG, "Приложение не найдено: $pkg") }
        }
        if (added == 0) {
            AppLog.w(TAG, "В маршрутах нет приложений — туннель пропускает всё напрямую")
            addDisallowedApplication(packageName)
        } else {
            AppLog.i(TAG, "Маршруты: через VPN приложений $added, остальные — напрямую")
        }
        return this
    }

    private suspend fun reloadCore() = lock.withLock {
        if (tun == null) return@withLock
        if (modeChanged()) return@withLock rebuild()
        if (rulesLive()) return@withLock
        AppLog.i(TAG, "Перезапуск ядра (изменились правила маршрутизации)")
        stopCore()
        startCore(current)
    }

    /**
     * QUIC и обход РФ: правила заменяются в работающем ядре, интерфейс и открытые
     * соединения не трогаются. false — не вышло, нужен перезапуск ядра. Вызывать под [lock].
     */
    private fun rulesLive(): Boolean = synchronized(coreLock) {
        val c = controller ?: return false
        if (!c.isRunning) return false
        val d = AppStore.data.value
        val plan = if (routing) XrayConfig.Routes(d.routes.associate { r -> r.id to AppUids.uids(this, r.apps) }) else null
        val targets = if (routing) XrayConfig.routeTags(d, routeTargets)
            else mapOf(XrayConfig.BALANCER to XrayConfig.mainTag(current, VpnStateHolder.state.value.priorityFallback ?: RouteFallback.BLOCK))
        runCatching { c.setRouting(XrayConfig.routing(d.bypassRu, d.blockQuic, plan, targets).toString()) }
            .onSuccess { AppLog.i(TAG, "Правила изменены без перезапуска ядра, открытые соединения сохранены") }
            .onFailure { AppLog.w(TAG, "Правила на ходу не применились (${it.message}), перезапуск ядра") }
            .isSuccess
    }

    /** Свежие базы обхода РФ перечитываются в действующих правилах; не вышло — перезапуск ядра. */
    private suspend fun reloadGeo() = lock.withLock {
        if (tun == null) return@withLock
        runCatching { xraycore.Xraycore.reloadGeo() }
            .onSuccess { AppLog.i(TAG, "Базы обхода РФ перечитаны без перезапуска ядра") }
            .onFailure {
                AppLog.w(TAG, "Базы не перечитались на ходу (${it.message}), перезапуск ядра")
                stopCore()
                startCore(current)
            }
    }

    /** Новый интерфейс с текущими настройками приложений; ядро перезапускается на том же сервере. */
    private suspend fun retunnel() = lock.withLock {
        if (tun == null) return@withLock
        AppLog.i(TAG, "Пересоздание VPN-интерфейса (изменились приложения)")
        rebuild()
    }

    /** Включили или выключили режим «Маршруты» на ходу: у него свои правила и список приложений. */
    private fun modeChanged() = (AppStore.data.value.mode == SelectionMode.ROUTES && AppUids.supported) != routing

    /** Новый интерфейс и ядро под текущий режим. Вызывать под [lock]. */
    private suspend fun rebuild() {
        val routes = AppStore.data.value.mode == SelectionMode.ROUTES && AppUids.supported
        val p: Profile? = when {
            routes -> { refreshRoutes(); mainProfile() }
            routing || current == null -> {
                routeTargets.clear()
                val choice = ServerSelector.pick(null) ?: return
                choice.profile
            }
            else -> current
        }
        val fresh = runCatching { establish() }
            .onFailure { AppLog.e(TAG, "establish()", it) }
            .getOrNull() ?: return
        val stopped = stopCore()
        val old = tun
        tun = fresh
        startCore(p, stopped = stopped)
        runCatching { old?.close() }
    }

    /**
     * Запуск ядра со всеми рабочими серверами сразу; новые соединения идут на [p].
     * Дальше сервер меняется через [switchTo] без перезапуска.
     */
    private fun startCore(
        p: Profile?,
        changes: List<ServerSelector.RouteChoice> = emptyList(),
        cause: String? = null,
        stopped: Shutdown? = null,
    ): Boolean {
        val fd = tun?.fd ?: return false
        val c = controller ?: return false
        val d = AppStore.data.value
        val routes = d.mode == SelectionMode.ROUTES && AppUids.supported
        val oldAliases = aliases
        val oldTags = activeTags
        val oldMode = routing
        val before = if (routing) routeHistory.summary() else current?.name ?: VpnStateHolder.state.value.priorityFallback?.title
        val fallback = if (d.mode == SelectionMode.PRIORITY) d.priorityFallback else RouteFallback.BLOCK
        return try {
            val chosen = listOfNotNull(p) + routeTargets.values.filterNotNull()
            val servers = AppStore.usable.value + chosen
            if (p != null) AppLog.i(TAG, "Запуск ядра: «${p.name}» ${p.protocol} ${p.address}:${p.port} ${p.network}/${p.security}, серверов в ядре: ${servers.size}")
            else AppLog.i(TAG, "Запуск ядра без основного сервера, серверов в ядре: ${servers.size}")
            val plan = if (routes) XrayConfig.Routes(
                d.routes.associate { r -> r.id to AppUids.uids(this, r.apps) },
            ) else null
            val ports = mutableMapOf<String, Int>()
            for (id in plan?.uids?.keys.orEmpty()) {
                val port = runCatching { Net.freePort() }.getOrNull() ?: continue
                if (port != localPort && port !in ports.values) ports[id] = port
            }
            val targets = if (routes) XrayConfig.routeTags(d, routeTargets)
                else mapOf(XrayConfig.BALANCER to XrayConfig.mainTag(p, fallback))
            if (routes) AppUids.attach(this) else AppUids.detach()
            synchronized(coreLock) {
                fun start(list: List<Profile>) = c.start(XrayConfig.forVpn(list, d.logLevel, localPort, d.bypassRu, d.blockQuic, plan, targets, ports), fd)
                try {
                    start(servers)
                } catch (e: Exception) {
                    // Один сервер с параметрами, которые ядро не принимает, не должен мешать подключиться
                    AppLog.w(TAG, "Ядро не приняло список серверов (${e.message}), запуск только с выбранными")
                    start(chosen)
                }
                routing = routes
                try {
                    targets.forEach { (balancer, tag) -> c.use(balancer, tag) }
                    activeTags = targets
                    trafficByServer = ServerTraffic().apply { select(chosen) }
                    aliases = if (routes) XrayConfig.routeAliases(d, routeTargets) else emptyMap()
                } catch (e: Exception) {
                    runCatching { c.stop() }
                    throw e
                }
            }
            Net.routePorts = ports
            Net.proxyPort = localPort
            AppLog.i(TAG, "Ядро запущено")
            markConnected(p, fallback.takeIf { !routes && p == null })
            // При смене состава приложений Android требует новый интерфейс.
            // Из отчётов остановленного ядра берём только изменившиеся цели.
            val reports = if (stopped == null) emptyMap() else oldTags.mapNotNull { (key, tag) ->
                if (oldMode == routes && targets[key] == tag) null else stopped.report(key)?.let { key to it }
            }.toMap()
            if (stopped != null && (oldMode != routes || !routes && reports.isNotEmpty())) {
                recordRoutes(d, changes, cause)
                val after = if (routes) routeHistory.summary() else p?.name ?: fallback.title
                recordSwitch(SwitchEvent(System.currentTimeMillis(), before, after, SwitchKind.SETTINGS,
                    if (oldMode != routes) "Изменён режим выбора" else "Обновлены настройки"), reports.values.toList())
            } else {
                recordRoutes(d, changes, cause, reports, oldAliases)
            }
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "Ядро не запустилось: ${e.message}", e)
            VpnStateHolder.set { it.copy(message = "Ошибка ядра: ${e.message}") }
            false
        }
    }

    private fun markConnected(p: Profile?, fallback: RouteFallback? = null) {
        current = p
        val servers = if (routing) routeTargets.mapValues { it.value?.id } else emptyMap()
        VpnStateHolder.set {
            it.copy(
                status = VpnStatus.CONNECTED,
                profileId = p?.id,
                profileName = p?.name,
                connectedAt = if (it.connectedAt == 0L) System.currentTimeMillis() else it.connectedAt,
                message = null,
                routeServers = servers,
                priorityFallback = fallback,
            )
        }
        updateNotification()
    }

    // ---- маршруты ----

    private fun route(id: String?): AppRoute? = id?.let { r -> AppStore.data.value.routes.firstOrNull { it.id == r } }

    /** Выбрать серверы всех маршрутов заново (подключение, пересборка). */
    private suspend fun refreshRoutes() {
        val routes = AppStore.data.value.routes
        val known = HashMap(routeTargets.filterKeys { id -> routes.any { it.id == id } })
        ServerSelector.pickRoutes(known, immediate = true).forEach { known[it.route.id] = it.profile }
        routeTargets.clear()
        routes.forEach { routeTargets[it.id] = known[it.id] }
        AppLog.i(TAG, "Маршруты: ${routesSummary()}")
    }

    private fun routesSummary() = AppStore.data.value.routes.joinToString(", ") { r ->
        "«${r.name}» → ${routeTargets[r.id]?.let { "«${it.name}»" } ?: fallbackName(r)}"
    }

    private fun fallbackName(r: AppRoute) =
        if (r.fallback == RouteFallback.DIRECT) "напрямую (нет серверов)" else "без интернета (нет серверов)"

    /** Основной сервер: у маршрута «Остальных», иначе первый работающий. Для уведомления и запросов приложения. */
    private fun mainProfile(): Profile? =
        route(AppStore.data.value.restRouteId)?.let { routeTargets[it.id] }
            ?: routeTargets.values.firstOrNull { it != null }

    private fun recordSwitch(event: SwitchEvent, reports: List<Closure>) {
        val total = reports.sumOf { it.total() }
        var row = event.copy(connections = total, closed = reports.sumOf { it.closed() })
        Stats.recordSwitch(row)
        if (row.closed == total) return
        // Xray завершает старые сеансы асинхронно. В ожидании не держим coreLock.
        scope.launch {
            var interval = 25L
            try {
                while (isActive && row.closed < total) {
                    delay(interval)
                    val closed = reports.sumOf { it.closed() }
                    if (closed != row.closed) row = Stats.confirmClosed(row, closed) ?: return@launch
                    interval = (interval * 2).coerceAtMost(1_000L)
                }
            } finally {
                // Службу могли остановить во время delay сразу после смены цели.
                val closed = reports.sumOf { it.closed() }
                if (closed != row.closed) Stats.confirmClosed(row, closed)
            }
        }
    }

    private fun recordRoutes(
        data: AppData, changes: List<ServerSelector.RouteChoice>, cause: String?,
        reports: Map<String, Closure> = emptyMap(), oldAliases: Map<String, String?> = emptyMap(),
    ) {
        if (!routing) return routeHistory.clear()
        val oldNames = oldAliases.mapValues { routeHistory.label(it.value) }
        val events = routeHistory.confirmed(data.routes, routeTargets, changes, cause)
        val groups = reports.toMutableMap()
        for ((id, event) in events) {
            val batch = mutableListOf<Closure>()
            groups.remove(XrayConfig.routeTag(id))?.let(batch::add)
            for ((alias, owner) in oldAliases) {
                // При восстановлении у локального прокси могло не быть сервера.
                val affected = owner?.takeIf { it in events } ?: aliases[alias]
                if (affected == id) groups.remove(alias)?.let(batch::add)
            }
            if (batch.isEmpty()) Stats.recordSwitch(event) else recordSwitch(event, batch)
        }
        // Поменялся сам маршрут остальных приложений или локального прокси.
        for ((alias, report) in groups) {
            if (alias !in aliases) continue
            val name = if (alias == XrayConfig.REST) "Остальные приложения" else "Локальный прокси"
            val from = oldNames.getValue(alias)
            val to = routeHistory.label(aliases[alias])
            recordSwitch(SwitchEvent(System.currentTimeMillis(), from, to, SwitchKind.SETTINGS,
                cause ?: "Изменён маршрут", name), listOf(report))
        }
    }

    private fun applyRouteTargets(c: Core, data: AppData): Map<String, Closure> {
        for (p in routeTargets.values.filterNotNull()) {
            if (!c.hasOutbound(XrayConfig.serverTag(p))) c.addOutbound(XrayConfig.serverOutbound(p))
        }
        // Сначала проверяем весь план. Ошибка профиля не должна обрывать другие маршруты.
        val targets = XrayConfig.routeTags(data, routeTargets)
        for ((balancer, tag) in targets) {
            check(c.current(balancer).isNotEmpty() && c.hasOutbound(tag)) { "Недоступен маршрут $balancer → $tag" }
        }
        val reports = targets.mapNotNull { (balancer, tag) ->
            c.switchTarget(balancer, tag)?.let { balancer to it }
        }.toMap()
        activeTags = targets
        trafficByServer.select(routeTargets.values.filterNotNull())
        aliases = XrayConfig.routeAliases(data, routeTargets)
        return reports
    }

    /** «сервер ↑отправлено ↓получено» с прошлой сводки; null — трафика не было. */
    private fun trafficSummary(): String? {
        val snap = tagTraffic.keys.toList().associateWith { tagTraffic.remove(it) ?: (0L to 0L) }
            .filterValues { it.first + it.second >= 1024 }
        if (snap.isEmpty()) return null
        val names = (AppStore.usable.value + routeTargets.values.filterNotNull()).associateBy({ XrayConfig.serverTag(it) }, { it.name })
        fun mb(b: Long) = "%.1f".format(b / 1_048_576.0)
        return snap.entries.sortedByDescending { it.value.first + it.value.second }.joinToString(", ") { (tag, t) ->
            "${names[tag]?.let { "«$it»" } ?: tag} ↑${mb(t.first)} МБ ↓${mb(t.second)} МБ"
        }
    }

    /** Проверка маршрутов: каждый переходит на свой лучший сервер без перезапуска ядра. */
    private suspend fun reselectRoutes(cause: String?) {
        val routes = AppStore.data.value.routes
        // Маршрут добавлен или удалён — нужны новые правила и балансировщики
        if (routes.map { it.id } != routeTargets.keys.toList()) {
            AppLog.i(TAG, "Изменился список маршрутов — пересборка")
            rebuild()
            return
        }
        val changes = ServerSelector.pickRoutes(HashMap(routeTargets), immediate = cause != null)
        applyChanges(changes, cause)
    }

    private fun applyChanges(changes: List<ServerSelector.RouteChoice>, cause: String?) {
        if (changes.isEmpty() && cause == null) return
        val data = AppStore.data.value
        val previous = LinkedHashMap(routeTargets)
        changes.forEach { routeTargets[it.route.id] = it.profile }
        // Настройки могут изменить запасное действие и без смены сервера.
        val oldAliases = aliases
        var reports = emptyMap<String, Closure>()
        val live = try {
            withRunningCore { reports = applyRouteTargets(it, data) }
        } catch (e: Exception) {
            routeTargets.clear()
            routeTargets.putAll(previous)
            AppLog.w(TAG, "Не удалось переключить маршруты: ${e.message}")
            VpnStateHolder.set { it.copy(message = "Не удалось переключить маршруты") }
            return
        }
        if (live) {
            markConnected(mainProfile())
            recordRoutes(data, changes, cause, reports, oldAliases)
        } else {
            stopCore()
            if (!startCore(mainProfile(), changes, cause)) {
                routeTargets.clear()
                routeTargets.putAll(previous)
            }
        }
    }

    /** Ядро сначала назначает новую цель, затем закрывает соединения прежней. */
    private fun switchTo(p: Profile?, kind: SwitchKind, reason: String) {
        val data = AppStore.data.value
        val fallback = if (data.mode == SelectionMode.PRIORITY) data.priorityFallback else RouteFallback.BLOCK
        val from = current?.name ?: VpnStateHolder.state.value.priorityFallback?.title
        val to = p?.name ?: fallback.title
        var report: Closure? = null
        val live = try {
            withRunningCore { c ->
                val tag = XrayConfig.mainTag(p, fallback)
                if (p != null && !c.hasOutbound(tag)) c.addOutbound(XrayConfig.serverOutbound(p))
                report = c.switchTarget(XrayConfig.BALANCER, tag)
                activeTags = mapOf(XrayConfig.BALANCER to tag)
                trafficByServer.select(listOfNotNull(p))
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Не удалось переключиться на $to: ${e.message}")
            VpnStateHolder.set { it.copy(message = "Не удалось переключиться на $to") }
            return
        }
        if (live) {
            markConnected(p, fallback.takeIf { p == null })
        } else {
            stopCore()
            if (!startCore(p)) {
                VpnStateHolder.set { it.copy(message = "Не удалось переключиться на $to") }
                return
            }
        }
        if (live && report == null) return
        val event = SwitchEvent(System.currentTimeMillis(), from, to, kind, reason)
        report?.let { recordSwitch(event, listOf(it)) } ?: Stats.recordSwitch(event)
    }

    /** Запуск нужен только при остановленном ядре. Ошибку смены сервера обрабатывает вызывающий код. */
    private fun withRunningCore(action: (Core) -> Unit): Boolean = synchronized(coreLock) {
        val c = controller ?: return false
        if (!c.isRunning) return false
        action(c)
        true
    }

    private fun stopCore(): Shutdown? = synchronized(coreLock) {
        Net.routePorts = emptyMap()
        Net.proxyPort = null
        if (controller?.isRunning == true) queryTraffic(0)
        runCatching { controller?.stopWithReport() }
            .onFailure { AppLog.w(TAG, "Ошибка остановки ядра", it) }.getOrNull()
    }

    /**
     * @param cause null — плановая проверка; иначе причина внеплановой (настройки, сеть):
     *              тогда переключаемся сразу, без ожидания подтверждения.
     */
    private suspend fun reselect(cause: String? = null) = lock.withLock {
        if (tun == null) return@withLock
        if (modeChanged()) {
            AppLog.i(TAG, "Сменился режим — пересборка")
            return@withLock rebuild()
        }
        if (routing) return@withLock reselectRoutes(cause)
        val data = AppStore.data.value
        val active = VpnStateHolder.state.value.priorityFallback
        val usable = AppStore.usable.value
        val mobile = NetworkState.isMobile()
        val previous = current
        // Не оставляем трафик на исключённом сервере или старом запасном
        // действии, пока идёт проверка. Неизвестную задержку проверим ниже.
        if (data.mode == SelectionMode.PRIORITY) {
            if (previous != null && cause != null && !Blocks.allows(data, usable, mobile, previous, AppStore.delays.value[previous.id])) {
                switchTo(QuickStart(data, usable, mobile).single(), SwitchKind.SETTINGS, cause)
            } else if (active != null && active != data.priorityFallback) {
                switchTo(null, SwitchKind.SETTINGS, "изменено запасное действие")
            }
        } else if (active == RouteFallback.DIRECT) {
            switchTo(null, SwitchKind.SETTINGS, "прямой доступ отключён")
        }
        val choice = ServerSelector.pick(current, immediate = cause != null) ?: return@withLock
        val latest = AppStore.data.value
        if (data.mode != latest.mode || data.blocks != latest.blocks || usable != AppStore.usable.value ||
            mobile != NetworkState.isMobile()) return@withLock
        if (choice.profile == null && VpnStateHolder.state.value.priorityFallback == latest.priorityFallback) return@withLock
        val kind = when {
            cause != null -> SwitchKind.SETTINGS
            active != null && choice.profile != null -> SwitchKind.PRIORITY
            else -> choice.kind
        }
        switchTo(choice.profile, kind, if (cause == null) choice.reason else "$cause · ${choice.reason}")
    }

    /**
     * Забираем счётчики трафика прокси из ядра: раз в секунду, при выключенном экране — раз в 5 с
     * (график скорости никто не видит, а итог трафика от этого не меняется).
     */
    private fun startTraffic() {
        traffic?.cancel()
        traffic = scope.launch {
            var lastSave = System.currentTimeMillis()
            var lastQuery = System.currentTimeMillis()
            while (isActive) {
                delay(if (AutoCheck.screenOn) 1000L else TRAFFIC_SCREEN_OFF_MS)
                val now = System.currentTimeMillis()
                val seconds = ((now - lastQuery + 500) / 1000).toInt().coerceIn(1, 60)
                lastQuery = now
                val (down, up) = queryTraffic(seconds)
                // Автопроверка и обход считают по секундам — раскладываем среднее
                val d1 = down / seconds
                val u1 = up / seconds
                repeat(seconds.coerceAtMost(20)) {
                    AutoCheck.onSecond(d1, u1)
                    com.mkred.xrayclient.core.SpeedSweep.onSecond(d1)
                }
                if (now - lastSave > STATS_SAVE_MS) {
                    Stats.save()
                    lastSave = now
                }
            }
        }
    }

    private fun queryTraffic(seconds: Int) = synchronized(coreLock) {
        val c = controller
        val raw = if (c != null && c.isRunning) runCatching { c.queryTraffic() }.getOrDefault("") else ""
        val ticks = trafficByServer.read(raw, routing) { tag, up, down ->
            tagTraffic.compute(tag) { _, old -> (old?.first ?: 0L) + up to (old?.second ?: 0L) + down }
        }
        Stats.addTraffic(ticks, seconds)
    }

    private fun modeName(m: SelectionMode) = when (m) {
        SelectionMode.FASTEST -> "Быстрый"
        SelectionMode.PRIORITY -> "По приоритету"
        SelectionMode.MANUAL -> "Вручную"
        SelectionMode.ROUTES -> "Маршруты"
    }

    /** Периодическая проверка: переключаемся, если текущий упал или нашёлся лучше. */
    /** Уведомление следит за режимом и пингом текущего сервера. */
    private fun startNotifier() {
        notifier?.cancel()
        notifier = scope.launch {
            combine(AppStore.data, AppStore.delays, VpnStateHolder.state, Stats.speeds) { d, delays, st, speeds ->
                listOf(d.mode, d.metric, st.profileId, st.profileId?.let { delays[it] }, st.profileId?.let { speeds[it]?.lastOrNull() },
                    st.routeServers, st.routeServers.values.map { id -> id?.let { delays[it] } })
            }
                .distinctUntilChanged()
                .collect { if (VpnStateHolder.state.value.status == VpnStatus.CONNECTED) updateNotification() }
        }
    }

    /** Следим за сменой Wi-Fi ↔ мобильная сеть: от неё зависят блоки «только в мобильной сети». */
    private fun watchNetwork() {
        if (networkCallback != null) return
        lastMobile = NetworkState.isMobile()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val mobile = NetworkState.isMobile()
                if (mobile == lastMobile) return
                lastMobile = mobile
                AppLog.i(TAG, "Сеть: ${if (mobile) "мобильная" else "Wi-Fi/другая"}")
                val d = AppStore.data.value
                val mobileBlocks = when (d.mode) {
                    SelectionMode.PRIORITY -> d.blocks.any { it.mobileOnly }
                    SelectionMode.ROUTES -> d.routes.any { r -> r.blocks.any { it.mobileOnly } }
                    else -> false
                }
                if (mobileBlocks) {
                    scope.launch { reselect("сменилась сеть") }
                }
            }
        }
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb) }
            .onSuccess { networkCallback = cb }
            .onFailure { AppLog.w(TAG, "Не удалось следить за сетью", it) }
    }

    private fun unwatchNetwork() {
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        networkCallback = null
    }

    private val autoHost = object : AutoCheck.Host {
        override val current: Profile? get() = this@XrayVpnService.current
        override suspend fun switchTo(p: Profile, kind: SwitchKind, reason: String) {
            lock.withLock {
                val d = AppStore.data.value
                if (tun == null || routing || current == null || current?.id == p.id || d.mode == SelectionMode.MANUAL) return@withLock
                if (d.mode == SelectionMode.PRIORITY) {
                    val delay = AppStore.delays.value[p.id] ?: return@withLock
                    if (!Blocks.allows(d, AppStore.usable.value, NetworkState.isMobile(), p, delay)) return@withLock
                }
                this@XrayVpnService.switchTo(p, kind, reason)
            }
        }
    }

    private var screenReceiver: android.content.BroadcastReceiver? = null

    /** Экран включили — сразу проверяем, выключили — проверяем реже. */
    private fun watchScreen() {
        if (screenReceiver != null) return
        AutoCheck.screenOn = getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    Intent.ACTION_SCREEN_ON -> { AutoCheck.screenOn = true; AutoCheck.requestProbe() }
                    Intent.ACTION_SCREEN_OFF -> {
                        AutoCheck.screenOn = false
                        scope.launch(Dispatchers.IO) { Stats.save() }
                    }
                }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching { ContextCompat.registerReceiver(this, r, f, ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onSuccess { screenReceiver = r }
    }

    private fun unwatchScreen() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
    }

    /** Сетевые замеры вне lock: пользователь может сразу сменить сервер или режим.
     * Перед переключением проверяем, что выбор ещё актуален для этой сессии.
     */
    private suspend fun verifyStart() {
        val data = AppStore.data.value
        if (data.mode == SelectionMode.MANUAL) return
        val mobile = NetworkState.isMobile()
        val initial = VpnStateHolder.state.value
        val delays = HashMap<String, Long>()
        val reason = "проверка после быстрого старта"
        val changes = data.routes.takeIf { data.mode == SelectionMode.ROUTES }.orEmpty().map { route ->
            val p = ServerSelector.verifyStart(route.blocks, delays)
            ServerSelector.RouteChoice(route, p, if (p == null) SwitchKind.FAIL else SwitchKind.FASTER, reason)
        }
        val best = when (data.mode) {
            SelectionMode.FASTEST -> ServerSelector.verifyStart(listOf(Blocks.ANY), delays)
            SelectionMode.PRIORITY -> ServerSelector.verifyStart(data.blocks, delays)
            else -> null
        }
        lock.withLock {
            val live = VpnStateHolder.state.value
            if (tun == null || live.connectedAt != initial.connectedAt || live.profileId != initial.profileId ||
                live.routeServers != initial.routeServers || live.priorityFallback != initial.priorityFallback || modeChanged()) return
            if (data !== AppStore.data.value || mobile != NetworkState.isMobile()) {
                AppLog.i(TAG, "Настройки или сеть изменились, пропускаю устаревший результат")
                return
            }
            if (routing) {
                applyChanges(changes.filter { it.profile != routeTargets[it.route.id] }, null)
            } else if (data.mode == SelectionMode.PRIORITY && best == null && current != null) {
                switchTo(null, SwitchKind.FAIL, reason)
            } else if (best != null && best != current) {
                switchTo(best, SwitchKind.FASTER, reason)
            }
        }
    }

    private fun startMonitor() {
        startNotifier()
        startTraffic()
        watchNetwork()
        watchScreen()
        AutoCheck.start(scope, autoHost)
        com.mkred.xrayclient.core.SpeedSweep.start(scope)
        monitor?.cancel()
        monitor = scope.launch {
            // Первый проход без порога переключения: стартовая цель была предварительной.
            if (AppStore.data.value.mode != SelectionMode.MANUAL) {
                runCatching { verifyStart() }.onFailure {
                    if (isActive) AppLog.w(TAG, "Проверка после быстрого старта: ${it.message}")
                }
            }
            // Пинг всех серверов — TLS-рукопожатие с каждым (через ядро VPN), поэтому часто
            // проверяем только текущий, а все — реже. Упавший текущий — сразу полная проверка.
            var lastFull = System.currentTimeMillis()
            while (isActive) {
                val screenOn = AutoCheck.screenOn
                val interval = AppStore.data.value.checkIntervalSec.coerceAtLeast(10)
                delay((if (screenOn) interval else SCREEN_OFF_CHECK_SEC) * 1000L)
                val d = AppStore.data.value
                val now = System.currentTimeMillis()
                val fullEvery = (if (AutoCheck.screenOn) maxOf(FULL_CHECK_SEC, interval) else FULL_CHECK_SCREEN_OFF_SEC) * 1000L
                runCatching {
                    if (routing) {
                        AppUids.drainSummary(this@XrayVpnService) { pkg ->
                            AppStore.data.value.routes.firstOrNull { pkg in it.apps }?.let { "«${it.name}»" }
                        }?.let { AppLog.i(TAG, "Соединения по приложениям: $it") }
                        trafficSummary()?.let { AppLog.i(TAG, "Трафик по серверам: $it") }
                        // Маршрут без серверов ждёт не дольше минуты; иначе — как обычно
                        // Маршрут без блоков не «упал» — он сознательно идёт по запасному варианту
                        val down = AppStore.data.value.routes.any { it.blocks.isNotEmpty() && routeTargets[it.id] == null }
                        if (now - lastFull >= (if (down) minOf(fullEvery, 60_000L) else fullEvery)) {
                            lastFull = now
                            reselect()
                            return@runCatching
                        }
                        val failed = routeTargets.values.filterNotNull().distinctBy { it.id }.filter { p ->
                            XrayCore.measure(p, d.testUrl).also { AppStore.setDelay(p.id, it) } <= 0
                        }
                        if (failed.isNotEmpty()) {
                            AppLog.i(TAG, "Не ответили: ${failed.joinToString { "«${it.name}»" }} — проверяю маршруты")
                            lastFull = now
                            reselect()
                        }
                        return@runCatching
                    }
                    val waiting = d.mode == SelectionMode.PRIORITY && current == null && d.blocks.isNotEmpty()
                    if (d.mode != SelectionMode.MANUAL && now - lastFull >= (if (waiting) minOf(fullEvery, 60_000L) else fullEvery)) {
                        lastFull = now
                        reselect()
                        return@runCatching
                    }
                    val p = current ?: return@runCatching
                    val delayMs = XrayCore.measure(p, d.testUrl)
                    AppStore.setDelay(p.id, delayMs)
                    if (delayMs <= 0 && d.mode != SelectionMode.MANUAL) {
                        AppLog.i(TAG, "«${p.name}» не ответил — проверяю все серверы")
                        lastFull = now
                        reselect()
                    }
                }.onFailure { AppLog.w(TAG, "Ошибка фоновой проверки", it) }
            }
        }
    }

    private suspend fun fail(msg: String) {
        AppLog.w(TAG, "Остановка из-за ошибки: $msg")
        shutdown()
        VpnStateHolder.set { it.copy(message = msg) }
    }

    private suspend fun shutdown() {
        AppLog.i(TAG, "Отключение")
        monitor?.cancel()
        notifier?.cancel()
        traffic?.cancel()
        AutoCheck.stop()
        com.mkred.xrayclient.core.SpeedSweep.stop()
        unwatchScreen()
        unwatchNetwork()
        stopCore()
        Stats.save()
        runCatching { tun?.close() }
        tun = null
        XrayCore.live = null
        controller = null
        current = null
        routing = false
        routeTargets.clear()
        AppUids.detach()
        VpnStateHolder.set { VpnState() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- уведомление ----

    private fun startForegroundCompat(title: String, text: String) {
        val n = notification(title, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun updateNotification() {
        if (routing) {
            val text = AppStore.data.value.routes.joinToString(" · ") { r ->
                val p = routeTargets[r.id]
                r.name + ": " + (p?.let { AppStore.delays.value[it.id]?.takeIf { d -> d > 0 }?.let { d -> "$d мс" } ?: it.name } ?: "нет серверов")
            }
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification("Подключено · Маршруты", text))
            return
        }
        val p = current
        if (p == null) {
            val fallback = VpnStateHolder.state.value.priorityFallback ?: return
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification("Приоритет · ${fallback.title}", "Нет рабочих серверов"))
            return
        }
        val quality = AppStore.data.value.metric == com.mkred.xrayclient.data.Metric.QUALITY
        val mode = when (AppStore.data.value.mode) {
            SelectionMode.FASTEST -> if (quality) "Лучший" else "Быстрый"
            SelectionMode.PRIORITY -> "По приоритету"
            SelectionMode.MANUAL -> "Вручную"
            SelectionMode.ROUTES -> "Маршруты"
        }
        val ping = if (quality) " · качество " + com.mkred.xrayclient.core.Quality.of(p).label
        else AppStore.delays.value[p.id]?.takeIf { it > 0 }?.let { " · $it мс" }.orEmpty()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification("Подключено · $mode", p.name + ping))
    }

    private fun notification(title: String, text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, XrayVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Отключить", stop).build())
            .build()
    }
}
