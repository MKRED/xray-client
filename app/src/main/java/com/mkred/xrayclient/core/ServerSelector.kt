package com.mkred.xrayclient.core

import com.mkred.xrayclient.data.AppRoute
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.Metric
import com.mkred.xrayclient.data.PriorityBlock
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.SelectionMode
import com.mkred.xrayclient.data.SwitchKind
import com.mkred.xrayclient.log.AppLog

/** Нет решения — ничего не менять. Решение без профиля — применить запасное действие. */
data class Choice(val profile: Profile?, val kind: SwitchKind, val reason: String)

/**
 * Выбор сервера по режиму:
 *  - FASTEST  — проверяем все, берём с наименьшей задержкой;
 *  - PRIORITY — блоки сверху вниз: первый блок с рабочим сервером, внутри — самый быстрый;
 *  - MANUAL   — выбранный пользователем.
 */
object ServerSelector {
    private const val TAG = "Selector"

    /** Переключаться на «более быстрый», только если он заметно быстрее — без дёрганья. */
    private const val MIN_GAIN_MS = 50
    private const val MIN_GAIN_RATIO = 0.7

    /**
     * @param current текущий сервер (null — первое подключение)
     * @return новый выбор или null, если оставаться на текущем
     */
    suspend fun pick(current: Profile?): Choice? {
        val data = AppStore.data.value
        val choice = when (data.mode) {
            SelectionMode.MANUAL -> manual(current)
            SelectionMode.FASTEST -> fastest(current)
            SelectionMode.PRIORITY -> prioritize(data.blocks, current, HashMap())
            // В режиме маршрутов сервер у каждого маршрута свой: pickRoutes
            SelectionMode.ROUTES -> null
        }
        if (choice != null && (choice.profile == null || choice.profile.id != current?.id)) {
            AppLog.i(TAG, "Режим ${data.mode}: «${current?.name}» → «${choice.profile?.name ?: "нет серверов"}» (${choice.reason})")
            return choice
        }
        AppLog.d(TAG, "Режим ${data.mode}: остаёмся на «${current?.name}»")
        return null
    }

    // ---- вручную ----

    private fun manual(current: Profile?): Choice? {
        val p = AppStore.usableProfile(AppStore.data.value.selectedId) ?: AppStore.usable.value.firstOrNull() ?: return null
        return Choice(p, if (current == null) SwitchKind.CONNECT else SwitchKind.SETTINGS, "ручной выбор")
    }

    /** Качество выше — лучше; минимальный выигрыш, ради которого переключаемся. */
    private const val MIN_GAIN_QUALITY = 10

    private fun quality() = AppStore.data.value.metric == Metric.QUALITY

    /** Лучший сервер группы по текущей метрике (только отвечающие на пинг). */
    private fun bestOf(list: List<Profile>, delays: Map<String, Long>, accept: (Profile) -> Boolean = { true }): Profile? {
        val working = list.filter { (delays[it.id] ?: -1) > 0 && accept(it) }
        return if (quality()) working.maxByOrNull { Quality.of(it, delays).score }
        else working.minByOrNull { delays.getValue(it.id) }
    }

    // ---- самый быстрый / лучший ----

    private suspend fun fastest(current: Profile?): Choice? {
        val all = AppStore.usable.value
        val delays = XrayCore.measureAll(all, AppStore.data.value.testUrl)
        val best = bestOf(all, delays)
        if (current == null) {
            val p = best ?: all.firstOrNull() ?: return null
            return Choice(p, SwitchKind.CONNECT, if (quality()) "лучшее качество" else "самый быстрый")
        }
        return betterInGroup(current, best, delays)
    }

    /** Правило «заметно лучше» или «текущий не отвечает». */
    private fun betterInGroup(current: Profile, best: Profile?, delays: Map<String, Long>): Choice? {
        best ?: return null
        if (best.id == current.id) return null
        val cur = delays[current.id] ?: -1
        val bestDelay = delays[best.id] ?: return null
        if (cur <= 0) return Choice(best, SwitchKind.FAIL, "не отвечал")
        if (quality()) {
            val q = Quality.of(current, delays).score
            val qb = Quality.of(best, delays).score
            return if (qb >= q + MIN_GAIN_QUALITY) Choice(best, SwitchKind.FASTER, "качество $qb против $q") else null
        }
        val muchFaster = bestDelay < cur * MIN_GAIN_RATIO && cur - bestDelay > MIN_GAIN_MS
        return if (muchFaster) Choice(best, SwitchKind.FASTER, "быстрее на ${cur - bestDelay} мс") else null
    }

