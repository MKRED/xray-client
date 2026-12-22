package com.mkred.xrayclient.data

import android.content.Context
import com.mkred.xrayclient.log.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Скорость за одну секунду, байт/с. */
data class SpeedSample(val ts: Long, val down: Long, val up: Long)

data class PingPoint(val ts: Long, val delay: Long)

/** Замер скорости: Мбит/с (≤0 — не удалось), размер пакета в МБ. */
data class SpeedPoint(val ts: Long, val mbps: Float, val sizeMb: Int)

/** Сводка по серверу за один час: сколько проверок прошло и сколько упало. */
data class PingBucket(val id: String, val hour: Long, val ok: Int, val fail: Int, val sumDelay: Long)

/** Сколько секунд и трафика пришлось на сервер за один час подключения. */
data class UsageBucket(val id: String, val hour: Long, val seconds: Int, val down: Long, val up: Long)

/** Итог по серверу за период — для «Топ серверов». */
data class ServerUsage(val id: String, val name: String, val seconds: Long, val traffic: Traffic)

enum class SwitchKind {
    CONNECT, FAIL, FASTER, PRIORITY, SETTINGS,

    /** Автопроверка: сервер медленный / «замёрз». */
    SLOW, FREEZE,

    /** Автопроверка не нашла лучше — запись без переключения. */
    NETWORK,
}

data class SwitchEvent(
    val ts: Long,
    val from: String?,
    val to: String,
    val kind: SwitchKind,
    val reason: String,
    val routeName: String? = null,
    // null у старых записей, подключений и проверок без смены сервера.
    val connections: Int? = null,
    val closed: Int = 0,
) {
    internal fun toJson(): JSONObject = JSONObject()
        .put("ts", ts).put("from", from ?: "").put("to", to)
        .put("kind", kind.name).put("reason", reason).put("routeName", routeName)
        .put("connections", connections).put("closed", connections?.let { closed })

    companion object {
        internal fun fromJson(x: JSONObject): SwitchEvent {
            val total = x.optInt("connections", -1).takeIf { it >= 0 }
            return SwitchEvent(
                x.getLong("ts"), x.optString("from").ifEmpty { null }, x.getString("to"),
                runCatching { SwitchKind.valueOf(x.getString("kind")) }.getOrDefault(SwitchKind.SETTINGS),
                x.optString("reason"), x.optString("routeName").ifEmpty { null },
                total, x.optInt("closed", 0).coerceIn(0, total ?: 0),
            )
        }
    }
}

data class Traffic(val down: Long = 0, val up: Long = 0) {
    operator fun plus(o: Traffic) = Traffic(down + o.down, up + o.up)
    val total get() = down + up
}

/**
 * Статистика: скорость, трафик по дням, история пинга, переключения.
 * Скорость живёт только в памяти, остальное сохраняется в stats.json.
 */
object Stats {
    private const val SPEED_POINTS = 60
    private const val PING_POINTS = 120
    private const val BUCKET_DAYS = 7
    private const val TRAFFIC_DAYS = 62
    private const val SWITCH_EVENTS = 100

    private lateinit var file: File
    private val lock = Any()

    private val _speed = MutableStateFlow<List<SpeedSample>>(emptyList())
    val speed: StateFlow<List<SpeedSample>> = _speed.asStateFlow()

    private val _session = MutableStateFlow(Traffic())
    val session: StateFlow<Traffic> = _session.asStateFlow()

    /** День (yyyy-MM-dd) → трафик через VPN. */
    private val _daily = MutableStateFlow<Map<String, Traffic>>(emptyMap())
    val daily: StateFlow<Map<String, Traffic>> = _daily.asStateFlow()

    /** Последние проверки каждого сервера (для графика пинга). */
    private val _pings = MutableStateFlow<Map<String, List<PingPoint>>>(emptyMap())
    val pings: StateFlow<Map<String, List<PingPoint>>> = _pings.asStateFlow()

