package com.mkred.xrayclient.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.net.Uri
import android.provider.Settings
import com.mkred.xrayclient.BuildConfig
import com.mkred.xrayclient.core.Net
import com.mkred.xrayclient.data.AppStore
import com.mkred.xrayclient.log.AppLog
import com.mkred.xrayclient.service.VpnStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Обновление из GitHub Releases. CI на каждую сборку публикует релиз
 * с тегом v1.0.<номер сборки> и файлом xray-client.apk.
 */
object Updater {

    /** Ход загрузки: сколько скачано и сколько всего (-1, если сервер не сообщил размер). */
    data class Progress(val done: Long, val total: Long) {
        val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    }

    /** Скачивание отменено кнопкой «Отменить» — это не ошибка. */
    class Cancelled : Exception("Скачивание отменено")

    /**
     * Через VPN или напрямую — настройка «Скачивать обновления через VPN».
     * Читается при каждом запросе, поэтому переключатель действует сразу и ядро не трогает.
     */
    private fun path() = Net.FixedPath(
        updatePort(AppStore.data.value, VpnStateHolder.state.value, Net.proxyPort, Net.routePorts),
    )

    private val updates = UpdateSession()
    val state = updates.state

    fun cancelDownload() = updates.cancel()

    /** После commit() сессия может быть неактивной, пока Android ждёт подтверждения. */
    private fun ownSessions(context: Context) = context.packageManager.packageInstaller.mySessions
        .filter { it.appPackageName == context.packageName }

    private fun List<PackageInstaller.SessionInfo>.busySessions() =
        filter { it.isSealed || it.isActive }.map {
            UpdateState.Installing(it.sessionId, awaitingConfirmation = it.isSealed && !it.isActive)
        }

    fun refreshSession(context: Context) {
        runCatching { updates.reconcile { ownSessions(context).busySessions() } }
            .onFailure { AppLog.w("Update", "Проверка сессий: ${updateError(it)}") }
    }

