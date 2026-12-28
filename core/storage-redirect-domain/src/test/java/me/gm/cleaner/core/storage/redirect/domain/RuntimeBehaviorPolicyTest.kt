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
            assertEquals(external && recording, policy.shouldRecordExternal("p", 0))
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
        assertTrue(policy.shouldRecordExternal("allowed", 0))
        assertFalse(policy.shouldRecordExternal("blocked", 0))
    }

    @Test
    fun `总开关关闭时一律不记录`() {
        val policy = RuntimeBehaviorPolicy(
            recordingExcludedPackages = emptySet(),
            recordExternalAppSpecificStorage = false,
        )
        assertFalse(policy.shouldRecordExternal("any", 0))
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
        assertTrue(snapshot.behavior.shouldRecordExternal("allowed", 0))
        assertFalse(snapshot.behavior.shouldRecordExternal("blocked", 0))
    }

    @Test fun modeScopeUsesUserAndExclusionBeforeSelection() {
        val balanced = RuntimeBehaviorPolicy(recordSharedStorage = true,
            recordExternalAppSpecificStorage = true, externalRecordingMode = "balanced",
            redirectUsers = mapOf("p" to setOf(999)))
        assertFalse(balanced.shouldRecordExternal("p", 0))
        assertTrue(balanced.shouldRecordExternal("p", 999))
        assertTrue(balanced.shouldRecordShared("p"))
        val custom = balanced.copy(externalRecordingMode = "custom")
        assertFalse(custom.shouldRecordExternal("p", 999))
        val selected = custom.copy(externalRecordingPackages = setOf("p"))
        assertTrue(selected.shouldRecordExternal("p", 0))
        assertFalse(selected.shouldRecordExternal("p", -1))
        assertFalse(selected.copy(recordingExcludedPackages = setOf("p")).shouldRecordExternal("p", 0))
        assertFalse(selected.copy(behaviorTrusted = false).shouldRecordExternal("p", 0))
        assertFalse(selected.copy(externalRecordingMode = "invalid").shouldRecordExternal("p", 0))
    }
}
