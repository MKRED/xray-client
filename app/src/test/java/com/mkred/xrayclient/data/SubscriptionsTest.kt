package com.mkred.xrayclient.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class SubscriptionsTest {
    @get:Rule val server = MockWebServer()
    private val initial = AppStore.data.value
    private val oldUrl get() = server.url("/old").toString()
    private val newUrl get() = server.url("/new").toString()

    // Тест сам выбирает порядок ответов, без задержек по таймеру.
    private class Exchange {
        val path = CompletableDeferred<String?>()
        val reply = CompletableFuture<MockResponse>()

        suspend fun awaitRequest(expected: String) {
            assertEquals(expected, withTimeout(5_000) { path.await() })
        }
    }

    private val first = Exchange()
    private val second = Exchange()

    @Before fun setUp() {
        val exchanges = ConcurrentLinkedQueue(listOf(first, second))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val exchange = exchanges.remove()
                exchange.path.complete(request.path)
                return exchange.reply.get(10, TimeUnit.SECONDS)
            }
        }
        AppStore.update {
            AppData(
                subscriptions = listOf(Subscription("s", "Test", oldUrl)),
                profiles = listOf(StoredProfile("hy2://test@initial.example#Initial", "s")),
            )
        }
    }

    @After fun tearDown() {
        AppStore.update { initial }
    }

    private fun response(name: String, total: Int) = MockResponse()
        .setHeader("subscription-userinfo", "total=$total")
        .setBody("hy2://test@${name.lowercase()}.example#$name")

    @Test fun xrayJsonRefreshRestoresProfilesAndKeepsThemOnEmptyResponse() = runBlocking {
        first.reply.complete(MockResponse().setHeader("Content-Type", "application/json")
            .setHeader("subscription-userinfo", "total=987")
            .setBody(javaClass.getResource("/xray.json")!!.readText()))
        assertEquals(2, Subscriptions.refresh("s")?.getOrThrow())
        val saved = AppStore.usable.value
        assertEquals(listOf("tcp", "xhttp"), saved.map { it.network })
        assertTrue(saved.all { it.subscriptionId == "s" })
        assertEquals(987L, AppStore.data.value.subscriptions.single().info?.total)
        second.reply.complete(MockResponse().setBody("""{"outbounds":[{"protocol":"freedom"}]}"""))
        assertTrue(Subscriptions.refresh("s")?.isFailure == true)
        assertEquals(saved, AppStore.usable.value)
    }

    private fun delayedRefresh(
        late: MockResponse = response("Old", 100),
        next: MockResponse = response("New", 200),
        whileWaiting: suspend () -> Unit,
    ) = runBlocking {
        second.reply.complete(next)
        val pending = async { Subscriptions.refreshAll() }
        val expected = try {
            first.awaitRequest("/old")
            assertTrue(Subscriptions.busy.value)
            whileWaiting()
            assertFalse(Subscriptions.busy.value)
            AppStore.data.value
        } finally {
            first.reply.complete(late)
        }
        val results = pending.await()
        assertEquals(expected, AppStore.data.value)
        assertTrue(results.isEmpty())
    }

    private suspend fun checkFresh(url: String) {
        second.awaitRequest(URL(url).path)
        val sub = AppStore.data.value.subscriptions.single()
        assertEquals(url, sub.url)
        assertNull(sub.lastError)
        assertTrue(sub.updatedAt > 0)
        assertEquals(200L, sub.info?.total)
        assertEquals("New", AppStore.usable.value.single().name)
    }

    @Test fun oldUrlCannotReplaceNewServers() = delayedRefresh {
        assertEquals(1, Subscriptions.edit("s", "New name", newUrl)?.getOrThrow())
        checkFresh(newUrl)
    }

    @Test fun latestRequestWinsEvenForSameUrl() = delayedRefresh {
        assertEquals(1, Subscriptions.refresh("s")?.getOrThrow())
        checkFresh(oldUrl)
    }

    @Test fun lateFailureCannotSetErrorAfterSuccess() = delayedRefresh(late = MockResponse().setResponseCode(503)) {
        assertEquals(1, Subscriptions.refresh("s")?.getOrThrow())
        checkFresh(oldUrl)
    }

    @Test fun removedSubscriptionCannotRestoreServers() {
        delayedRefresh {
            Subscriptions.remove("s")
            assertTrue(AppStore.data.value.subscriptions.isEmpty())
            assertTrue(AppStore.data.value.profiles.isEmpty())
        }
        assertTrue(AppStore.profiles.value.isEmpty())
        assertTrue(AppStore.usable.value.isEmpty())
    }

    @Test fun latestFailureKeepsPreviousServersAndRejectsLateSuccess() =
        delayedRefresh(next = MockResponse().setResponseCode(503)) {
            assertTrue(Subscriptions.edit("s", "Test", newUrl)?.isFailure == true)
            val sub = AppStore.data.value.subscriptions.single()
            assertEquals(newUrl, sub.url)
            assertEquals("HTTP 503", sub.lastError)
            assertEquals("Initial", AppStore.usable.value.single().name)
        }

    @Test fun oldResponseWhileNewerRequestIsPendingIsIgnored() = runBlocking {
        val old = async { Subscriptions.refresh("s") }
        first.awaitRequest("/old")
        val newer = async { Subscriptions.refresh("s") }
        try {
            second.awaitRequest("/old")
            first.reply.complete(response("Old", 100))
            assertNull(old.await())
            assertTrue(Subscriptions.busy.value)
            assertEquals("Initial", AppStore.usable.value.single().name)
        } finally {
            second.reply.complete(response("New", 200))
        }
        assertEquals(1, newer.await()?.getOrThrow())
        checkFresh(oldUrl)
        assertFalse(Subscriptions.busy.value)
    }

    @Test fun anotherSubscriptionAndRenameDoNotInvalidateRequest() = runBlocking {
        val pending = async { Subscriptions.refresh("s") }
        try {
            first.awaitRequest("/old")
            assertNull(Subscriptions.edit("s", "Renamed", oldUrl))
            second.reply.complete(response("New", 200))
            assertEquals(1, Subscriptions.add(newUrl, "Other")?.getOrThrow())
            assertTrue(Subscriptions.busy.value)
        } finally {
            first.reply.complete(response("Old", 100))
        }
        assertEquals(1, pending.await()?.getOrThrow())
        assertEquals("Renamed", AppStore.data.value.subscriptions.single { it.id == "s" }.name)
        assertEquals(setOf("Old", "New"), AppStore.usable.value.map { it.name }.toSet())
        assertFalse(Subscriptions.busy.value)
    }

    @Test fun cancellationClearsBusyWithoutSavingAnError() = runBlocking {
        val before = AppStore.data.value
        val pending = async { Subscriptions.refresh("s") }
        try {
            first.awaitRequest("/old")
            pending.cancel()
        } finally {
            first.reply.complete(response("Old", 100))
        }
        pending.join()
        assertEquals(before, AppStore.data.value)
        assertFalse(Subscriptions.busy.value)
    }
}
