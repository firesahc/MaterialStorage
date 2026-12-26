package me.gm.cleaner.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EarlyBootTest {
    @Test fun onlyFreshBootCanBeClaimed() {
        assertTrue(canClaimEarlyBoot("current", BootTargetState.NONE))
        assertFalse(canClaimEarlyBoot("unknown", BootTargetState.NONE))
        assertFalse(canClaimEarlyBoot("", BootTargetState.NONE))
    }

    @Test fun repeatedSignalsCannotOverrideAnExistingDecision() {
        assertFalse(canClaimEarlyBoot("current", BootTargetState.RUNNING))
        assertFalse(canClaimEarlyBoot("current", BootTargetState.STOPPED))
    }
}
