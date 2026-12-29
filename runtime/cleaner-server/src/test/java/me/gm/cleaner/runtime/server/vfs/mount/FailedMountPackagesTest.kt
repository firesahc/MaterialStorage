package me.gm.cleaner.runtime.server.vfs.mount

import org.junit.Assert.*
import org.junit.Test

class FailedMountPackagesTest {
    @Test fun stalePlansAreDiscardedAndDueScopeIsUserSpecific() {
        val failures = FailedMountPackages()
        failures.record("pkg" to 0, 20, 10)
        failures.record("pkg" to 999, 20, 11)
        failures.record("removed" to 0, 20, 11)
        assertTrue(failures.takeDue(21) { pkg, _ -> if (pkg == "removed") null else 11 }.isEmpty())
        assertEquals(listOf("pkg" to 999), failures.takeDue(9999999) { _, user -> if (user == 0) 10 else 11 })
        assertTrue(failures.takeDue(9999999) { _, _ -> 11 }.isEmpty())
    }
}
