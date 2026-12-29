package me.gm.cleaner.client.ui.storageredirect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorySelectionTest {
    private val paths = listOf("/a" to "/b", "/c" to "/d", "/e" to "/f")

    @Test fun legacyCopiesAndMismatchedActionListsCannotBecomeMoves() {
        assertFalse(canRestoreMoves(paths.size, booleanArrayOf(true, false, true)))
        assertFalse(canRestoreMoves(paths.size, booleanArrayOf(true)))
        assertFalse(canRestoreMoves(paths.size, null))
        assertTrue(canRestoreMoves(paths.size, booleanArrayOf(true, true, true)))
    }

    @Test fun noSelectionDoesNotAuthorizeExecution() {
        val selection = DirectorySelection(paths)
        assertFalse(selection.checked.any { it })
        assertNull(selection.submit(run = true))
        selection.checked[0] = true
        selection.checked[0] = false
        assertNull(selection.submit(run = true))
    }

    @Test fun savingOnlyDiscardsEvenExplicitSelectionsAndRejectsDoubleClick() {
        val selection = DirectorySelection(paths)
        selection.checked[0] = true
        assertTrue(selection.submit(run = false)!!.isEmpty())
        assertNull(selection.submit(run = true))
    }

    @Test fun onlyConfirmedEntriesAreSentOnceInOrder() {
        val selection = DirectorySelection(paths)
        selection.checked[1] = true
        selection.checked[2] = true
        val submitted = selection.submit(run = true)!!
        assertEquals(paths.drop(1), submitted.map { it.from to it.to })
        assertTrue(submitted.all { !it.copy })
        assertNull(selection.submit(run = true))
        assertNull(selection.submit(run = false))
    }

    @Test fun recreationRetainsExplicitChecksOnlyWhenShapeMatches() {
        val saved = booleanArrayOf(false, true, false)
        val selection = DirectorySelection(paths, saved)
        saved.fill(true)
        assertEquals(listOf(false, true, false), selection.checked.toList())
        val stale = DirectorySelection(paths, booleanArrayOf(true))
        assertNull(stale.submit(run = true))
    }
}
