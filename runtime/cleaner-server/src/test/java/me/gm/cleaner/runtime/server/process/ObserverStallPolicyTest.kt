package me.gm.cleaner.runtime.server.process

import me.gm.cleaner.runtime.server.process.ObserverStallPolicy.Action
import me.gm.cleaner.runtime.server.process.ObserverStallPolicy.Probe
import org.junit.Assert.assertEquals
import org.junit.Test

class ObserverStallPolicyTest {
    private val policy = ObserverStallPolicy()

    @Test
    fun onlyBlockedOperationsRequireProcessRecovery() {
        assertEquals(
            listOf(Action.CLOSE_BLOCKED, Action.PROCESSING_BLOCKED),
            Action.values().filter { it.requiresRecovery },
        )
    }

    @Test
    fun quietAndUnknownNeverEscalate() {
        assertEquals(Action.WAIT, policy.inspect(999_999))
        policy.opened(1)
        assertEquals(Action.WAIT, policy.inspect(300_000))
        repeat(10) {
            val now = 300_001L + it * 15_000L
            assertEquals(Action.PROBE, policy.inspect(now))
            assertEquals(Action.WAIT, policy.confirm(now, 1, Probe.QUIET))
            assertEquals(Action.WAIT, policy.confirm(now, 1, Probe.UNKNOWN))
        }
    }

    @Test
    fun twoConfirmedInputsReopenOnlyTheCurrentReader() {
        policy.opened(1)
        assertEquals(Action.WAIT, policy.confirm(300_001, 1, Probe.INPUT))
        assertEquals(Action.WAIT, policy.confirm(315_001, 1, Probe.UNKNOWN))
        assertEquals(Action.WAIT, policy.confirm(330_001, 1, Probe.INPUT))
        assertEquals(Action.REOPEN, policy.confirm(345_001, 1, Probe.INPUT))
        assertEquals(Action.WAIT, policy.inspect(375_000))
        assertEquals(Action.CLOSE_BLOCKED, policy.inspect(375_001))
        assertEquals(1000L, policy.onFailure(375_002))
        assertEquals(Action.WAIT, policy.inspect(375_003))
        policy.opened(376_002)
        assertEquals(Action.WAIT, policy.confirm(700_000, 1, Probe.INPUT))
        assertEquals(Action.WAIT, policy.confirm(700_001, 376_002, Probe.INPUT))
    }

    @Test
    fun progressInvalidatesProbeAndProcessingStallClearsOnReturn() {
        policy.opened(1)
        assertEquals(Action.WAIT, policy.confirm(300_001, 1, Probe.INPUT))
        policy.processing(300_002, true)
        assertEquals(Action.WAIT, policy.confirm(300_003, 1, Probe.INPUT))
        assertEquals(Action.WAIT, policy.inspect(480_001))
        assertEquals(Action.PROCESSING_BLOCKED, policy.inspect(480_002))
        policy.processing(480_003, false)
        assertEquals(Action.WAIT, policy.inspect(480_004))
        assertEquals(Action.WAIT, policy.confirm(700_000, 480_003, Probe.INPUT))
    }

    @Test
    fun retriesAreLimitedAcrossReopensAndExpire() {
        policy.opened(1)
        assertEquals(1000L, policy.onFailure(100))
        policy.opened(1100)
        assertEquals(2000L, policy.onFailure(1200))
        policy.opened(3200)
        assertEquals(4000L, policy.onFailure(3300))
        policy.opened(7300)
        assertEquals(-1L, policy.onFailure(8000))
        assertEquals(1000L, policy.onFailure(1_900_000))
    }
}
