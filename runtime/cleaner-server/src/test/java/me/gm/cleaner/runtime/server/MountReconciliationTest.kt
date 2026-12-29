package me.gm.cleaner.runtime.server

import me.gm.cleaner.runtime.server.MountReconciliation.Result
import me.gm.cleaner.runtime.server.MountReconciliation.View
import me.gm.cleaner.runtime.server.process.ProcessKey
import org.junit.Assert.*
import org.junit.Test

class MountReconciliationTest {
    private val first = ProcessKey(11, 10001, 1)
    private val second = ProcessKey(12, 10001, 1)
    private val batch = MountReconciliation()
    private val views = linkedMapOf(first to View.MISMATCH, second to View.MISMATCH)
    private val calls = mutableListOf<ProcessKey>()
    private var current = true
    private var available = true

    private fun runBatch(apply: (ProcessKey) -> Result = { Result.APPLIED }) =
        batch.reconcile({ current }, { if (available) views.keys.associateWith { it } else null },
            { views.getValue(it) }) {
            calls += it
            views[it] = View.MATCH
            apply(it)
        }

    @Test fun finalPassCatchesInvalidationOfEarlierSuccess() {
        assertFalse(runBatch {
            if (it == second) views[first] = View.MISMATCH
            Result.APPLIED
        })
        assertTrue(runBatch())
        assertEquals(listOf(first, second, first), calls)
    }

    @Test fun onlyIncompleteInstanceIsRetried() {
        assertFalse(runBatch {
            if (it == second) {
                views[it] = View.MISMATCH
                Result.RETRY
            } else Result.APPLIED
        })
        assertTrue(runBatch())
        assertEquals(listOf(first, second, second), calls)
    }

    @Test fun failedTransactionCannotAcknowledgeInSamePass() {
        assertFalse(runBatch { Result.RETRY })
        assertTrue(runBatch())
        assertEquals(2, calls.size)
    }

    @Test fun unknownAndUnavailableDoNotTriggerBlindWrites() {
        available = false
        assertFalse(runBatch())
        available = true
        views[first] = View.UNKNOWN
        views[second] = View.MATCH
        assertFalse(runBatch())
        assertTrue(calls.isEmpty())
        views[first] = View.MISMATCH
        assertTrue(runBatch())
        assertEquals(listOf(first), calls)
    }

    @Test fun supersededCannotWriteNextProcessOrAcknowledge() {
        assertFalse(runBatch { current = false; Result.APPLIED })
        assertEquals(listOf(first), calls)
    }

    @Test fun permanentFailureIsBoundToInstance() {
        assertFalse(runBatch { Result.REJECTED })
        views[first] = View.MISMATCH
        assertFalse(runBatch())
        views.clear()
        val reused = first.copy(start = 22)
        views[reused] = View.MISMATCH
        assertTrue(runBatch())
        assertEquals(listOf(first, second, reused), calls)
    }

    @Test fun replacedProcessIsEnumeratedBeforeAck() {
        val replacement = first.copy(start = 99)
        assertFalse(runBatch {
            if (it == second) {
                views.remove(first)
                views[replacement] = View.MISMATCH
            }
            Result.APPLIED
        })
        assertTrue(runBatch())
        assertEquals(listOf(first, second, replacement), calls)
    }

    @Test fun missingIdentityDoesNotStarveVerifiedPeersOrPermitAck() {
        var incomplete = true
        fun attempt() = batch.reconcile({ true }, { mapOf(first to first) }, { views.getValue(it) },
            incomplete = { incomplete }) {
            calls += it
            views[it] = View.MATCH
            Result.APPLIED
        }
        assertFalse(attempt())
        incomplete = false
        assertTrue(attempt())
        assertEquals(listOf(first), calls)
    }

    @Test fun retriesUseCompletionTimeAndStopAtFour() {
        val retry = MountRetryWindow()
        var time = 100L
        for (delay in listOf(2000L, 5000L, 15000L)) {
            assertTrue(retry.due(time))
            retry.begin()
            time += 9000
            assertFalse(retry.due(time))
            retry.failed(time)
            time += delay
            assertFalse(retry.due(time - 1))
        }
        assertTrue(retry.due(time))
        retry.begin()
        retry.failed(time)
        assertFalse(retry.due(Long.MAX_VALUE))
        assertEquals(4, retry.attempts)
    }
}