    /** Последние замеры скорости каждого сервера. */
    private val _speeds = MutableStateFlow<Map<String, List<SpeedPoint>>>(emptyMap())
    val speeds: StateFlow<Map<String, List<SpeedPoint>>> = _speeds.asStateFlow()

    fun recordSpeed(id: String, mbps: Float, sizeMb: Int, ts: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val list = (_speeds.value[id].orEmpty() + SpeedPoint(ts, mbps, sizeMb)).takeLast(30)
            _speeds.value = _speeds.value + (id to list)
        }
        save()
    }

    private val _buckets = MutableStateFlow<List<PingBucket>>(emptyList())
    val buckets: StateFlow<List<PingBucket>> = _buckets.asStateFlow()

    private val _usage = MutableStateFlow<List<UsageBucket>>(emptyList())
    val usage: StateFlow<List<UsageBucket>> = _usage.asStateFlow()

    /** Имена серверов на момент подключения — чтобы топ не терял удалённые серверы. */
    private val names = HashMap<String, String>()

    private val _switches = MutableStateFlow<List<SwitchEvent>>(emptyList())
    val switches: StateFlow<List<SwitchEvent>> = _switches.asStateFlow()

    fun init(context: Context) {
        file = File(context.filesDir, "stats.json")
        runCatching { JsonFile.read(file)?.let { load(JSONObject(it)) } }
            .onFailure { AppLog.w("Stats", "Не удалось прочитать stats.json", it) }
    }

    fun day(ts: Long = System.currentTimeMillis()): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))

    // ---- запись ----

    fun startSession() {
        _session.value = Traffic()
        _speed.value = emptyList()
    }

    // Накопитель: время и трафик по серверу/дню копятся в простых полях и переносятся
    // в списки раз в 10 с (или при смене сервера, часа, дня), а не пересоздают их каждую секунду.
    private var pDay = ""
    private var pDayDown = 0L
    private var pDayUp = 0L
    private var lastFlush = 0L
    private const val FLUSH_MS = 10_000L

    data class ServerTick(val id: String, val name: String, val down: Long, val up: Long, val active: Boolean)
    private val pServers = HashMap<String, LongArray>()
    private var pServersHour = 0L

    /** Сессия, день и серверы получают один и тот же снимок. Нулевой интервал
     * забирает последние байты перед остановкой без лишней секунды на графике. */
    fun addTraffic(
        ticks: List<ServerTick>, seconds: Int, ts: Long = System.currentTimeMillis(),
    ): Traffic = synchronized(lock) {
        val hour = ts / 3_600_000L * 3_600_000L
        val d = day(ts)
        if (hour != pServersHour || d != pDay) flushPending()
        pServersHour = hour
        pDay = d
        var down = 0L
        var up = 0L
        ticks.forEach { t ->
            names[t.id] = t.name
            val a = pServers.getOrPut(t.id) { LongArray(3) }
            if (t.active) a[0] += seconds.toLong()
            a[1] += t.down
            a[2] += t.up
            down += t.down
            up += t.up
        }
        if (seconds > 0) {
            val avg = SpeedSample(ts, down / seconds, up / seconds)
            _speed.value = (_speed.value + List(seconds.coerceAtMost(SPEED_POINTS)) { avg }).takeLast(SPEED_POINTS)
        }
        val total = Traffic(down, up)
        if (total.total > 0) _session.value = _session.value + total
        pDayDown += down
        pDayUp += up
        if (ts - lastFlush >= FLUSH_MS) flushPending()
        total
    }

    private fun flushServers() {
        pServers.forEach { (id, a) -> if (a[0] > 0 || a[1] > 0 || a[2] > 0) addUsage(id, a[0].toInt(), a[1], a[2], pServersHour) }
        pServers.clear()
    }

    /** Перенести накопленное в списки (вызывать под [lock]). */
    private fun flushPending() {
        flushServers()
        lastFlush = System.currentTimeMillis()
        if (pDayDown != 0L || pDayUp != 0L) {
            val t = Traffic(pDayDown, pDayUp)
            _daily.value = (_daily.value + (pDay to ((_daily.value[pDay] ?: Traffic()) + t)))
                .entries.sortedBy { it.key }.takeLast(TRAFFIC_DAYS).associate { it.key to it.value }
        }
        pDayDown = 0; pDayUp = 0
    }

    private fun addUsage(id: String, seconds: Int, down: Long, up: Long, hour: Long) {
        val ts = hour
        val all = _usage.value.toMutableList()
        val i = all.indexOfFirst { it.id == id && it.hour == hour }
        val old = if (i >= 0) all[i] else UsageBucket(id, hour, 0, 0, 0)
        val upd = old.copy(seconds = old.seconds + seconds, down = old.down + down, up = old.up + up)
        if (i >= 0) {
            all[i] = upd
            _usage.value = all
        } else {
            val cutoff = ts - BUCKET_DAYS * 86_400_000L
            _usage.value = (all + upd).filter { it.hour >= cutoff }
        }
    }

    /** Топ серверов по времени подключения с момента [since]. */
    fun topServers(since: Long, limit: Int = 5): List<ServerUsage> = synchronized(lock) {
        flushPending()
        _usage.value.filter { it.hour >= since }
            .groupBy { it.id }
            .map { (id, list) ->
                ServerUsage(
                    id = id,
                    name = names[id] ?: "Удалённый сервер",
                    seconds = list.sumOf { it.seconds.toLong() },
                    traffic = Traffic(list.sumOf { it.down }, list.sumOf { it.up }),
                )
            }
            .sortedByDescending { it.seconds }
            .take(limit)
    }

    fun recordPing(id: String, delay: Long, ts: Long = System.currentTimeMillis()): Unit = synchronized(lock) {
        val list = (_pings.value[id].orEmpty() + PingPoint(ts, delay)).takeLast(PING_POINTS)
        _pings.value = _pings.value + (id to list)

        val hour = ts / 3_600_000L * 3_600_000L
        val all = _buckets.value.toMutableList()
        val i = all.indexOfFirst { it.id == id && it.hour == hour }
        val old = if (i >= 0) all[i] else PingBucket(id, hour, 0, 0, 0)
        val upd = if (delay > 0) old.copy(ok = old.ok + 1, sumDelay = old.sumDelay + delay) else old.copy(fail = old.fail + 1)
        if (i >= 0) all[i] = upd else all += upd
        val cutoff = ts - BUCKET_DAYS * 86_400_000L
        _buckets.value = all.filter { it.hour >= cutoff }
    }

    fun recordSwitch(e: SwitchEvent) {
        synchronized(lock) { _switches.value = (listOf(e) + _switches.value).take(SWITCH_EVENTS) }
        val label = when (e.kind) {
            SwitchKind.CONNECT -> "Подключение"
            SwitchKind.NETWORK -> "Проверка без переключения"
            else -> e.routeName?.let { "Маршрут «$it»" } ?: "Переключение"
        }
        val count = e.connections?.let { " · закрыто соединений ${e.closed} из $it · событие ${e.ts}" }.orEmpty()
        val target = e.from?.let { "$it → ${e.to}" } ?: e.to
        AppLog.i("Stats", "$label · $target (${e.reason})$count")
        save()
    }

    // Два перехода могут совпасть даже по времени. Меняем только исходную
    // запись и не возвращаем удалённую обратно в историю.
    fun confirmClosed(event: SwitchEvent, closed: Int): SwitchEvent? {
        val updated = synchronized(lock) {
            val list = _switches.value
            val i = list.indexOfFirst { it === event }
            if (i < 0) return null
            val next = event.copy(closed = closed)
            _switches.value = list.toMutableList().also { it[i] = next }
            next
        }
        if (closed == event.connections) {
            val route = event.routeName?.let { " · маршрут «$it»" }.orEmpty()
            AppLog.i("Stats", "Закрыто соединений $closed из $closed$route · событие ${event.ts}")
        }
        save()
        return updated
    }

    fun clear() {
        synchronized(lock) {
            _daily.value = emptyMap(); _pings.value = emptyMap(); _buckets.value = emptyList()
            _switches.value = emptyList(); _session.value = Traffic(); _speed.value = emptyList()
            _usage.value = emptyList(); names.clear(); _speeds.value = emptyMap(); pServers.clear()
            pDayDown = 0; pDayUp = 0
        }
        save()
    }

    // ---- сохранение ----

    fun save() {
        synchronized(lock) {
            flushPending()
            runCatching { JsonFile.write(file, toJson().toString()) }
                .onFailure { AppLog.w("Stats", "Не удалось сохранить stats.json", it) }
        }
    }

    private fun toJson() = JSONObject().apply {
        put("daily", JSONObject().apply { _daily.value.forEach { (k, v) -> put(k, JSONArray(listOf(v.down, v.up))) } })
        put("pings", JSONObject().apply {
            _pings.value.forEach { (id, pts) ->
                put(id, JSONArray().apply { pts.forEach { put(JSONArray(listOf(it.ts, it.delay))) } })
            }
        })
        put("buckets", JSONArray().apply {
            _buckets.value.forEach { put(JSONArray(listOf(it.id, it.hour, it.ok, it.fail, it.sumDelay))) }
        })
        put("speeds", JSONObject().apply {
            _speeds.value.forEach { (id, pts) ->
                put(id, JSONArray().apply { pts.forEach { put(JSONArray(listOf(it.ts, it.mbps.toDouble(), it.sizeMb))) } })
            }
        })
        put("usage", JSONArray().apply {
            _usage.value.forEach { put(JSONArray(listOf(it.id, it.hour, it.seconds, it.down, it.up))) }
        })
        put("names", JSONObject(names as Map<*, *>))
        put("switches", JSONArray().apply {
            _switches.value.forEach { e ->
                put(e.toJson())
            }
        })
    }

    private fun load(o: JSONObject) {
        o.optJSONObject("daily")?.let { d ->
            _daily.value = d.keys().asSequence().associateWith { k ->
                val a = d.getJSONArray(k); Traffic(a.getLong(0), a.getLong(1))
            }
        }
        o.optJSONObject("pings")?.let { p ->
            _pings.value = p.keys().asSequence().associateWith { id ->
                val a = p.getJSONArray(id)
                (0 until a.length()).map { val x = a.getJSONArray(it); PingPoint(x.getLong(0), x.getLong(1)) }
            }
        }
        o.optJSONArray("buckets")?.let { a ->
            _buckets.value = (0 until a.length()).map {
                val x = a.getJSONArray(it)
                PingBucket(x.getString(0), x.getLong(1), x.getInt(2), x.getInt(3), x.getLong(4))
            }
        }
        o.optJSONObject("speeds")?.let { sp ->
            _speeds.value = sp.keys().asSequence().associateWith { id ->
                val a = sp.getJSONArray(id)
                (0 until a.length()).map { val x = a.getJSONArray(it); SpeedPoint(x.getLong(0), x.getDouble(1).toFloat(), x.getInt(2)) }
            }
        }
        o.optJSONArray("usage")?.let { a ->
            _usage.value = (0 until a.length()).map {
                val x = a.getJSONArray(it)
                UsageBucket(x.getString(0), x.getLong(1), x.getInt(2), x.getLong(3), x.getLong(4))
            }
        }
        o.optJSONObject("names")?.let { n -> n.keys().forEach { k -> names[k] = n.getString(k) } }
        o.optJSONArray("switches")?.let { a ->
            _switches.value = (0 until a.length()).map {
                SwitchEvent.fromJson(a.getJSONObject(it))
            }
        }
    }
}
