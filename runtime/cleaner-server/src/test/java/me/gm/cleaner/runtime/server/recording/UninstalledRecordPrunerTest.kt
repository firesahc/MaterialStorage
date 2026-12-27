package me.gm.cleaner.runtime.server.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class UninstalledRecordPrunerTest {
    @Test fun keepsInstalledPackagesAcrossUsersAndRechecksMissingEntries() {
        val calls = mutableListOf<Set<String>>()
        pruneUninstalledRecords(
            listOf("hidden", "work", "truncated", "gone"),
            { setOf(0, 10) },
            { if (it == 0) listOf("hidden") else listOf("work") },
            { name, user -> name == "truncated" && user == 10 },
        ) { calls.add(it) }
        assertEquals(listOf(setOf("gone")), calls)
    }

    @Test fun incompleteInventoryNeverDeletes() {
        fun rejected(
            users: () -> Set<Int> = { setOf(0, 10) },
            packages: (Int) -> List<String>? = { listOf("system") },
            installed: (String, Int) -> Boolean = { _, _ -> false },
        ) {
            try {
                pruneUninstalledRecords(listOf("gone"), users, packages, installed) {
                    fail("Unexpected deletion")
                }
                fail("Expected an inventory error")
            } catch (e: IllegalStateException) {
                assertEquals("Package inventory unavailable", e.message)
            }
        }
        rejected(users = { emptySet() })
        rejected(users = { error("user service unavailable") })
        rejected(packages = { if (it == 10) null else listOf("system") })
        rejected(packages = { emptyList() })
        rejected(packages = { if (it == 10) error("offline") else listOf("system") })
        rejected(installed = { _, _ -> throw NoSuchMethodError() })
        var first = true
        rejected(users = { if (first) setOf(0).also { first = false } else setOf(0, 10) })
    }
}