    internal fun onInstallStatus(context: Context, id: Int, status: Int): Boolean {
        // BroadcastReceiver может первым запустить новый процесс.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && state.value == UpdateState.Idle) {
            refreshSession(context)
        }
        return updates.onStatus(id, status)
    }

    /** Выход на случай, если система не показала окно подтверждения. */
    fun cancelPendingInstall(context: Context, id: Int) {
        val waiting = UpdateState.Installing(id, awaitingConfirmation = true)
        if (state.value != waiting) return
        val info = ownSessions(context).firstOrNull { it.sessionId == id }
        if (info != null) {
            check(info.isSealed && !info.isActive) { "Android уже выполняет установку" }
            if (state.value != waiting) return
            context.packageManager.packageInstaller.abandonSession(id)
            AppLog.install("Сессия $id · Ожидание установки отменено")
        }
        updates.finish(id)
    }

    internal fun confirmationFailed(id: Int) = updates.finish(id)

    data class Release(val versionCode: Int, val tag: String, val apkUrl: String, val notes: String)

    suspend fun checkLatest(): Result<Release?> = withContext(Dispatchers.IO) {
        runCatching {
            val path = path()
            val release = runCatching { fromApi(path) }
                .recoverCatching { e ->
                    AppLog.w("Update", "API GitHub недоступен (${e.message}), пробую страницу релизов")
                    fromReleasesPage(path)
                }.getOrThrow()
            AppLog.i("Update", "Последний релиз ${release.tag}, установлена сборка ${BuildConfig.VERSION_CODE}")
            release.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        }.onFailure { AppLog.w("Update", "Проверка обновлений: ${it.message}") }
    }

    private fun fromApi(path: Net.FixedPath): Release {
        val json = Net.request(
            "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest",
            headers = mapOf("Accept" to "application/vnd.github+json"),
            fixedPath = path,
        ) { it.inputStream.bufferedReader().use { r -> r.readText() } }
        val o = JSONObject(json)
        val tag = o.getString("tag_name")
        val assets = o.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.getString("name").endsWith(".apk") }
            ?: error("В релизе $tag нет APK")
        return Release(codeOf(tag), tag, apk.getString("browser_download_url"), o.optString("body"))
    }

    /** Запасной путь: github.com/…/releases/latest перенаправляет на страницу последнего тега. */
    private fun fromReleasesPage(path: Net.FixedPath): Release {
        val repo = BuildConfig.UPDATE_REPO
        val finalUrl = Net.request("https://github.com/$repo/releases/latest", fixedPath = path) { it.url.toString() }
        val tag = finalUrl.substringAfterLast("/tag/", "").ifEmpty { error("Не удалось узнать последнюю версию") }
        return Release(codeOf(tag), tag, "https://github.com/$repo/releases/download/$tag/xray-client.apk", "")
    }

    private fun codeOf(tag: String) = tag.substringAfterLast('.').toIntOrNull() ?: 0

    suspend fun downloadAndInstall(context: Context, release: Release): Result<Unit> =
        withContext(Dispatchers.IO) {
            var active: UpdateSession.Download? = null
            var stage = "Проверка сессий"
            runCatching {
                val installer = context.packageManager.packageInstaller
                // Не начинаем запрос без успешной проверки сессий, даже после перезапуска.
                val existing by lazy(LazyThreadSafetyMode.NONE) { ownSessions(context) }
                val attempt = updates.begin { existing.busySessions() } ?: return@runCatching
                active = attempt
                val cancelled = { attempt.cancelled }
                val onProgress = { progress: Progress -> updates.progress(attempt, progress) }
                stage = "Доступ к установке"
                if (cancelled()) throw Cancelled()
                checkPermission(context)
                // Удаляем APK и незавершённые записи, оставшиеся после остановки процесса.
                File(context.cacheDir, "updates").listFiles()?.filter { it.name.endsWith(".apk") }?.forEach { it.delete() }
                runCatching {
                    existing.filter { !it.isActive && !it.isSealed }.forEach { installer.abandonSession(it.sessionId) }
                }.onFailure { AppLog.w("Update", "Очистка сессий: ${updateError(it)}") }
                stage = "Загрузка"
                val path = path()
                val route = if (path.port == null) "напрямую" else "через VPN"
                AppLog.i("Update", "Скачиваю ${release.tag} $route · ${context.freeSpace()}")
                Net.request(release.apkUrl, readTimeout = 30_000, fixedPath = path, onCall = { c ->
                    attempt.call = c
                    if (cancelled()) c.cancel()
                }) { conn ->
                    val total = conn.contentLengthLong
                    onProgress(Progress(0, total))
                    if (cancelled()) throw Cancelled()
                    stage = "Подготовка установки"
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        setAppPackageName(context.packageName)
                        if (total > 0) setSize(total)
                        if (Build.VERSION.SDK_INT >= 31) {
                            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                        }
                    }
                    val id = installer.createSession(params)
                    var committed = false
                    try {
                        installer.openSession(id).use { session ->
                            stage = "Запись APK в сессию $id"
                            val size = session.openWrite("base.apk", 0, total).use { out ->
                                val written = copyApk(conn.inputStream, out, total, cancelled, onProgress)
                                session.fsync(out)
                                written
                            }
                            if (cancelled()) throw Cancelled()
                            onProgress(Progress(size, size))
                            stage = "Передача установщику, сессия $id"
                            val callback = InstallReceiver.callback(context, id, release.versionCode)
                            AppLog.install("Скачан ${release.tag}: $size байт · сессия $id · ${context.freeSpace()}")
                            if (!updates.submit(attempt, id)) throw Cancelled()
                            session.commit(callback.intentSender)
                            committed = true
                        }
                    } finally {
                        if (!committed) {
                            runCatching { installer.abandonSession(id) }
                            updates.finish(id)
                        }
                    }
                }
            }.also {
                active?.let(updates::endDownload)
            }.recoverCatching { e ->
                if (active?.cancelled == true) throw Cancelled() else throw e
            }.onFailure {
                if (it is Cancelled) {
                    AppLog.i("Update", "Скачивание ${release.tag} отменено")
                } else {
                    AppLog.install("${release.tag} · $stage · ${updateError(it)} · ${context.freeSpace()}", failed = true)
                }
            }
        }

    /** Пишем сразу в установщик, чтобы на ТВ не требовалось место для второй копии APK. */
    internal fun copyApk(
        input: InputStream,
        out: OutputStream,
        total: Long,
        cancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
    ): Long {
        var done = 0L
        var lastReport = 0L
        val buf = ByteArray(64 * 1024)
        while (true) {
            if (cancelled()) throw Cancelled()
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            if (done - lastReport >= 256 * 1024) {
                lastReport = done
                onProgress(Progress(done, total))
            }
        }
        check(done > 0 && (total < 0 || done == total)) { "Неверный размер APK: получено $done из $total байт" }
        return done
    }

    private fun checkPermission(context: Context) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            // Один раз нужно разрешить установку из этого приложения
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            error("Разрешите установку обновлений и нажмите «Обновить» ещё раз")
        }
    }
}
