package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.config.ConfigSourceHealth
import me.gm.cleaner.core.config.ConfiguredPolicySnapshot
import me.gm.cleaner.core.config.VersionedReadOnlyPolicy
import me.gm.cleaner.core.config.VersionedRedirectPolicy
import me.gm.cleaner.core.storage.redirect.domain.StoragePolicyEnvelope
import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimePolicyProjectorTest {
    @Test fun behaviorRefreshKeepsExistingStorageAndGlobalFlags() {
        val before = me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot(
            redirectRevision = "r", readOnlyRevision = "ro",
            behavior = me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy(
                recordSharedStorage = true, recordExternalAppSpecificStorage = true,
            ),
        )
        val config = me.gm.cleaner.core.config.BehaviorConfig(
            recordingExcludedPackages = setOf("a"), suppressedPromptPackages = setOf("b"),
        )
        val next = RuntimePolicyProjector.projectBehavior(before, config)
        org.junit.Assert.assertSame(before.storage, next.storage)
        assertEquals("r", next.redirectRevision)
        assertEquals("ro", next.readOnlyRevision)
        assertEquals(false, next.behavior.shouldRecordShared("a"))
        assertEquals(true, next.behavior.shouldRecordExternal("b", 0))
        assertEquals(false, next.behavior.shouldShowPrompt("b"))
        org.junit.Assert.assertSame(next, RuntimePolicyProjector.projectBehavior(
            next, config.copy(hiddenRecordPackages = setOf("x")),
        ))
    }


    @Test
    fun `投影携带两个独立配置 revision`() {
        val snapshot = RuntimePolicyProjector.project(
            ConfiguredPolicySnapshot(
                redirect = VersionedRedirectPolicy(
                    revision = "redirect-revision",
                    envelope = StoragePolicyEnvelope(),
                    health = ConfigSourceHealth.VALID,
                ),
                readOnly = VersionedReadOnlyPolicy(
                    revision = "read-only-revision",
                    envelope = StoragePolicyEnvelope(),
                    health = ConfigSourceHealth.VALID,
                ),
            ),
            userIds = emptyList(),
        )

        assertEquals("redirect-revision", snapshot.redirectRevision)
        assertEquals("read-only-revision", snapshot.readOnlyRevision)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `损坏配置不能生成运行时投影`() {
        RuntimePolicyProjector.project(
            ConfiguredPolicySnapshot(
                redirect = VersionedRedirectPolicy(
                    revision = "redirect-revision",
                    envelope = StoragePolicyEnvelope(),
                    health = ConfigSourceHealth.CORRUPT,
                    diagnostics = listOf("invalid json"),
                ),
                readOnly = VersionedReadOnlyPolicy(
                    revision = "read-only-revision",
                    envelope = StoragePolicyEnvelope(),
                    health = ConfigSourceHealth.VALID,
                ),
            ),
            userIds = emptyList(),
        )
    }

    @Test fun behaviorOnlyRefreshSwitchesModeAndPreservesRuleIndex() {
        val initial = me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot(
            behavior = me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy(
                recordSharedStorage = true, recordExternalAppSpecificStorage = true,
                redirectUsers = mapOf("a" to setOf(999))))
        val config = me.gm.cleaner.core.config.BehaviorConfig(externalRecordingMode = "balanced")
        val balanced = RuntimePolicyProjector.projectBehavior(initial, config)
        assertEquals(true, balanced.behavior.shouldRecordExternal("a", 999))
        assertEquals(false, balanced.behavior.shouldRecordExternal("a", 0))
        val custom = RuntimePolicyProjector.projectBehavior(balanced, config.copy(
            externalRecordingMode = "custom", externalRecordingPackages = setOf("b")))
        assertEquals(false, custom.behavior.shouldRecordExternal("a", 999))
        assertEquals(true, custom.behavior.shouldRecordExternal("b", 0))
    }
}
