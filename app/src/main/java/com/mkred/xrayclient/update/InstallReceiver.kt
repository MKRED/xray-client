package com.mkred.xrayclient.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.IntentCompat
import com.mkred.xrayclient.log.AppLog

internal fun Context.freeSpace(): String = "свободно ${filesDir.usableSpace / (1024 * 1024)} МиБ"

/** Явный получатель в манифесте работает и после выгрузки процесса с экраном обновления. */
class InstallReceiver : BroadcastReceiver() {
    companion object {
        private const val SESSION = "updateSession"
        private const val VERSION = "updateVersion"

        fun callback(context: Context, id: Int, version: Int): PendingIntent {
            val intent = Intent(context, InstallReceiver::class.java)
                .putExtra(SESSION, id).putExtra(VERSION, version)
            // PackageInstaller дополняет intent результатом. Один адрес для подтверждения и итога.
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(SESSION, -1)
        if (id < 0 || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, id) != id) return
        if (!intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return
        val version = intent.getIntExtra(VERSION, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val result = installStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        val prefix = "Сборка $version, сессия $id"
        AppLog.install("$prefix · $result · ${context.freeSpace()}", failed = status > 0)
        if (!Updater.onInstallStatus(context, id, status)) return

        runCatching {
            val confirmation = checkNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)) {
                "Android не передал окно подтверждения"
            }
            context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            AppLog.install("$prefix · Не удалось запросить подтверждение: ${updateError(it)}", failed = true)
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
                .onSuccess { Updater.confirmationFailed(id) }
                .onFailure { Updater.refreshSession(context) }
        }
    }
}
