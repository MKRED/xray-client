package com.mkred.xrayclient.update

import android.content.pm.PackageInstaller
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class InstallStatusTest {
    @Test fun storageStatusPreservesAndroidCodeAndDetails() {
        val reason = "INSTALL_FAILED_INSUFFICIENT_STORAGE: not enough free space"
        val line = installStatus(PackageInstaller.STATUS_FAILURE_STORAGE, reason)
        assertTrue(line.startsWith("Недостаточно места для установки"))
        assertTrue(line.contains("status=6"))
        assertTrue(line.contains(reason))
    }

    @Test fun errorsBeforeCommit() {
        for (detail in listOf("ENOSPC", "No space left on device", "Failed to allocate 200 because only 10 allocatable")) {
            val line = updateError(IOException("openWrite", IOException(detail)))
            assertTrue(line.startsWith("Недостаточно места"))
            assertTrue(line.contains(detail))
        }
        assertFalse(updateError(IOException("timeout")).contains("Недостаточно места"))
    }

    @Test fun confirmationAndSuccessAreDistinct() {
        assertTrue(installStatus(-1, null).startsWith("Ожидается подтверждение"))
        assertTrue(installStatus(0, null).startsWith("Обновление установлено"))
    }

    @Test fun allFailuresIncludeCodeAndHumanExplanation() {
        val reasons = listOf("Ошибка", "заблокирована", "отменена", "Некорректный", "Конфликт",
            "хранилище", "несовместим", "Истекло")
        reasons.forEachIndexed { i, reason ->
            val status = i + 1
            val line = installStatus(status, null)
            assertTrue(line.contains(reason))
            assertTrue(line.contains("status=$status"))
        }
        assertTrue(installStatus(42, "OEM error").contains("status=42) · OEM error"))
    }

    @Test fun logIsOneLineAndRedactsLinks() {
        val line = installStatus(1, "failure\nhttps://example.com/private?token=secret\r\nnext")
        assertFalse(line.contains("secret"))
        assertEquals(1, line.lines().size)
    }

    @Test fun copiesBytesWithOrWithoutContentLength() {
        val data = ByteArray(350000) { it.toByte() }
        for (total in listOf(-1L, data.size.toLong())) {
            val out = ByteArrayOutputStream()
            val size = Updater.copyApk(data.inputStream(), out, total, { false }) {}
            assertEquals(data.size.toLong(), size)
            assertArrayEquals(data, out.toByteArray())
        }
    }

    @Test fun emptyTruncatedOrCancelledDownloadCannotProceedToCommit() {
        for (data in listOf(byteArrayOf(), byteArrayOf(1))) {
            assertThrows(IllegalStateException::class.java) {
                Updater.copyApk(data.inputStream(), ByteArrayOutputStream(), 2, { false }) {}
            }
        }
        val out = ByteArrayOutputStream()
        assertThrows(Updater.Cancelled::class.java) {
            Updater.copyApk(ByteArray(350000).inputStream(), out, -1, { out.size() > 0 }) {}
        }
        assertTrue(out.size() in 1 until 350000)
    }
}
