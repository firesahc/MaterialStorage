package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.runtime.server.process.ProcessKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MountDirectoriesTest {
    private val main = ProcessKey(1, 10001, 1)
    private val push = ProcessKey(2, 10001, 2)
    private val old = "/storage/emulated/0/a/b"
    private val next = "/storage/emulated/0/c"

    @Test fun eitherOrderKeepsOtherProcessAndSharedParentUntilLastExit() {
        for ((first, second) in listOf(main to push, push to main)) {
            val dirs = MountDirectories()
            dirs.replace(first, "a", listOf(old))
            dirs.replace(second, "a", listOf(old))
            dirs.replace(first, "a", listOf(next))
            assertTrue(dirs.paths().containsAll(listOf(old, "/storage/emulated/0/a", next)))
            dirs.forget(second)
            assertEquals(setOf(next, "/storage/emulated/0"), dirs.paths())
            dirs.forget(first)
            assertTrue(dirs.paths().isEmpty())
            assertTrue(dirs.packages().isEmpty())
        }
    }

    @Test fun failedPreparationAndTargetOnlyObservationCannotReleaseOldSource() {
        val dirs = MountDirectories()
        dirs.protect(main, listOf(old))
        assertTrue(dirs.packages().isEmpty())
        dirs.observe(main, "a", listOf(old))
        dirs.observe(main, "alias", listOf(old))
        dirs.protect(main, listOf(next))
        dirs.observe(main, "a", listOf(next))
        assertEquals(setOf("a", "alias"), dirs.packages())
        assertTrue(dirs.paths().containsAll(listOf(old, next)))
        dirs.replace(main, "a", listOf(next))
        assertEquals(setOf(next, "/storage/emulated/0"), dirs.paths())
    }

    @Test fun preparationFailureDoesNotSpreadToOtherInstancesOrSurviveSuccessfulRetry() {
        val dirs = MountDirectories()
        dirs.replace(push, "a", listOf(old))
        dirs.replace(main, "a", listOf(old))
        dirs.protect(main, listOf(next))
        dirs.prepared(main, false)
        assertEquals(setOf(main), dirs.failures())
        dirs.prepared(main, true)
        assertTrue(dirs.failures().isEmpty())
        assertTrue(dirs.paths().containsAll(listOf(old, next)))
    }

    @Test fun usersAndPidGenerationsAreIndependent() {
        val dirs = MountDirectories()
        val clone = ProcessKey(3, 99910001, 3)
        val other = "/storage/emulated/999/c"
        dirs.replace(main, "a", listOf(old))
        dirs.replace(clone, "a", listOf(other))
        dirs.replace(main.copy(start = 4), "a", listOf(next))
        dirs.forget(main)
        assertTrue(dirs.paths().containsAll(listOf(next, other)))
        dirs.clear()
        assertTrue(dirs.paths().isEmpty())
        assertTrue(dirs.packages().isEmpty())
    }
}
