package com.mkred.xrayclient.update

import android.content.pm.PackageInstaller
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface UpdateState {
    data object Idle : UpdateState
    data class Downloading(val progress: Updater.Progress) : UpdateState
    data class Installing(val sessionId: Int, val awaitingConfirmation: Boolean = false) : UpdateState
}

/** Одна попытка на весь процесс. После передачи APK владельцем становится сессия Android. */
internal class UpdateSession {
    private val current = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = current.asStateFlow()

    class Download {
        @Volatile var cancelled = false
        @Volatile var call: okhttp3.Call? = null
    }

    private var download: Download? = null
    private var lastFinished: Int? = null
    private var revision = 0L

    private fun transition(next: UpdateState) {
        revision++
        current.value = next
    }

    fun begin(read: () -> List<UpdateState.Installing>): Download? = inspect(true, read)

    fun reconcile(read: () -> List<UpdateState.Installing>) {
        inspect(false, read)
    }

    /** Читаем Android вне блокировки. Принимаем снимок и разрешаем загрузку одним действием. */
    private fun inspect(start: Boolean, read: () -> List<UpdateState.Installing>): Download? {
        val before = synchronized(this) {
            if (download != null || (start && current.value != UpdateState.Idle)) return null
            revision
        }
        val sessions = read()
        synchronized(this) {
            // Пока ждали Android, могла смениться попытка или прийти результат установки.
            if (before != revision) return null
            val previous = (current.value as? UpdateState.Installing)?.sessionId
            val existing = sessions.firstOrNull { it.sessionId == previous }
                ?: sessions.firstOrNull { it.sessionId != lastFinished }
            if (existing != null || previous != null) {
                transition(existing ?: UpdateState.Idle)
                return null
            }
            if (!start) return null
            val attempt = Download()
            download = attempt
            transition(UpdateState.Downloading(Updater.Progress(0, -1)))
            return attempt
        }
    }

    @Synchronized
    fun progress(attempt: Download, progress: Updater.Progress) {
        if (download === attempt && !attempt.cancelled) current.value = UpdateState.Downloading(progress)
    }

    fun cancel() {
        val attempt = synchronized(this) {
            val active = download ?: return
            active.cancelled = true
            active
        }
        // Не разрешаем следующую загрузку до завершения очистки предыдущей.
        attempt.call?.cancel()
    }

    @Synchronized
    fun endDownload(attempt: Download) {
        if (download !== attempt) return
        download = null
        transition(UpdateState.Idle)
    }

    /** Регистрируем id до commit(): результат может прийти до возврата из него. */
    @Synchronized
    fun submit(attempt: Download, id: Int): Boolean {
        if (download !== attempt || attempt.cancelled) return false
        download = null
        transition(UpdateState.Installing(id))
        return true
    }

    /** Только ожидаемое подтверждение открывает системный диалог. */
    @Synchronized
    fun onStatus(id: Int, status: Int): Boolean {
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if ((current.value as? UpdateState.Installing)?.sessionId != id) return false
            transition(UpdateState.Installing(id, awaitingConfirmation = true))
            return true
        }
        if (status >= 0) finish(id)
        return false
    }

    @Synchronized
    fun finish(id: Int) {
        if (current.value != UpdateState.Idle && (current.value as? UpdateState.Installing)?.sessionId != id) return
        // Android может ещё вернуть эту сессию в mySessions после итогового callback.
        lastFinished = id
        transition(UpdateState.Idle)
    }
}
