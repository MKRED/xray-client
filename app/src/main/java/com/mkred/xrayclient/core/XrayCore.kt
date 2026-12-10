package com.mkred.xrayclient.core

import android.content.Context
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Stats
import com.mkred.xrayclient.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import xraycore.Core
import xraycore.Xraycore

/** Тонкая обёртка над xraycore.aar: своя сборка официального Xray-core (каталог xraycore/). */
object XrayCore {
    private const val TAG = "XrayCore"
    @Volatile private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        go.Seq.setContext(context.applicationContext)
        Xraycore.setup(context.filesDir.absolutePath)
        initialized = true
        AppLog.i(TAG, "Ядро: ${version()}")
    }

    /** Запустить ядро без TUN (для теста скорости). */
    fun startIsolated(c: Core, config: String) = c.start(config, 0)

    fun version(): String = runCatching { Xraycore.version() }.getOrDefault("?")

    fun newCore(): Core = Xraycore.newCore()

    /** Ответ ядра VPN «проверить через меня нельзя» (xraycore.NoCore): ядро не запущено или сервера в нём нет. */
    internal const val NO_CORE = -2L

    /**
     * Ядро работающего VPN (ставит сервис). Пока оно запущено, пинг и тест скорости идут через
     * исходящий сервера прямо в нём, без временного ядра на каждую проверку — это экономит батарею.
     */
    @Volatile var live: Core? = null

    /** Есть ли сервер в ядре работающего VPN. */
    fun inLive(p: Profile): Boolean = live?.let { runCatching { it.hasOutbound(XrayConfig.serverTag(p)) }.getOrNull() } == true

    /**
     * Общее ядро проверок, когда VPN выключен (или сервера в его ядре нет): одно на все идущие
     * проверки сразу — пинг подписок, выбор сервера, тест скорости. Каждая проверка добавляет в него
     * свои серверы; ядро закрывается, когда закончилась последняя.
     */
    private object Pool {
        private val lock = Mutex()
        private var core: Core? = null
        private var users = 0

        suspend fun acquire(list: List<Profile>): Core? = lock.withLock {
            val c = core ?: runCatching {
                newCore().also { it.startProbe(PROBE_CONFIG) }
            }.onFailure { AppLog.w(TAG, "Ядро проверки не запустилось: ${it.message}") }.getOrNull() ?: return@withLock null
            if (core == null) AppLog.i(TAG, "Ядро проверки запущено (VPN выключен): одно на все серверы")
            core = c
            users++
            list.forEach { p ->
                val tag = XrayConfig.serverTag(p)
                // Сервер, который ядро не принимает, проверится отдельно, как раньше
                if (!c.hasOutbound(tag)) runCatching { c.addOutbound(XrayConfig.serverOutbound(p)) }
                    .onFailure { AppLog.w(TAG, "«${p.name}» не добавился в ядро проверки: ${it.message}") }
            }
            c
        }

        suspend fun release() = lock.withLock {
            if (--users > 0) return@withLock
            if (core != null) AppLog.i(TAG, "Ядро проверки закрыто")
            runCatching { core?.stop() }
            core = null
        }
    }

    private const val PROBE_CONFIG = """{"outbounds": [{"tag": "direct", "protocol": "freedom"}]}"""

    /**
     * Выполнить [block] с ядром для проверки серверов [list]. Пока VPN включён, его ядро и так всё
     * проверяет, и null; иначе — общее ядро проверок (одно на все проверки сразу).
     */
    suspend fun <T> withProbe(list: List<Profile>, block: suspend (Core?) -> T): T {
        val missing = list.filterNot(::inLive)
        val pool = if (missing.isEmpty()) null else Pool.acquire(missing)
        try {
            return block(pool)
        } finally {
            if (pool != null) withContext(NonCancellable) { Pool.release() }
        }
    }

    /**
     * Задержка через сервер в мс, -1 — сервер не отвечает. Через ядро VPN, если он включён,
     * иначе через [pool] (см. [withProbe]); если сервера нет ни там, ни там — временное ядро.
     */
    suspend fun measure(p: Profile, url: String, pool: Core? = null): Long = withContext(Dispatchers.IO) {
        var how = "временное ядро"
        runCatching {
            val tag = XrayConfig.serverTag(p)
            var ms = live?.delay(tag, url) ?: NO_CORE
            if (ms != NO_CORE) how = "ядро VPN"
            else if (pool != null) { ms = pool.delay(tag, url); if (ms != NO_CORE) how = "общее ядро проверки" }
            if (ms != NO_CORE) ms else Xraycore.measureDelay(XrayConfig.forTest(p), url)
        }
            .getOrElse { AppLog.w(TAG, "Проверка «${p.name}»: ${it.message}"); -1L }
            .let { if (it <= 0) -1L else it }
            .also { Stats.recordPing(p.id, it) }
            .also { AppLog.d(TAG, "Пинг «${p.name}» (${p.address}:${p.port}, $how): ${if (it < 0) "недоступен" else "$it мс"}") }
    }

    private val _checking = MutableStateFlow<Set<String>>(emptySet())

    /** Серверы, у которых идёт проверка по кнопке «Пинг»: в списках у них значок вместо пинга. */
    val checking: StateFlow<Set<String>> = _checking.asStateFlow()
    private val manualLock = Mutex()

    /**
     * Проверка по кнопке: серверы сразу помечаются, отметка снимается с каждого, как только
     * пришёл его пинг. Уже проверяемые пропускаются, так что кнопки разных экранов не мешают
     * друг другу; сами проверки идут по очереди. Фоновые проверки отметок не ставят.
     */
    suspend fun ping(list: List<Profile>, url: String) {
        val ids = HashSet<String>()
        _checking.update { cur ->
            ids.clear()
            list.forEach { if (it.id !in cur) ids += it.id }
            cur + ids
        }
        if (ids.isEmpty()) return
        try {
            manualLock.withLock {
                measureAll(list.filter { it.id in ids }.distinctBy { it.id }, url) { id -> _checking.update { it - id } }
            }
        } finally {
            withContext(NonCancellable) { _checking.update { it - ids } }
        }
    }

    /** Проверить список серверов параллельно (не больше 6 одновременно); [onEach] — после каждого. */
    suspend fun measureAll(list: List<Profile>, url: String, onEach: (String) -> Unit = {}): Map<String, Long> = withProbe(list) { pool ->
        AppLog.i(TAG, "Проверка ${list.size} серверов через $url")
        val gate = Semaphore(6)
        coroutineScope {
            list.map { p ->
                async {
                    val d = gate.withPermit { measure(p, url, pool) }
                    AppStore.setDelay(p.id, d)
                    onEach(p.id)
                    p.id to d
                }
            }.awaitAll().toMap()
        }.also { r ->
            AppLog.i(TAG, "Проверка завершена: доступно ${r.values.count { it > 0 }} из ${r.size}")
        }
    }
}
