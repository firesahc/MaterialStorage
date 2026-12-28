package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import org.junit.Assert.*
import org.junit.Test

class RecordingMountChangesTest {
    private val off = RuntimeBehaviorPolicy()
    private val on = off.copy(recordExternalAppSpecificStorage = true)
    private val changes = RecordingMountChanges().apply { install(off) }

    @Test fun switchIncludesOrdinaryAppsInBothDirections() {
        changes.install(on)
        val opening = changes.pending()!!
        assertTrue(opening.affects(arrayOf("ordinary")))
        changes.acknowledge(opening)
        changes.install(off)
        assertTrue(changes.pending()!!.affects(arrayOf("ordinary")))
    }

    @Test fun exclusionUsesWholeProcessAndIgnoresUnrelatedSettings() {
        changes.install(on)
        changes.acknowledge(changes.pending()!!)
        changes.install(on.copy(recordSharedStorage = true))
        assertNull(changes.pending())
        changes.install(on.copy(recordingExcludedPackages = setOf("a")))
        val delta = changes.pending()!!
        assertTrue(delta.affects(arrayOf("a")))
        assertFalse(delta.affects(arrayOf("a", "b")))
        assertFalse(delta.affects(arrayOf("b")))
    }

    @Test fun staleAcknowledgementCannotClearNewerChange() {
        changes.install(on)
        val first = changes.pending()!!
        changes.install(on.copy(recordingExcludedPackages = setOf("a")))
        changes.acknowledge(first)
        assertTrue(changes.pending()!!.affects(arrayOf("b")))
        assertTrue(changes.pending()!!.affects(arrayOf("a")))
    }

    @Test fun disabledListsAndTrustTransitions() {
        changes.install(off.copy(recordingExcludedPackages = setOf("a")))
        changes.install(on.copy(behaviorTrusted = false))
        assertNull(changes.pending())
        changes.install(on)
        assertTrue(changes.pending()!!.affects(arrayOf("a")))
    }
}
