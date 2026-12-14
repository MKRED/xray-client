package com.mkred.xrayclient.update

import org.junit.Assert.*
import org.junit.Test

class UpdateOfferTest {
    private val first = Updater.Release(99, "v1.0.99", "first.apk", "")
    private val latest = Updater.Release(100, "v1.0.100", "latest.apk", "")
    private val deferred = UpdateOffer(first, deferred = true)

    @Test fun checkingAgainKeepsSameVersionDeferred() {
        val result = deferred.checked(first.copy(notes = "notes"), installing = false)
        assertTrue(result.deferred)
        assertEquals(first.versionCode, result.release?.versionCode)
    }

    @Test fun newVersionRestoresNotificationWithoutStartingDownload() {
        assertEquals(UpdateOffer(latest), deferred.checked(latest, installing = false))
    }

    @Test fun changedVersionNeedsConfirmationBeforeDownload() {
        val result = deferred.checked(latest, installing = true)
        assertEquals(latest, result.release)
        assertTrue(result.needsConfirmation)
        assertFalse(result.deferred)
        assertFalse(result.checked(latest, installing = true).needsConfirmation)
    }

    @Test fun unchangedVersionUsesFreshDownloadUrl() {
        val result = deferred.checked(first.copy(apkUrl = "fresh.apk"), installing = true)
        assertEquals("fresh.apk", result.release?.apkUrl)
        assertFalse(result.needsConfirmation)
    }

    @Test fun withdrawnReleaseClearsOffer() {
        assertEquals(UpdateOffer(), deferred.checked(null, installing = true))
    }
}
