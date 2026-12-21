package com.mkred.xrayclient.update

import android.content.pm.PackageInstaller
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UpdateSessionTest {
    private val session = UpdateSession()

    @Test fun simultaneousStartsAdmitOneDownload() {
        val pool = Executors.newFixedThreadPool(2)
        val start = CyclicBarrier(2)
        try {
            val attempts = List(2) {
                pool.submit<UpdateSession.Download?> {
                    session.begin {
                        start.await(5, TimeUnit.SECONDS)
                        emptyList()
                    }
                }
            }
            val winner = attempts.mapNotNull { it.get(5, TimeUnit.SECONDS) }.single()
            session.progress(winner, Updater.Progress(100, 100))
            assertNull(session.begin { emptyList() })
            assertTrue(session.submit(winner, 1))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun cancellationBeforeSubmitBlocksCommitUntilCleanup() {
        val first = session.begin { emptyList() }!!
        session.cancel()
        assertTrue(first.cancelled)
        assertFalse(session.submit(first, 1))
        assertNull(session.begin { emptyList() })
        session.endDownload(first)
        assertNotNull(session.begin { emptyList() })
    }

    @Test fun downloadCleanupAndPendingConfirmationKeepInstallationLocked() {
        val attempt = session.begin { emptyList() }!!
        assertTrue(session.submit(attempt, 1))
        session.cancel()
        session.endDownload(attempt)
        assertNull(session.begin { emptyList() })
        assertTrue(session.onStatus(1, PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals(UpdateState.Installing(1, awaitingConfirmation = true), session.state.value)
        assertNull(session.begin { emptyList() })
    }

    @Test fun terminalStatusAllowsRetryEvenIfAndroidStillListsTheSession() {
        for (status in listOf(PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_STORAGE, PackageInstaller.STATUS_FAILURE_TIMEOUT)) {
            val tracker = UpdateSession()
            assertTrue(tracker.submit(tracker.begin { emptyList() }!!, 1))
            assertFalse(tracker.onStatus(1, status))
            tracker.reconcile { listOf(UpdateState.Installing(1)) }
            assertNotNull(tracker.begin { emptyList() })
        }
    }

    @Test fun immediateResultAndLateCallbacksCannotAffectNextAttempt() {
        val first = session.begin { emptyList() }!!
        assertTrue(session.submit(first, 1))
        session.onStatus(1, PackageInstaller.STATUS_FAILURE_ABORTED)
        val second = session.begin { emptyList() }!!
        session.endDownload(first)
        assertTrue(session.submit(second, 2))
        assertFalse(session.onStatus(1, PackageInstaller.STATUS_PENDING_USER_ACTION))
        session.onStatus(1, PackageInstaller.STATUS_SUCCESS)
        assertEquals(UpdateState.Installing(2), session.state.value)
        assertNull(session.begin { emptyList() })
    }

    @Test fun restoredSessionBlocksUntilItDisappearsFromAndroid() {
        session.reconcile { listOf(UpdateState.Installing(1)) }
        assertNull(session.begin { emptyList() })
        assertThrows(IllegalStateException::class.java) {
            session.reconcile { error("PackageInstaller unavailable") }
        }
        assertNull(session.begin { emptyList() })
        session.reconcile { emptyList() }
        assertNotNull(session.begin { emptyList() })
    }

    @Test fun preflightDiscoversInstallationBeforeStartingAnotherDownload() {
        assertNull(session.begin { listOf(UpdateState.Installing(1)) })
        assertEquals(UpdateState.Installing(1), session.state.value)
        assertNull(session.begin { emptyList() })
    }

    @Test fun delayedSessionSnapshotCannotClearNewInstallation() {
        session.reconcile { listOf(UpdateState.Installing(1)) }
        session.reconcile {
            session.onStatus(1, PackageInstaller.STATUS_FAILURE_ABORTED)
            assertTrue(session.submit(session.begin { emptyList() }!!, 2))
            emptyList()
        }
        assertEquals(UpdateState.Installing(2), session.state.value)
    }

    @Test fun finalResultDuringPreflightInvalidatesOldSnapshot() {
        val download = session.begin {
            session.onStatus(1, PackageInstaller.STATUS_FAILURE_ABORTED)
            listOf(UpdateState.Installing(1))
        }
        assertNull(download)
        assertEquals(UpdateState.Idle, session.state.value)
        assertNotNull(session.begin { emptyList() })
    }

    @Test fun confirmationDuringPreflightPreventsDownload() {
        val download = session.begin {
            session.reconcile { listOf(UpdateState.Installing(1)) }
            assertTrue(session.onStatus(1, PackageInstaller.STATUS_PENDING_USER_ACTION))
            emptyList()
        }
        assertNull(download)
        assertEquals(UpdateState.Installing(1, awaitingConfirmation = true), session.state.value)
    }

    @Test fun failedCommitAndStaleProgressDoNotBlockRetry() {
        val first = session.begin { emptyList() }!!
        assertTrue(session.submit(first, 1))
        session.finish(1)
        val second = session.begin { emptyList() }!!
        session.progress(first, Updater.Progress(100, 100))
        session.endDownload(first)
        assertEquals(UpdateState.Downloading(Updater.Progress(0, -1)), session.state.value)
        assertTrue(session.submit(second, 2))
    }
}
