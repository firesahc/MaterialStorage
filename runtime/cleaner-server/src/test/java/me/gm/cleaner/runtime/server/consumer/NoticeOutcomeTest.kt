package me.gm.cleaner.runtime.server.consumer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeOutcomeTest {
    @Test
    fun onlyNewActivityStartIsAccepted() {
        assertEquals(NoticeOutcome.ACCEPTED, NoticeOutcome.fromStartResult(0))
        assertEquals(NoticeOutcome.PACKAGE_GONE, NoticeOutcome.fromStartResult(null))
        for (code in listOf(-92, -1, 1, 2, 3, 100, 102)) {
            val result = runCatching { NoticeOutcome.fromStartResult(code) }
            assertTrue("code=$code", result.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test
    fun acceptedAndSkippedRequireArchiveBeforeCursor() {
        for (outcome in NoticeOutcome.values()) {
            val order = mutableListOf<String>()
            assertTrue(outcome.commit(
                archive = {
                    assertEquals(outcome, it)
                    order.add("archive")
                },
                advance = { order.add("cursor") },
            ))
            assertEquals(listOf("archive", "cursor"), order)
        }
    }

    @Test
    fun failedArchiveCannotAdvanceAndFailedCursorIsNotSuccess() {
        for (outcome in NoticeOutcome.values()) {
            assertFalse(outcome.commit({ false }, { error("cursor must not change") }))
            assertFalse(outcome.commit({ true }, { false }))
        }
    }
}
