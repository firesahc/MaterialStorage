package me.gm.cleaner.core.storage.redirect.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeBehaviorPolicyTest {
    @Test fun independentRecordingAndPromptDecisions() {
        for (bits in 0..15) {
            val recording = bits and 1 != 0
            val prompt = bits and 2 != 0
            val shared = bits and 4 != 0
            val external = bits and 8 != 0
            val policy = RuntimeBehaviorPolicy(
                recordingExcludedPackages = if (recording) emptySet() else setOf("p"),
                suppressedPromptPackages = if (prompt) emptySet() else setOf("p"),
                recordSharedStorage = shared,
                recordExternalAppSpecificStorage = external,
            )
            assertEquals(shared && recording, policy.shouldRecordShared("p"))
            assertEquals(external && recording, policy.shouldRecordExternal("p"))
            assertEquals(prompt, policy.shouldShowPrompt("p"))
            assertEquals(shared, policy.shouldRecordShared("another"))
            assertFalse(policy.copy(behaviorTrusted = false).shouldRecordShared("another"))
        }
    }


    @Test
    fun `外部记录需总开关开且包不在名单内`() {
        val policy = RuntimeBehaviorPolicy(
            recordingExcludedPackages = setOf("blocked"),
            recordExternalAppSpecificStorage = true,
        )
        assertTrue(policy.shouldRecordExternal("allowed"))
        assertFalse(policy.shouldRecordExternal("blocked"))
    }

    @Test
    fun `总开关关闭时一律不记录`() {
        val policy = RuntimeBehaviorPolicy(
            recordingExcludedPackages = emptySet(),
            recordExternalAppSpecificStorage = false,
        )
        assertFalse(policy.shouldRecordExternal("any"))
    }

    @Test
    fun `快照行为字段直达无需投影桥`() {
        val snapshot = RedirectPolicySnapshot(
            behavior = RuntimeBehaviorPolicy(
                recordingExcludedPackages = setOf("blocked"),
                recordSharedStorage = true,
                recordExternalAppSpecificStorage = true,
                aggressivelyPromptForReadingMediaFiles = true,
                upsertRecords = false,
            ),
        )
        assertEquals(setOf("blocked"), snapshot.behavior.recordingExcludedPackages)
        assertTrue(snapshot.behavior.recordSharedStorage)
        assertTrue(snapshot.behavior.recordExternalAppSpecificStorage)
        assertTrue(snapshot.behavior.aggressivelyPromptForReadingMediaFiles)
        assertFalse(snapshot.behavior.upsertRecords)
        assertTrue(snapshot.behavior.shouldRecordExternal("allowed"))
        assertFalse(snapshot.behavior.shouldRecordExternal("blocked"))
    }
}
