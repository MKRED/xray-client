package com.mkred.xrayclient.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.os.Build
import android.system.OsConstants
import androidx.annotation.RequiresApi
import com.mkred.xrayclient.log.AppLog
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Приложения для режима «Маршруты»: пакет → uid и соединение → uid.
 * Определять приложение по соединению Android позволяет только с 10-й версии.
 */
object AppUids {
    private const val TAG = "AppUids"

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** uid установленных приложений; удалённые пропускаются. Несколько пакетов могут делить один uid. */
    fun uids(ctx: Context, packages: List<String>): List<Int> = packages.mapNotNull { pkg ->
        runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).uid }
            .onFailure { AppLog.w(TAG, "Приложение не найдено: $pkg") }
            .getOrNull()
    }.distinct()

    /** Подключить определение приложения к ядру. Вызывать до запуска ядра. */
    fun attach(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        xraycore.Xraycore.setUidFinder(Finder(ctx.applicationContext))
    }

    /** Счётчики для лога: сколько новых соединений определено по каждому uid и сколько — нет. */
    private val found = ConcurrentHashMap<Int, AtomicInteger>()
    private val unknown = AtomicInteger()

    /**
     * Сводка с прошлого вызова: «пакет → маршрут: N соединений». Лог ядра про соединения
     * есть только в подробном режиме, а эта строка видна всегда и коротко.
     */
    fun drainSummary(ctx: Context, routeOf: (String) -> String?): String? {
        val snap = found.keys.toList().associateWith { found.remove(it)?.get() ?: 0 }.filterValues { it > 0 }
        val miss = unknown.getAndSet(0)
        if (snap.isEmpty() && miss == 0) return null
        val pm = ctx.packageManager
        val parts = snap.entries.sortedByDescending { it.value }.map { (uid, n) ->
            val pkgs = pm.getPackagesForUid(uid)?.toList().orEmpty()
            val name = pkgs.firstOrNull() ?: "uid $uid"
            val route = pkgs.firstNotNullOfOrNull(routeOf) ?: "без маршрута"
            "$name → $route: $n"
        }
        return (parts + listOfNotNull(if (miss > 0) "не определено (система, DNS): $miss" else null)).joinToString(", ")
    }

    fun detach() {
        if (supported) runCatching { xraycore.Xraycore.setUidFinder(null) }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private class Finder(ctx: Context) : xraycore.UidFinder {
        private val cm = ctx.getSystemService(ConnectivityManager::class.java)

        override fun findUid(network: String, srcIP: String, srcPort: Int, dstIP: String, dstPort: Int): Int {
            val uid = try {
                val proto = if (network == "udp") OsConstants.IPPROTO_UDP else OsConstants.IPPROTO_TCP
                cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(InetAddresses.parseNumericAddress(srcIP), srcPort),
                    InetSocketAddress(InetAddresses.parseNumericAddress(dstIP), dstPort),
                )
            } catch (e: Exception) {
                -1
            }
            if (uid >= 0) found.getOrPut(uid) { AtomicInteger() }.incrementAndGet() else unknown.incrementAndGet()
            return uid
        }
    }
}
