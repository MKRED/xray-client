package com.mkred.xrayclient.core

import android.content.Context
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.data.Profile
import com.mkred.xrayclient.data.Stats
import com.mkred.xrayclient.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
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

    /** Задержка через сервер в мс, -1 — сервер не отвечает. */
    suspend fun measure(p: Profile, url: String): Long = withContext(Dispatchers.IO) {
        var how = "временное ядро"
        runCatching {
            val ms = live?.delay(XrayConfig.serverTag(p), url) ?: NO_CORE
            if (ms != NO_CORE) { how = "ядро VPN"; ms }
            else Xraycore.measureDelay(XrayConfig.forTest(p), url)
        }
            .getOrElse { AppLog.w(TAG, "Проверка «${p.name}»: ${it.message}"); -1L }
            .let { if (it <= 0) -1L else it }
            .also { Stats.recordPing(p.id, it) }
            .also { AppLog.d(TAG, "Пинг «${p.name}» (${p.address}:${p.port}, $how): ${if (it < 0) "недоступен" else "$it мс"}") }
    }

    /** Проверить список серверов параллельно (не больше 6 одновременно). */
    suspend fun measureAll(list: List<Profile>, url: String): Map<String, Long> = coroutineScope {
        AppLog.i(TAG, "Проверка ${list.size} серверов через $url")
        val gate = Semaphore(6)
        list.map { p ->
            async {
                val d = gate.withPermit { measure(p, url) }
                AppStore.setDelay(p.id, d)
                p.id to d
            }
        }.awaitAll().toMap().also { r ->
            AppLog.i(TAG, "Проверка завершена: доступно ${r.values.count { it > 0 }} из ${r.size}")
        }
    }
}
