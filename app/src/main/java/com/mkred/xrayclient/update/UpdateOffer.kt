package com.mkred.xrayclient.update

/** Отложенное уведомление действует только для этой сборки и текущего сеанса. */
data class UpdateOffer(
    val release: Updater.Release? = null,
    val deferred: Boolean = false,
    val needsConfirmation: Boolean = false,
) {
    fun checked(latest: Updater.Release?, installing: Boolean): UpdateOffer {
        val same = latest != null && latest.versionCode == release?.versionCode
        return UpdateOffer(
            release = latest,
            deferred = same && deferred,
            needsConfirmation = installing && latest != null && !same,
        )
    }
}
