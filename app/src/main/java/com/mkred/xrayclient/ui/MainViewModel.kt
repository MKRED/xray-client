package com.mkred.xrayclient.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mkred.xrayclient.core.XrayCore
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.RouteFallback
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.data.SplitMode
import com.mkred.xrayclient.data.Subscriptions
import com.mkred.xrayclient.log.AppLog
import com.mkred.xrayclient.service.VpnStateHolder
import com.mkred.xrayclient.service.XrayVpnService
import com.mkred.xrayclient.update.Updater
import com.mkred.xrayclient.update.UpdateOffer
import com.mkred.xrayclient.core.Blocks
import com.mkred.xrayclient.core.NetworkState
import com.mkred.xrayclient.core.Quality
import com.mkred.xrayclient.data.Metric
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val data = AppStore.data
    val profiles = AppStore.profiles
    val usable = AppStore.usable
    val delays = AppStore.delays
    val vpn = VpnStateHolder.state

    /** Серверы, у которых идёт проверка по кнопке «Пинг». */
    val checking = XrayCore.checking
    val busy = Subscriptions.busy
    val message = MutableStateFlow<String?>(null)
    val offer = MutableStateFlow(UpdateOffer())
    val updateProgress = MutableStateFlow<Updater.Progress?>(null)
    val checkingUpdate = MutableStateFlow(false)


    fun setMode(mode: SelectionMode) {
        if (mode == SelectionMode.ROUTES && !com.mkred.xrayclient.core.AppUids.supported) {
            message.value = "Маршруты работают на Android 10 и новее"
            return
        }
        if (data.value.mode == mode) return
        AppLog.i("Settings", "Режим выбора: $mode")
        AppStore.update { it.copy(mode = mode) }
        XrayVpnService.reselect(app)
    }

    fun selectServer(id: String) {
        AppStore.update { it.copy(selectedId = id, mode = SelectionMode.MANUAL) }
        XrayVpnService.reselect(app)
    }

    // ---- метрика и тест скорости ----

    val speedRun = com.mkred.xrayclient.core.SpeedTest.run

    fun setMetric(m: com.mkred.xrayclient.data.Metric) {
        if (data.value.metric == m) return
        AppLog.i("Settings", "Метрика: $m")
        AppStore.update { it.copy(metric = m) }
        XrayVpnService.reselect(app)
    }

    fun setSpeedTestMb(mb: Int) = AppStore.update { it.copy(speedTestMb = mb) }

    /** Шкалы качества; пинг «ноль» всегда хотя бы на 50 мс выше «полного балла». */
    fun setQualityLimits(speedMax: Int? = null, pingFull: Int? = null, pingZero: Int? = null) = AppStore.update { d ->
        val s = (speedMax ?: d.qSpeedMax).coerceIn(10, 500)
        val f = (pingFull ?: d.qPingFull).coerceIn(10, 300)
        var z = (pingZero ?: d.qPingZero).coerceIn(100, 3000)
        if (z < f + 50) z = f + 50
        d.copy(qSpeedMax = s, qPingFull = f, qPingZero = z)
    }

    fun resetQualityLimits() = AppStore.update { it.copy(qSpeedMax = 50, qPingFull = 50, qPingZero = 500) }

    fun setSpeedTestAllowed(subId: String, allowed: Boolean) {
        AppLog.i("Settings", "Тест скорости для подписки $subId: $allowed")
        AppStore.setSpeedTestAllowed(subId, allowed)
    }

    fun startSpeedTest(title: String, list: List<com.mkred.xrayclient.data.Profile>) =
        com.mkred.xrayclient.core.SpeedTest.start(title, list)

    fun stopSpeedTest() = com.mkred.xrayclient.core.SpeedTest.stop()

    val autoStatus = com.mkred.xrayclient.core.AutoCheck.status

    fun setAutoCheck(on: Boolean) {
        AppLog.i("Settings", "Автопроверка скорости: $on")
        AppStore.update { it.copy(autoCheck = on) }
        if (on) com.mkred.xrayclient.core.AutoCheck.requestProbe()
    }

    fun setSlowMbps(v: Int) = AppStore.update { it.copy(slowMbps = v) }

    fun setSweep(on: Boolean) {
        AppLog.i("Settings", "Плановая проверка серверов: $on")
        AppStore.update { it.copy(sweep = on) }
    }
    fun setSweepHours(h: Int) = AppStore.update { it.copy(sweepHours = h) }
    fun setSweepMobile(on: Boolean) = AppStore.update { it.copy(sweepMobile = on) }
    fun sweepNow(): Boolean = com.mkred.xrayclient.core.SpeedSweep.runNow()

    fun setBlockQuic(on: Boolean) {
        AppLog.i("Settings", "Блокировать QUIC: $on")
        AppStore.update { it.copy(blockQuic = on) }
        XrayVpnService.reload(app)
    }

    fun setBypassLan(on: Boolean) {
        AppLog.i("Settings", "Локальная сеть мимо VPN: $on")
        AppStore.update { it.copy(bypassLan = on) }
        XrayVpnService.retunnel(app)
    }

    // ---- российские сайты напрямую ----

    val geoUpdating = MutableStateFlow(false)

    fun setBypassRu(on: Boolean) {
        AppLog.i("Settings", "Российские сайты напрямую: $on")
        AppStore.update { it.copy(bypassRu = on) }
        XrayVpnService.reload(app)
        if (on && com.mkred.xrayclient.core.GeoRules.isStale()) updateGeo(silent = true)
    }

    fun updateGeo(silent: Boolean = false) = viewModelScope.launch {
        if (geoUpdating.value) return@launch
        geoUpdating.value = true
        com.mkred.xrayclient.core.GeoRules.update(app)
            .onSuccess {
                if (!silent) message.value = "Базы обновлены"
                if (data.value.bypassRu) XrayVpnService.reloadGeo(app)
            }
            .onFailure { if (!silent) message.value = "Не удалось обновить базы: ${it.message}" }
        geoUpdating.value = false
    }

    // ---- блоки приоритета ----

    fun setPriorityFallback(fallback: RouteFallback) {
        if (data.value.priorityFallback == fallback) return
        AppStore.update { it.copy(priorityFallback = fallback) }
        XrayVpnService.reselect(app)
    }

    fun saveBlock(b: PriorityBlock) {
        AppLog.i("Settings", "Блок сохранён: ${b.type} ${b.keywords} sub=${b.subscriptionId} maxPing=${b.maxPingMs} mobile=${b.mobileOnly}")
        AppStore.saveBlock(b)
        XrayVpnService.reselect(app)
    }

    fun deleteBlock(id: String) {
        AppLog.i("Settings", "Блок удалён")
        AppStore.deleteBlock(id)
        XrayVpnService.reselect(app)
    }

    /**
     * Сервер, на который служба переключится после перестановки блоков, пока она этого не сделала.
     * Экран сразу показывает новый активный блок, а не меняется в два шага: сначала порядок,
     * а через секунду, когда служба перезапустит ядро, — ещё и активный блок с высотой карточек.
     */
    val predictedServer = MutableStateFlow<String?>(null)
    private var predictJob: Job? = null

    init {
        // Служба переключилась (на прогноз или на что-то своё) — дальше верим ей
        viewModelScope.launch { vpn.map { it.profileId }.distinctUntilChanged().drop(1).collect { predictedServer.value = null } }
    }

    fun moveBlock(id: String, delta: Int) {
        AppStore.moveBlock(id, delta)
        val cur = vpn.value.profileId
        val next = predictAfterReorder(cur)
        predictJob?.cancel()
        predictedServer.value = next?.takeIf { it != cur }
        if (predictedServer.value != null) {
            predictJob = viewModelScope.launch { delay(PREDICT_TTL_MS); predictedServer.value = null }
        }
        XrayVpnService.reselect(app)
    }

    /** То же правило, что у службы при перестановке: первый блок с рабочим сервером, в нём — текущий или лучший. */
    private fun predictAfterReorder(cur: String?): String? {
        val d = data.value
        if (cur == null || d.mode != SelectionMode.PRIORITY) return null
        val mobile = NetworkState.isMobile()
        val dl = delays.value
        for (b in d.blocks) {
            if (Blocks.skipReason(b, mobile) != null) continue
            val cands = Blocks.candidates(b, d, usable.value)
            if (cands.isEmpty()) continue
            val working = cands.filter { Blocks.passes(b, dl[it.id]) }
            if (working.isEmpty()) {
                // Есть непроверенные — служба сначала их проверит, угадывать не будем
                if (cands.any { dl[it.id] == null }) return null
                continue
            }
            if (working.any { it.id == cur }) return cur
            return if (d.metric == Metric.QUALITY) working.maxByOrNull { Quality.of(it, dl).score }?.id
            else working.minByOrNull { dl.getValue(it.id) }?.id
        }
        return null
    }

    fun setInterval(sec: Int) = AppStore.update { it.copy(checkIntervalSec = sec) }

    fun setTestUrl(url: String) = AppStore.update { it.copy(testUrl = url.trim()) }

    fun testAll() = testProfiles(usable.value)

    /** Проверить пинг у указанных серверов (подписки, сервера, блока); уже проверяемые пропускаются. */
    fun testProfiles(list: List<com.mkred.xrayclient.data.Profile>) = viewModelScope.launch {
        XrayCore.ping(list, data.value.testUrl)
    }

    fun addSubscription(url: String, name: String) = viewModelScope.launch {
        Subscriptions.add(url, name)
            ?.onSuccess { message.value = "Добавлено серверов: $it" }
            ?.onFailure { message.value = "Подписка добавлена, но не загрузилась: ${it.message}" }
    }

    fun refreshSubscriptions(silent: Boolean = false) = viewModelScope.launch {
        val results = Subscriptions.refreshAll()
        if (!silent && results.isNotEmpty()) {
            val failed = results.count { it.isFailure }
            message.value = if (failed == 0) "Подписки обновлены" else "Не обновилось подписок: $failed"
        }
    }

    fun refreshSubscription(id: String) = viewModelScope.launch {
        Subscriptions.refresh(id)
            ?.onSuccess { message.value = "Серверов: $it" }
            ?.onFailure { message.value = "Ошибка: ${it.message}" }
    }

    fun removeSubscription(id: String) {
        AppLog.i("Settings", "Подписка удалена: $id")
        Subscriptions.remove(id)
        XrayVpnService.reselect(app)
    }

    fun renameProfile(id: String, name: String) = AppStore.renameProfile(id, name)

    fun renameSubscription(id: String, name: String) = AppStore.renameSubscription(id, name)

    /** Название меняется сразу; новая ссылка тут же скачивается, при ошибке серверы остаются прежние. */
    fun editSubscription(id: String, name: String, url: String) = viewModelScope.launch {
        Subscriptions.edit(id, name, url)
            ?.onSuccess { message.value = "Ссылка сохранена. Серверов: $it"; XrayVpnService.reselect(app) }
            ?.onFailure { message.value = "Ссылка сохранена, но подписка не загрузилась: ${it.message}. Серверы пока прежние." }
    }

    /** Подключиться к конкретному серверу: ручной режим на него. */
    fun connectTo(id: String) {
        AppLog.i("Settings", "Подключение к выбранному серверу")
        AppStore.update { it.copy(selectedId = id, mode = SelectionMode.MANUAL) }
        XrayVpnService.reselect(app)
    }

    /** Текст из буфера: ссылка на подписку или ссылки на серверы. */
    fun addFromClipboard(text: String?) {
        val t = text?.trim().orEmpty()
        when {
            t.isEmpty() -> message.value = "Буфер обмена пуст"
            t.startsWith("http://") || t.startsWith("https://") -> addSubscription(t, "")
            else -> addLinks(t)
        }
    }

    fun setExcluded(ids: Collection<String>, excluded: Boolean) {
        AppLog.i("Settings", (if (excluded) "Исключены" else "Включены") + " серверы: ${ids.size}")
        AppStore.setExcluded(ids, excluded)
        XrayVpnService.reselect(app)
    }

    fun setSubscriptionEnabled(id: String, enabled: Boolean) {
        AppLog.i("Settings", "Подписка $id: ${if (enabled) "включена" else "выключена"}")
        AppStore.setSubscriptionEnabled(id, enabled)
        XrayVpnService.reselect(app)
    }

    fun setExcludeKeywords(subscriptionId: String, text: String) {
        val words = text.split(',', '\n')
        AppLog.i("Settings", "Фильтр подписки $subscriptionId: ${words.map(String::trim).filter(String::isNotEmpty)}")
        AppStore.setExcludeKeywords(subscriptionId, words)
        XrayVpnService.reselect(app)
    }

    fun addLinks(text: String) {
        val r = Subscriptions.addLinks(text)
        if (r.added > 0 && data.value.mode == SelectionMode.PRIORITY) XrayVpnService.reselect(app)
        message.value = when {
            r.added == 0 && r.existing.isEmpty() -> "Не нашёл поддерживаемых ссылок"
            r.added == 0 && r.existing.size == 1 -> "Этот сервер уже есть в «Моих серверах»: «${r.existing[0].name}»"
            r.added == 0 -> "Эти серверы уже есть в «Моих серверах»: ${r.existing.size}"
            else -> "Добавлено серверов: ${r.added}" +
                (if (r.existing.isNotEmpty()) ", уже были: ${r.existing.size}" else "") +
                (if (r.inSubs > 0) ". Есть и в подписке — пинг и статистика общие" else "")
        }
    }

    fun removeProfile(id: String) {
        Subscriptions.removeProfile(id)
        if (data.value.mode == SelectionMode.PRIORITY) XrayVpnService.reselect(app)
    }

    fun deferUpdate() {
        offer.value = offer.value.copy(deferred = true)
        message.value = "Обновление доступно в настройках → О приложении"
    }

    fun closeUpdatePrompt() {
        offer.value = offer.value.copy(needsConfirmation = false)
    }

    fun checkUpdate(silent: Boolean = false, installing: Boolean = false) = viewModelScope.launch {
        val current = offer.value
        if (checkingUpdate.value || updateProgress.value != null || current.needsConfirmation) return@launch
        if (installing && current.release == null) return@launch
        checkingUpdate.value = true
        try {
            Updater.checkLatest().onSuccess { latest ->
                val next = current.checked(latest, installing)
                offer.value = next
                when {
                    silent -> Unit
                    latest == null -> message.value = "У вас последняя версия"
                    !installing -> message.value = "Доступна версия ${latest.tag}"
                    !next.needsConfirmation -> downloadUpdate(latest)
                }
            }.onFailure { if (!silent) message.value = "Не удалось проверить обновления. ${it.message}" }
        } finally {
            checkingUpdate.value = false
        }
    }

    // ---- маршруты ----

    /**
     * Сохранить маршрут. Служба делает ровно то, что нужно: смена приложений — новый
     * VPN-интерфейс, смена блоков — перепроверка, название и цвет — ничего.
     */
    fun saveRoute(r: AppRoute) {
        val old = data.value.routes.firstOrNull { it.id == r.id }
        if (old == r) return
        AppStore.saveRoute(r)
        if (data.value.mode != SelectionMode.ROUTES) return
        when {
            old == null -> XrayVpnService.reselect(app)
            old.apps.toSet() != r.apps.toSet() -> {
                AppLog.i("Settings", "Маршрут «${r.name}»: приложений ${r.apps.size}")
                XrayVpnService.retunnel(app)
            }
            old.blocks != r.blocks || old.fallback != r.fallback -> {
                AppLog.i("Settings", "Маршрут «${r.name}»: блоков ${r.blocks.size}, при сбое ${r.fallback}")
                XrayVpnService.reselect(app)
            }
        }
    }

    /**
     * Новый маршрут: следующий цвет, без приложений и без блоков — заготовленные блоки
     * всё равно приходилось удалять. Пока блоков нет, маршрут работает по запасному варианту.
     */
    fun newRoute(): AppRoute {
        val d = data.value
        val n = d.routes.size
        val r = AppRoute(
            id = java.util.UUID.randomUUID().toString().take(8),
            name = "Маршрут ${n + 1}",
            color = ROUTE_COLORS[n % ROUTE_COLORS.size],
        )
        AppLog.i("Settings", "Новый маршрут")
        saveRoute(r)
        return r
    }

    fun deleteRoute(id: String) {
        AppLog.i("Settings", "Маршрут удалён")
        AppStore.deleteRoute(id)
        if (data.value.mode == SelectionMode.ROUTES) XrayVpnService.retunnel(app)
    }

    /** Приложения без маршрута: null — напрямую, иначе как в маршруте. */
    fun setRestRoute(id: String?) {
        val old = data.value.restRouteId
        if (old == id) return
        AppLog.i("Settings", "Остальные приложения: ${if (id == null) "напрямую" else "как маршрут"}")
        AppStore.setRestRoute(id)
        if (data.value.mode != SelectionMode.ROUTES) return
        // С одного маршрута на другой — в туннеле те же приложения, меняется только цель
        // балансировщика: на ходу, без обрыва соединений. Напрямую ↔ маршрут меняет список
        // приложений VPN, тут без пересоздания интерфейса не обойтись.
        if (old != null && id != null) XrayVpnService.reselect(app) else XrayVpnService.retunnel(app)
    }

    // ---- раздельное туннелирование ----

    fun setSplitMode(mode: SplitMode) {
        if (data.value.splitMode == mode) return
        AppLog.i("Settings", "Раздельное туннелирование: $mode")
        AppStore.update { it.copy(splitMode = mode) }
        XrayVpnService.retunnel(app)
    }

    fun setSplitApps(apps: Set<String>) {
        if (data.value.splitApps == apps) return
        AppLog.i("Settings", "Приложений в списке: ${apps.size}")
        AppStore.update { it.copy(splitApps = apps) }
        if (data.value.splitMode != SplitMode.ALL) XrayVpnService.retunnel(app)
    }

    // ---- логи ----

    fun setLogLevel(level: String) {
        AppStore.update { it.copy(logLevel = level) }
        AppLog.i("Settings", "Уровень лога: $level (для ядра применится при следующем подключении)")
    }

    suspend fun logTail(): List<String> = withContext(Dispatchers.IO) { AppLog.tail() }

    /** Открыть системное меню «Поделиться» с файлом лога. */
    fun shareLog() = viewModelScope.launch {
        val file = withContext(Dispatchers.IO) { AppLog.export(app) }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // На некоторых ТВ нет окна «Поделиться»
        runCatching { app.startActivity(Intent.createChooser(send, "Отправить лог").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { message.value = "Нет приложения, чтобы отправить лог — сохраните его в файл" }
    }

    /** Сохранить лог в файл, выбранный пользователем (Загрузки и т.п.). */
    fun saveLog(target: Uri) = viewModelScope.launch {
        runCatching {
            withContext(Dispatchers.IO) {
                val file = AppLog.export(app)
                app.contentResolver.openOutputStream(target)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            }
        }
            .onSuccess { message.value = "Лог сохранён" }
            .onFailure { message.value = "Не удалось сохранить: ${it.message}" }
    }

    fun clearLog() = viewModelScope.launch(Dispatchers.IO) {
        AppLog.clear()
        message.value = "Лог очищен"
    }

    private var downloadJob: kotlinx.coroutines.Job? = null

    private fun downloadUpdate(r: Updater.Release) {
        if (updateProgress.value != null) return
        updateProgress.value = Updater.Progress(0, -1)
        val job = viewModelScope.launch {
            Updater.downloadAndInstall(app, r) { p ->
                // После «Отменить» поздние отчёты о ходе не должны вернуть полосу
                if (downloadJob == coroutineContext[kotlinx.coroutines.Job]) updateProgress.value = p
            }.onFailure { if (it !is Updater.Cancelled) message.value = it.message }
            if (downloadJob == coroutineContext[kotlinx.coroutines.Job]) {
                updateProgress.value = null
                downloadJob = null
            }
        }
        downloadJob = job
    }

    /** «Отменить»: экран возвращается к кнопке сразу, загрузка обрывается следом. */
    fun cancelUpdate() {
        if (updateProgress.value == null) return
        downloadJob = null
        updateProgress.value = null
        Updater.cancelDownload()
    }

    /** Не перезапускает ядро и не рвёт соединения: настройка читается при следующем запросе. */
    fun setUpdateRoute(id: String) = AppStore.update { d ->
        if (d.routes.any { it.id == id }) d.copy(updateRouteId = id) else d
    }

    fun setUpdateViaVpn(on: Boolean) {
        AppLog.i("Settings", "Скачивать обновления через VPN: $on")
        AppStore.update { it.copy(updateViaVpn = on) }
    }

    // Должен идти последним: к этому моменту созданы все поля класса
    init {
        checkUpdate(silent = true)
        // Подписки старше 6 часов обновляем при запуске
        val stale = data.value.subscriptions.any { System.currentTimeMillis() - it.updatedAt > 6 * 3600_000L }
        if (stale) refreshSubscriptions(silent = true)
        if (data.value.bypassRu && com.mkred.xrayclient.core.GeoRules.isStale()) updateGeo(silent = true)
    }
}

/** Сколько держим прогноз, если служба так и не переключилась (проверка серверов может занять время). */
private const val PREDICT_TTL_MS = 15_000L
