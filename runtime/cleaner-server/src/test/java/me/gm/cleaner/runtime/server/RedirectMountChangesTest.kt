package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RedirectRule
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import me.gm.cleaner.core.storage.redirect.domain.RuntimeStoragePolicy
import org.junit.Assert.*
import org.junit.Test

class RedirectMountChangesTest {
    private val app = arrayOf("a")
    private val changes = RecordingMountChanges()
    private val full = RuntimeBehaviorPolicy(recordExternalAppSpecificStorage = true)
    private val x = RedirectRule("/storage/emulated/0/A", "/storage/emulated/0/X")
    private val y = x.copy(target = "/storage/emulated/0/Y")
    private val z = x.copy(target = "/storage/emulated/0/Z")

    private fun policy(
        vararg rules: RedirectRule,
        behavior: RuntimeBehaviorPolicy = full,
    ): RedirectPolicySnapshot {
        val redirects = if (rules.isEmpty()) emptyMap() else mapOf("a" to mapOf(0 to rules.toList()))
        return RedirectPolicySnapshot(storage = RuntimeStoragePolicy(redirects), behavior = behavior)
    }

    private fun baseline(policy: RedirectPolicySnapshot) {
        changes.install(policy)
        changes.pending()?.let(changes::acknowledge)
    }

    @Test fun sameEligibilityNeverMasksSourceReplacement() {
        for (behavior in listOf(
            full,
            full.copy(externalRecordingMode = "custom", externalRecordingPackages = setOf("a")),
            full.copy(externalRecordingMode = "balanced", redirectUsers = mapOf("a" to setOf(0))),
            full.copy(recordExternalAppSpecificStorage = false),
            full.copy(recordingExcludedPackages = setOf("a")),
        )) {
            baseline(policy(x, behavior = behavior))
            val next = policy(x.copy(source = "/storage/emulated/0/B"), behavior = behavior)
            changes.install(next)
            val task = changes.pending()!!
            assertTrue(task.redirects(app, 0))
            assertFalse(task.affects(app, 0))
            assertEquals(setOf(x.target), task.previousTargets(app, 0))
            assertSame(next, task.policy)
        }
    }

    @Test fun lastRuleRemovalSurvivesReplaysAndLateCompletion() {
        baseline(policy(x))
        changes.install(policy(y))
        val first = changes.pending()!!
        changes.install(policy(z))
        val second = changes.pending()!!
        assertEquals(setOf(x.target, y.target), second.previousTargets(app, 0))
        assertEquals(listOf(z), second.policy.storage.redirectRules.getValue("a")[0])
        changes.install(policy())
        val removal = changes.pending()!!
        changes.acknowledge(first)
        changes.acknowledge(second)
        changes.install(policy().copy(generation = 123, readOnlyRevision = "next"))
        assertSame(removal, changes.pending())
        assertTrue(removal.policy.storage.redirectRules.isEmpty())
        assertTrue(removal.redirects(app, 0))
        assertEquals(setOf(x.target, y.target, z.target), removal.previousTargets(app, 0))
        changes.acknowledge(removal)
        changes.install(policy().copy(generation = 124))
        assertNull(changes.pending())
    }

    @Test fun additionAndRemovalBeforeCompletionStillRequiresWithdrawal() {
        val excluded = full.copy(recordingExcludedPackages = setOf("a"))
        baseline(policy(behavior = excluded))
        changes.install(policy(x, behavior = excluded))
        val addition = changes.pending()!!
        assertTrue(addition.redirects(app, 0))
        assertEquals(emptySet<String>(), addition.previousTargets(app, 0))
        changes.install(policy(behavior = excluded))
        changes.acknowledge(addition)
        val task = changes.pending()!!
        assertTrue(task.redirects(app, 0))
        assertFalse(task.needsRecording(app, 0))
        assertEquals(setOf(x.target), task.previousTargets(app, 0))
    }

    @Test fun scopeIncludesOnlyChangedUsersEvenAcrossSharedPackages() {
        val clone = RedirectRule("/storage/emulated/999/A", "/storage/emulated/999/X")
        val rules = mapOf("a" to mapOf(0 to listOf(x), 999 to listOf(clone)),
            "b" to mapOf(0 to listOf(y)))
        baseline(RedirectPolicySnapshot(storage = RuntimeStoragePolicy(rules)))
        val reduced = mapOf("a" to mapOf(0 to listOf(x)))
        changes.install(RedirectPolicySnapshot(storage = RuntimeStoragePolicy(reduced)))
        val task = changes.pending()!!
        assertEquals(setOf("a", "b"), task.redirectPackages)
        assertFalse(task.redirects(app, 0))
        assertTrue(task.redirects(app, 999))
        assertTrue(task.redirects(arrayOf("b", "a"), 0))
        assertEquals(setOf(y.target), task.previousTargets(arrayOf("a", "b"), 0))
        assertEquals(setOf(clone.target), task.previousTargets(arrayOf("b", "a"), 999))
        assertFalse(task.affects(arrayOf("other"), 0))
    }

    @Test fun reorderedRulesAndDuplicatesInvalidateOlderWork() {
        baseline(policy(x, y))
        changes.install(policy(y, x))
        val reorder = changes.pending()!!
        changes.install(policy(y, x, x))
        changes.acknowledge(reorder)
        val duplicate = changes.pending()!!
        assertEquals(listOf(y, x, x), duplicate.policy.storage.redirectRules.getValue("a")[0])
        changes.install(policy(y, x, x).copy(generation = 7))
        assertSame(duplicate, changes.pending())
    }

    @Test fun behaviorAndVolumeChangesPreserveOutstandingRedirects() {
        baseline(policy(x))
        changes.install(policy(y))
        val first = changes.pending()!!
        changes.recheckUser(999)
        changes.install(policy(y, behavior = full.copy(recordingExcludedPackages = setOf("a"))))
        changes.acknowledge(first)
        val task = changes.pending()!!
        assertTrue(task.affects(arrayOf("other"), 999))
        assertFalse(task.affects(arrayOf("other"), 0))
        assertTrue(task.affects(app, 0))
        assertFalse(task.needsRecording(app, 0))
        assertEquals(setOf(x.target), task.previousTargets(app, 0))
        changes.acknowledge(task)
        changes.recheckUser(0)
        val fresh = changes.pending()!!
        assertTrue(fresh.redirects(app, 0))
        assertTrue(fresh.previousTargets(app, 0).isEmpty())
        changes.stop()
        assertNull(changes.pending())
        changes.install(policy(x))
        changes.acknowledge(fresh)
        assertTrue(changes.pending()!!.redirects(app, 0))
    }
}
