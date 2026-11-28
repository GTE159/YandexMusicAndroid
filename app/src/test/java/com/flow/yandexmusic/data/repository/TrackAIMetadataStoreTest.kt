package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMAIGenerationStatus
import com.flow.yandexmusic.domain.model.YMTrackCreditItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class TrackAIMetadataStoreTest {

    @Test
    fun loadNow_normalizesTrackIdAndIsolatesPerTrackStatusFlow() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var calls = 0
        val store = TrackAIMetadataStore(
            fetcher = TrackCreditsFetcher { cleanId ->
                calls++
                assertEquals("555", cleanId)
                listOf(YMTrackCreditItem(title = "Использование ИИ", value = "Создано полностью с помощью ИИ"))
            },
            dispatcher = dispatcher
        )

        val flow555 = store.statusFlow("555:999")
        val flowSibling = store.statusFlow("777")
        assertEquals(YMAIGenerationStatus.Unknown, flow555.value)

        val resolved = store.loadNow("555:111")
        assertTrue(resolved is YMAIGenerationStatus.Full)
        assertEquals(resolved, flow555.value)
        assertEquals(YMAIGenerationStatus.Unknown, flowSibling.value)

        // Second lookup hits LRU cache without hitting network again
        store.loadNow("555")
        assertEquals(1, calls)
    }

    @Test
    fun errorCooldowns_keepStatusUnknownAndRespectRetryWindow() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var nowMs = 1_000_000L
        var attempts = 0
        var shouldFail = true
        val store = TrackAIMetadataStore(
            fetcher = TrackCreditsFetcher {
                attempts++
                if (shouldFail) {
                    throw YMAPIException.HttpError(429, "rate limited")
                }
                listOf(YMTrackCreditItem(title = "Использование ИИ", value = "Частично"))
            },
            clockMs = { nowMs },
            dispatcher = dispatcher
        )

        val first = store.loadNow("404")
        assertEquals(YMAIGenerationStatus.Unknown, first)
        assertEquals(1, attempts)

        // Normal prefetch during 120s cooldown must be skipped
        nowMs += 30_000L
        store.prefetch("404")
        assertEquals(1, attempts)

        // Past 120s cooldown should retry and succeed
        shouldFail = false
        nowMs += 95_000L
        store.prefetch("404")
        assertEquals(2, attempts)
        assertTrue(store.statusFlow("404").value is YMAIGenerationStatus.Partial)
    }

    @Test
    fun concurrencyLimit_andLifoNormalQueueCap_behaveCorrectly() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val inFlight = AtomicInteger(0)
        val maxSeenInFlight = AtomicInteger(0)
        val dispatchedOrder = mutableListOf<String>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

        val store = TrackAIMetadataStore(
            fetcher = TrackCreditsFetcher { cleanId ->
                dispatchedOrder.add(cleanId)
                val cur = inFlight.incrementAndGet()
                maxSeenInFlight.updateAndGet { prev -> maxOf(prev, cur) }
                gates.getOrPut(cleanId) { CompletableDeferred() }.await()
                inFlight.decrementAndGet()
                emptyList()
            },
            maxConcurrentRequests = 2,
            maxPendingNormalQueue = 3,
            dispatcher = dispatcher
        )

        // Enqueue 5 normal items: first 2 start immediately, leaving capacity=3 for normal queue ("3","4","5") ->
        // Actually if we add 6 items total: "1","2" active; "3","4","5" queued, then "6" evicts "3"!
        for (i in 1..6) {
            store.prefetch("$i")
        }
        assertEquals(2, maxSeenInFlight.get())

        // High priority "99" must preempt LIFO normal queue
        store.ensureLoaded("99", TrackAIPrefetchPriority.HIGH)

        // Complete "1" -> "99" must dispatch before "6","5","4"
        gates["1"]?.complete(Unit)
        assertTrue(dispatchedOrder.contains("99"))

        gates["2"]?.complete(Unit)
        gates["99"]?.complete(Unit)
        while (gates.values.any { !it.isCompleted }) {
            gates.values.toList().forEach { it.complete(Unit) }
        }
        for (i in 4..6) {
            gates["$i"]?.complete(Unit)
        }

        // "3" was evicted from normal queue cap of 3
        assertFalse(dispatchedOrder.contains("3"))
    }
}
