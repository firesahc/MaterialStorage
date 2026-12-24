package me.gm.cleaner.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LaunchFlightTest {
    @Test fun bootAndRecoveryShareOneResult() = runBlocking {
        val gate = LaunchFlight(this)
        var starts = 0
        var completions = 0
        val launch = { gate.joinOrStart({ starts++ }, {}, { completions++; true }) }
        val boot = launch()
        assertSame(boot, launch())
        assertTrue(boot.await())
        assertEquals(1, starts)
        assertEquals(1, completions)
        assertFalse(gate.launching)
    }

    @Test fun lateCompletionCannotOverwriteReplacement() = runBlocking {
        val gate = LaunchFlight(this)
        val old = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<Unit>()
        val a = gate.joinOrStart({}, { old.await() }, { error("stale completion") })
        gate.invalidate()
        val b = gate.joinOrStart({}, { fresh.await() }, { true })
        old.complete(Unit)
        assertFalse(a.await())
        assertTrue(gate.launching)
        fresh.complete(Unit)
        assertTrue(b.await())
    }
}
