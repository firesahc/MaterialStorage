package me.gm.cleaner.runtime.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageInstallIndexTest {
    private val index = PackageInstallIndex()
    private val primary = InstalledPackageKey.from("test.app", 10001, 0)!!
    private val clone = InstalledPackageKey.from("test.app", 99910001, 999)!!

    @Test fun multiUserInstallationAndRemovalAreIndependent() {
        assertFalse(index.add(clone, false))
        assertTrue(index.add(primary, false))
        index.remove(clone)
        assertFalse(index.add(primary, false))
        index.remove(primary)
        assertTrue(index.add(primary, false))
    }

    @Test fun replacementNeverTriggersTemplateEvenWithIncompleteInitialInventory() {
        assertFalse(index.add(primary, true))
        assertFalse(index.add(primary, false))
    }

    @Test fun requireMatchingUidAndUser() {
        assertNull(InstalledPackageKey.from("test.app", 99910001, 0))
        assertNull(InstalledPackageKey.from("test.app", 10001, 999))
        assertNull(InstalledPackageKey.from("test.app", -1, 0))
        assertNull(InstalledPackageKey.from(null, 10001, 0))
    }
}
