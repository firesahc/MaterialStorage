package me.gm.cleaner.client.ui

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.gm.cleaner.R
import me.gm.cleaner.client.OrchestratedRuntimeStatus
import me.gm.cleaner.client.ServerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusSnapshotTest {
    @Test fun retriesAreBoundedAndStopAtFirstSuccess() = runBlocking {
        for (successAt in 1..4) {
            val waits = mutableListOf<Long>()
            var calls = 0
            val result = readStatusWithRetry({ true }, { waits.add(it) }) {
                if (++calls == successAt) "ok" else null
            }
            assertEquals(successAt.coerceAtMost(3), calls)
            assertEquals(listOf(300L, 600L).take(calls - 1), waits)
            assertEquals(if (successAt <= 3) "ok" else null, result)
        }
    }

    @Test fun replacementDuringSampleOrBackoffDiscardsOldResult() = runBlocking {
        var current = true
        assertNull(readStatusWithRetry({ current }) {
            current = false
            "old"
        })
        current = true
        var calls = 0
        assertNull(readStatusWithRetry<String>({ current }, { current = false }) {
            calls++
            null
        })
        assertEquals(1, calls)
    }

    @Test fun failedSnapshotCanBeRefreshedAndIsClearedOnReconnect() = runBlocking {
        var owner = Any()
        var response: OrchestratedRuntimeStatus? = null
        val controller = StatusCardController(
            strings = StatusStrings { id, _ -> id.toString() },
            getOrchestratedStatus = { response },
            isRoot = { true },
            configuredCount = { 0 },
            isManuallyStopped = { false },
            connectionToken = { owner },
        )
        coroutineScope { controller.refresh(this, ServerState.RUNNING, true) }
        val failed = controller.buildViewState(ServerState.RUNNING, true)
        assertEquals(R.string.service_snapshot_failed.toString(), failed.title)
        assertTrue(failed.toggleEnabled)
        assertFalse(failed.detailsAvailable)
        assertTrue(failed.rows.isEmpty())

        response = OrchestratedRuntimeStatus(health = "HEALTHY")
        coroutineScope { controller.refresh(this, ServerState.RUNNING, true) }
        assertSame(response, controller.orchestratedStatus)
        owner = Any()
        controller.render(ServerState.RUNNING, true)
        assertNull(controller.orchestratedStatus)
    }
}