    // ---- приоритет по блокам ----

    /**
     * Блоки сверху вниз: первый блок с рабочим сервером, внутри — лучший.
     * [delays] — общий кэш замеров на один проход (маршруты делят его между собой).
     */
    internal suspend fun prioritize(
        blocks: List<PriorityBlock>,
        current: Profile?,
        delays: HashMap<String, Long>,
        usable: List<Profile> = AppStore.usable.value,
    ): Choice? {
        val data = AppStore.data.value
        val url = data.testUrl
        val mobile = NetworkState.isMobile()

        suspend fun measured(list: List<Profile>): Map<String, Long> {
            val todo = list.filter { it.id !in delays }
            if (todo.isNotEmpty()) delays.putAll(XrayCore.measureAll(todo, url))
            return delays
        }

        // Первый блок, где есть рабочий сервер
        var targetIdx = -1
        var targetBest: Profile? = null
        for ((i, b) in blocks.withIndex()) {
            if (Blocks.skipReason(b, mobile) != null) continue
            val cands = Blocks.candidates(b, data, usable)
            if (cands.isEmpty()) continue
            measured(cands)
            val best = bestOf(cands, AppStore.delays.value + delays) { Blocks.passes(b, delays[it.id]) }
            if (best != null) {
                targetIdx = i
                targetBest = best
                break
            }
        }
        val target = targetBest
            ?: return Choice(null, if (current == null) SwitchKind.CONNECT else SwitchKind.FAIL, "нет рабочих серверов")
        val blockName = "блок ${targetIdx + 1}"

        if (current == null) return Choice(target, SwitchKind.CONNECT, blockName)

        // В каком блоке сейчас текущий сервер (первый подходящий по порядку)
        if (current.id !in delays) measured(listOf(current))
        val currentIdx = Blocks.activeIndex(blocks, data, usable, mobile, current.id, delays)

        return when {
            // Текущий никуда не подходит (упал, исключён, не проходит условия) — сразу уходим
            currentIdx < 0 -> {
                val failed = (delays[current.id] ?: -1) <= 0
                Choice(target, if (failed) SwitchKind.FAIL else SwitchKind.SETTINGS,
                    if (failed) "не отвечал" else "не подходит под блоки")
            }
            targetIdx < currentIdx -> Choice(target, SwitchKind.PRIORITY, "$blockName выше по приоритету")
            // Порог улучшения применяется только внутри одного блока.
            else -> betterInGroup(current, target, AppStore.delays.value + delays)
        }
    }

    /** Первый фоновый проход без подстановки непроверенного сервера. */
    suspend fun verifyStart(blocks: List<PriorityBlock>, delays: HashMap<String, Long>): Profile? =
        prioritize(blocks, null, delays)?.profile

    // ---- маршруты ----

    /**
     * Решение для маршрута: [profile] — сервер, null — рабочих нет (сработает запасной вариант маршрута).
     */
    data class RouteChoice(val route: AppRoute, val profile: Profile?, val kind: SwitchKind, val reason: String)

    /**
     * Выбор сервера для каждого маршрута по его блокам. Пинг меряется один раз на проход.
     * @param current текущий сервер каждого маршрута (нет ключа или null — не выбран или запасной вариант)
     * @return только маршруты, у которых выбор изменился
     */
    suspend fun pickRoutes(current: Map<String, Profile?>): List<RouteChoice> {
        val routes = AppStore.data.value.routes
        val delays = HashMap<String, Long>()
        val out = ArrayList<RouteChoice>()
        for (r in routes) {
            val cur = current[r.id]
            val choice = prioritize(r.blocks, cur, delays) ?: continue
            if (r.id !in current || choice.profile?.id != cur?.id) {
                out += RouteChoice(r, choice.profile, choice.kind, choice.reason)
            }
        }
        out.forEach { c ->
            AppLog.i(TAG, "Маршрут «${c.route.name}»: «${current[c.route.id]?.name}» → «${c.profile?.name ?: "нет серверов"}» (${c.reason})")
        }
        return out
    }
}
