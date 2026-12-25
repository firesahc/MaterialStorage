package me.gm.cleaner.client.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RecordListBufferTest {
    private class Query {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val windows = mutableListOf<CompletableDeferred<Unit>>()
        val snapshots = mutableListOf<List<Int>>()
        val buffer = RecordListBuffer<Int>(
            scope,
            waitForWindow = {
                val window = CompletableDeferred<Unit>()
                windows.add(window)
                window.await()
            },
            publish = { snapshots.add(it) },
        )
    }

    @Test
    fun firstEventStartsOneWindowAndRepeatedRowsArePreserved() {
        val query = Query()
        query.buffer.appendHistory(listOf(2, 1))
        query.buffer.publishSnapshot()
        listOf(3, 3, 4).forEach(query.buffer::onEvent)
        assertEquals(1, query.snapshots.size)
        query.windows.single().complete(Unit)
        assertEquals(listOf(listOf(2, 1), listOf(4, 3, 3, 2, 1)), query.snapshots)
        assertEquals(2, query.buffer.historySize)
    }

    @Test
    fun continuousBurstFlushesAtCapacityAndLeavesOneTailWindow() {
        val query = Query()
        query.buffer.appendHistory(List(10_000) { -it })
        (1..1001).forEach(query.buffer::onEvent)
        assertEquals(10, query.snapshots.size)
        assertEquals(1000, query.snapshots.last().first())
        query.windows.forEach { it.complete(Unit) }
        assertEquals(11, query.snapshots.size)
        assertEquals((1001 downTo 1).toList(), query.snapshots.last().take(1001))
        assertEquals(10_000, query.buffer.historySize)
    }

    @Test
    fun pagePublicationDrainsPendingRowsWithoutAdvancingHistoryOrRepeatingFlush() {
        val query = Query()
        query.buffer.appendHistory(listOf(4, 3))
        query.buffer.onEvent(5)
        query.buffer.appendHistory(listOf(2, 1))
        query.buffer.publishSnapshot()
        query.buffer.onEvent(6)
        query.windows.first().complete(Unit)
        assertEquals(listOf(5, 4, 3, 2, 1), query.snapshots.single())
        query.windows.last().complete(Unit)
        assertEquals(listOf(6, 5, 4, 3, 2, 1), query.snapshots.last())
        assertEquals(4, query.buffer.historySize)
    }

    @Test
    fun cancellingQueryDiscardsPendingWindowAndNextQueryStartsEmpty() {
        val previous = Query()
        previous.buffer.appendHistory(listOf(1))
        previous.buffer.onEvent(2)
        previous.scope.cancel()
        val next = Query()
        next.buffer.onEvent(3)
        previous.windows.single().complete(Unit)
        next.windows.single().complete(Unit)
        assertTrue(previous.snapshots.isEmpty())
        assertEquals(listOf(3), next.snapshots.single())
        assertEquals(0, next.buffer.historySize)
    }

    @Test
    fun exactAndPartialLastPagesCloseOnceAndNeverRequestPastCount() {
        for (count in listOf(0, 3, 4)) {
            val requests = mutableListOf<Int>()
            var closes = 0
            val history = RecordHistory(count, { size ->
                requests.add(size)
                listOf(1)
            }, { closes++ })
            val query = Query()
            repeat(5) { query.buffer.appendHistory(history.read(query.scope, 2)) }
            assertEquals(count, query.buffer.historySize)
            assertEquals(1, closes)
            history.close()
            assertEquals(1, closes)
            assertEquals(0, history.remaining)
            assertEquals(count, requests.size)
            if (count == 3) assertEquals(listOf(2, 1, 1), requests)
        }
    }

    @Test
    fun cancelledInFlightReadIsDiscardedBeforeTheNextRequest() {
        val query = Query()
        var closes = 0
        val history = RecordHistory(5, {
            query.scope.cancel()
            listOf(1)
        }, { closes++ })
        val error = runCatching {
            query.buffer.appendHistory(history.read(query.scope, 5))
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        history.close()
        assertEquals(1, closes)
        assertEquals(0, query.buffer.historySize)
    }

    @Test
    fun emptyReplyBeforeDeclaredEndRequiresRetry() {
        val query = Query()
        val history = RecordHistory<Int>(2, { emptyList() }, {})
        assertTrue(runCatching { history.read(query.scope, 2) }.exceptionOrNull() is IOException)
        history.close()
    }
}
