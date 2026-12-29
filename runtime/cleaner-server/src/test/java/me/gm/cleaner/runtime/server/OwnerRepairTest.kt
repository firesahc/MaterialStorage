package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RedirectRule
import me.gm.cleaner.core.storage.redirect.domain.RuntimeStoragePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OwnerRepairTest {
    private val pkg = "org.example"
    private val path = "/storage/emulated/999"
    private val rule = RedirectRule("$path/Pictures", "$path/DCIM")
    private fun policy(vararg rules: RedirectRule) = RedirectPolicySnapshot(storage =
        RuntimeStoragePolicy(redirectRules = mapOf(pkg to mapOf(999 to rules.toList()))))

    @Test fun onlyTheInstalledUsersOwnDirectoryIsEligible() {
        val snapshot = policy(rule, rule)
        assertEquals("$path/Android/data/$pkg", ownerRepairPath(pkg, 999, pkg, 99910042, snapshot))
        assertNull(ownerRepairPath(pkg, 0, pkg, 10042, snapshot))
        assertNull(ownerRepairPath(pkg, 999, pkg, 10042, snapshot))
        assertNull(ownerRepairPath(pkg, 999, "other", 99910042, snapshot))
        assertNull(ownerRepairPath(pkg, 999, null, 99910042, snapshot))
        assertNull(ownerRepairPath(pkg, 999, pkg, -1, snapshot))
    }

    @Test fun withdrawnInvalidAndCrossUserPlansAreSkipped() {
        for (snapshot in listOf(RedirectPolicySnapshot(), policy(),
            policy(rule.copy(source = "relative")),
            policy(rule.copy(target = "/storage/emulated/0/DCIM")),
            policy(rule.copy(source = "/storage/emulated/10/Pictures")))) {
            assertNull(ownerRepairPath(pkg, 999, pkg, 99910042, snapshot))
        }
    }
}
