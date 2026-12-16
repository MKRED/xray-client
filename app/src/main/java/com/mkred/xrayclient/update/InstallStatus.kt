package com.mkred.xrayclient.update

import android.content.pm.PackageInstaller
import com.mkred.xrayclient.log.Sanitizer

private fun String.diagnostic() = Sanitizer.clean(take(1024).replace(Regex("[\\p{Cntrl}]+"), " ")).trim()

private fun storageError(message: String) = listOf(
    "INSTALL_FAILED_INSUFFICIENT_STORAGE", "ENOSPC", "No space left", "not enough space",
    "insufficient storage", "insufficient space", "not enough free space",
).any { message.contains(it, ignoreCase = true) } ||
    (message.contains("Failed to allocate") && message.contains("allocatable"))

internal fun installStatus(status: Int, message: String?): String {
    val detail = message.orEmpty().diagnostic()
    val reason = when {
        status == PackageInstaller.STATUS_SUCCESS -> "Обновление установлено"
        status == PackageInstaller.STATUS_PENDING_USER_ACTION -> "Ожидается подтверждение установки"
        storageError(detail) -> "Недостаточно места для установки"
        status == PackageInstaller.STATUS_FAILURE_STORAGE -> "Недостаточно места или хранилище недоступно"
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> "Установка отменена или прервана"
        status == PackageInstaller.STATUS_FAILURE_BLOCKED -> "Установка заблокирована системой"
        status == PackageInstaller.STATUS_FAILURE_INVALID -> "Некорректный APK"
        status == PackageInstaller.STATUS_FAILURE_CONFLICT -> "Конфликт с установленным пакетом или его подписью"
        status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "APK несовместим с устройством"
        status == PackageInstaller.STATUS_FAILURE_TIMEOUT -> "Истекло время ожидания установки"
        else -> "Ошибка установки"
    }
    return "$reason (status=$status)" + if (detail.isEmpty()) "" else " · $detail"
}

// При резервировании места Android может выбросить IOException ещё до Session.commit().
internal fun updateError(error: Throwable): String {
    val description = generateSequence(error) { it.cause }.take(4)
        .joinToString(" · ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.diagnostic()
    return if (storageError(description)) "Недостаточно места · $description" else description
}
