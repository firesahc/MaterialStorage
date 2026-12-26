package me.gm.cleaner.runtime.server.process

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RedirectRule
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import me.gm.cleaner.core.storage.redirect.domain.RuntimeStoragePolicy
import me.gm.cleaner.runtime.server.vfs.mount.ProcessExitChecks
import org.junit.Assert.*
import org.junit.Test

class RecoveredStartTest {
    private val pkg = "com.android.nfc"
    private val key = ProcessKey(14804, 99901027, 876)
    private val users = mutableSetOf(0, 999)
    private val request = RecoveredStart(key, pkg, pkg, users)

    @Test fun resolvesOnlySupportedPrincipalForms() {
        assertEquals(99901027, RecoveryPrincipal.uid("u999s1027"))
        assertEquals(99901027, RecoveryPrincipal.uid("u999_s1027"))
        assertEquals(99910273, RecoveryPrincipal.uid("u999a273"))
        assertEquals(10000, RecoveryPrincipal.uid("u0a0"))
        for (value in listOf("u000a1", "u1s0", "u999s10000", "u999a10000", "u1i19",
            "u1_a-17", "u1__a1", "u21475a0", "u999999999s12", "u1a10 ", "-1", "1027")) {
            assertNull(value, RecoveryPrincipal.uid(value))
        }
    }

    @Test fun anchorsBeforeQueueAndRejectsRecycledPid() {
        val captured = ProcessKey.anchor(key.pid, key.uid, longArrayOf(0, key.start))
        assertEquals(key, captured)
        val reused = ProcessSample.classify(key.pid, key.uid, longArrayOf(key.uid.toLong(), key.start + 1))
        assertTrue(reused.invalidates(key))
        for (raw in listOf(longArrayOf(-1, 13), longArrayOf(-2, 2), longArrayOf(1027, 876),
            longArrayOf(99901027, 0), longArrayOf())) {
            assertNull(ProcessKey.anchor(key.pid, key.uid, raw))
        }
    }

    @Test fun requiresProcessNameFullUidAndUnambiguousOwnership() {
        val single = listOf(pkg)
        assertTrue(request.matches(key.uid, pkg, single, single))
        assertFalse(request.matches(1027, pkg, single, single))
        assertFalse(request.matches(key.uid, "$pkg:other", single, single))
        for (members in listOf(emptyList(), listOf("other"), listOf(pkg, "other"))) {
            assertFalse(request.matches(key.uid, pkg, members, single))
            assertFalse(request.matches(key.uid, pkg, single, members))
        }
    }

    @Test fun activeOwnerCannotStandInForUnmountedClone() {
        assertTrue(request.userActive())
        users.remove(999)
        assertFalse(request.userActive())
    }

    @Test fun recordOnlyHonorsBpfAndDenylist() {
        val behavior = RuntimeBehaviorPolicy(recordSharedStorage = true, recordExternalAppSpecificStorage = true)
        val policy = RedirectPolicySnapshot(behavior = behavior)
        assertTrue(RecoveredStart.needed(pkg, 999, policy, false))
        assertFalse(RecoveredStart.needed(pkg, 999, policy, true))
        assertFalse(RecoveredStart.needed(pkg, 999, RedirectPolicySnapshot(), false))
        val denied = policy.copy(behavior = behavior.copy(deniedPackages = setOf(pkg)))
        assertFalse(RecoveredStart.needed(pkg, 999, denied, false))
    }

    @Test fun onlyCurrentUsersRedirectPlanQualifies() {
        val rules = listOf(RedirectRule("/storage/emulated/999/a", "/storage/emulated/999/b"))
        val policy = RedirectPolicySnapshot(storage = RuntimeStoragePolicy(
            redirectRules = mapOf(pkg to mapOf(999 to rules))))
        assertTrue(RecoveredStart.needed(pkg, 999, policy, true))
        assertFalse(RecoveredStart.needed(pkg, 0, policy, false))
    }

    @Test fun exitOnlyRequestsRevalidationOfMatchingRecords() {
        assertTrue(ProcessExitChecks.matches(key, key.pid, key.uid))
        assertFalse(ProcessExitChecks.matches(key, key.pid, 1027))
        assertFalse(ProcessExitChecks.matches(key, key.pid + 1, key.uid))
        assertFalse(ProcessSample.Live(key).invalidates(key))
        assertFalse(ProcessSample.Unavailable.invalidates(key))
        assertTrue(ProcessSample.Excluded.invalidates(key))
    }
}
