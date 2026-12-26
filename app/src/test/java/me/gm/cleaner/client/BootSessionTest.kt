package me.gm.cleaner.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BootSessionTest {
    private val stopped = BootDecision("a", BootTargetState.STOPPED, BootTargetSource.MANUAL)

    @Test fun readFailureDoesNotEraseStopAndOnlyNewBootClearsIt() {
        var id: String? = null
        val session = BootSession { id }
        var disk = stopped
        for (value in listOf(null, "", "unknown", "a")) {
            id = value
            disk = session.reconcile(disk)
            assertEquals(stopped, disk)
            assertEquals(stopped, session.effective(disk))
        }
        assertEquals(BootDecision("b"), BootSession { "b" }.reconcile(disk))
    }

    @Test fun unreadableBootDoesNotReuseAnOldRunningTargetOrAnOldEmptyBoot() {
        var id: String? = null
        val session = BootSession { id }
        val running = BootDecision("a", BootTargetState.RUNNING, BootTargetSource.BOOT)
        assertEquals(running, session.reconcile(running))
        assertEquals(BootDecision(), session.effective(running))
        assertNull(session.effective(session.reconcile(BootDecision("a"))).bootId)
        id = "a"
        assertEquals(running, session.effective(session.reconcile(running)))
    }

    @Test fun explicitStopWhenUnreadableSurvivesProcessRestartAndRecovery() {
        val session = BootSession { null }
        val stop = session.explicit(BootTargetState.STOPPED, BootTargetSource.MANUAL)
        assertNull(stop.bootId)
        assertEquals(stopped, BootSession { "a" }.reconcile(stop))
        assertEquals(stopped, BootSession { "a" }.reconcile(stop.copy(bootId = "unknown")))
    }

    @Test fun verifiedIdRemainsValidForLifetimeOfProcess() {
        var reads = 0
        val session = BootSession { if (++reads == 1) "a" else null }
        assertEquals(stopped, session.reconcile(stopped))
        assertEquals(stopped, session.explicit(BootTargetState.STOPPED, BootTargetSource.MANUAL))
        assertEquals(1, reads)
    }
}
