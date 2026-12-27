package me.gm.cleaner.client.ui

import me.gm.cleaner.client.PackageAssociations
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleDeletionTest {
    private val linked = PackageAssociations(
        uidPackages = listOf("app", "uid.peer"),
        processPackages = listOf("app", "process.peer"),
    )
    private val mount = RuleDeletion(true, linked.processPackages, "mount")
    private val readOnly = RuleDeletion(false, linked.uidPackages, "read")

    @Test fun mountDeletionOnlyUsesProcessScope() {
        assertTrue(mount.matches(linked.copy(uidPackages = listOf("app")), "mount"))
        assertFalse(mount.matches(linked.copy(processPackages = listOf("app")), "mount"))
        assertFalse(mount.matches(linked.copy(processPackages = linked.processPackages + "new"), "mount"))
    }

    @Test fun readOnlyDeletionOnlyUsesUidScope() {
        assertTrue(readOnly.matches(linked.copy(processPackages = listOf("app")), "read"))
        assertFalse(readOnly.matches(linked.copy(uidPackages = listOf("app")), "read"))
        assertFalse(readOnly.matches(linked.copy(uidPackages = linked.uidPackages + "new"), "read"))
    }

    @Test fun missingAssociationsOrStaleRulesInvalidateTheConfirmation() {
        for (request in listOf(mount, readOnly)) {
            assertFalse(request.matches(null, request.revision))
            assertFalse(request.matches(linked, "changed"))
            assertFalse(request.copy(names = emptyList()).matches(
                PackageAssociations(emptyList(), emptyList()), request.revision,
            ))
        }
    }
}
