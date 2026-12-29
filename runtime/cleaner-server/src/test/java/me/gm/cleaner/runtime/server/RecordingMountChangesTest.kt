package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import org.junit.Assert.*
import org.junit.Test

class RecordingMountChangesTest {
    private fun RecordingMountChanges.install(behavior: RuntimeBehaviorPolicy) =
        install(RedirectPolicySnapshot(behavior = behavior))

    private val off = RuntimeBehaviorPolicy()
    private val on = off.copy(recordExternalAppSpecificStorage = true)
    private val changes = RecordingMountChanges().apply { install(off) }

    @Test fun switchIncludesOrdinaryAppsInBothDirections() {
        changes.install(on)
        val opening = changes.pending()!!
        assertTrue(opening.affects(arrayOf("ordinary"), 0))
        changes.acknowledge(opening)
        changes.install(off)
        assertTrue(changes.pending()!!.affects(arrayOf("ordinary"), 0))
    }

    @Test fun exclusionUsesWholeProcessAndIgnoresUnrelatedSettings() {
        changes.install(on)
        changes.acknowledge(changes.pending()!!)
        changes.install(on.copy(recordSharedStorage = true))
        assertNull(changes.pending())
        changes.install(on.copy(recordingExcludedPackages = setOf("a")))
        val delta = changes.pending()!!
        assertTrue(delta.affects(arrayOf("a"), 0))
        assertFalse(delta.affects(arrayOf("a", "b"), 0))
        assertFalse(delta.affects(arrayOf("b"), 0))
    }

    @Test fun staleAcknowledgementCannotClearNewerChange() {
        changes.install(on)
        val first = changes.pending()!!
        changes.install(on.copy(recordingExcludedPackages = setOf("a")))
        changes.acknowledge(first)
        assertTrue(changes.pending()!!.affects(arrayOf("b"), 0))
        assertTrue(changes.pending()!!.affects(arrayOf("a"), 0))
    }

    @Test fun disabledListsAndTrustTransitions() {
        changes.install(off.copy(recordingExcludedPackages = setOf("a")))
        changes.install(on.copy(behaviorTrusted = false))
        assertNull(changes.pending())
        changes.install(on)
        assertTrue(changes.pending()!!.affects(arrayOf("a"), 0))
    }

    @Test fun balancedChangesOnlyAffectUsersWithNewOrRemovedRules() {
        val balanced = on.copy(externalRecordingMode = "balanced")
        changes.install(balanced)
        changes.acknowledge(changes.pending()!!)
        val clone = balanced.copy(redirectUsers = mapOf("a" to setOf(999)))
        changes.install(clone)
        val delta = changes.pending()!!
        assertFalse(delta.affects(arrayOf("a"), 0))
        assertTrue(delta.affects(arrayOf("a", "b"), 999))
        changes.acknowledge(delta)
        changes.install(balanced)
        assertTrue(changes.pending()!!.affects(arrayOf("a"), 999))
    }

    @Test fun customUsesSelectedPackagesAndIgnoresRuleOnlyChanges() {
        val custom = on.copy(externalRecordingMode = "custom", externalRecordingPackages = setOf("a"))
        changes.install(custom)
        val delta = changes.pending()!!
        assertTrue(delta.needsRecording(arrayOf("b", "a"), 999))
        assertFalse(delta.needsRecording(arrayOf("b"), 0))
        changes.acknowledge(delta)
        changes.install(custom.copy(redirectUsers = mapOf("b" to setOf(0))))
        assertNull(changes.pending())
        changes.install(custom.copy(externalRecordingPackages = setOf("b")))
        assertTrue(changes.pending()!!.affects(arrayOf("a"), 0))
        assertFalse(changes.pending()!!.affects(arrayOf("a", "b"), 0))
    }

    @Test fun newlyMountedUsersAreRecheckedEvenWhenSettingsStayTheSame() {
        changes.recheckUser(999)
        val initial = changes.pending()!!
        assertTrue(initial.affects(arrayOf("app"), 999))
        assertFalse(initial.affects(arrayOf("app"), 0))
        changes.recheckUser(0)
        changes.acknowledge(initial)
        assertTrue(changes.pending()!!.affects(arrayOf("app"), 999))
        assertTrue(changes.pending()!!.affects(arrayOf("app"), 0))
    }

    @Test fun rapidReversalCannotBeAcknowledgedByOlderWork() {
        changes.install(on)
        val opening = changes.pending()!!
        changes.install(off)
        changes.acknowledge(opening)
        val reversal = changes.pending()!!
        assertTrue(reversal.affects(arrayOf("p"), 0))
        assertFalse(reversal.needsRecording(arrayOf("p"), 0))
    }
}
