package me.gm.cleaner.client.ui.storageredirect

import me.gm.cleaner.R
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.PolicyStoreResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorSaveResultTest {
    private val changed = PolicyStoreResult(true, true, "new")
    private val unchanged = PolicyStoreResult(true, false, "old")
    private val conflict = PolicyStoreResult(false, false, "old", PolicyStoreFailureKind.REVISION_CONFLICT)

    @Test fun mountFailureDoesNotClaimReadOnlyWasWritten() {
        assertEquals(
            listOf(R.string.editor_mount_result, R.string.storage_redirect_policy_conflict),
            ruleSaveMessages(conflict, null),
        )
    }

    @Test fun onlyActualMountChangesAreReportedAsPartialSuccess() {
        assertEquals(
            listOf(R.string.editor_partial_result, R.string.storage_redirect_policy_conflict),
            ruleSaveMessages(changed, conflict),
        )
        assertEquals(
            listOf(R.string.editor_read_only_result, R.string.storage_redirect_policy_conflict),
            ruleSaveMessages(unchanged, conflict),
        )
        assertTrue(ruleSaveMessages(changed, unchanged).isEmpty())
    }

    @Test fun failedReadBackLeavesSaveOutcomeUnknown() {
        val failed = conflict.copy(failureKind = PolicyStoreFailureKind.IO_FAILURE)
        assertEquals(
            listOf(R.string.editor_partial_result, R.string.editor_save_unknown),
            ruleSaveMessages(changed, failed),
        )
    }

    @Test fun absentServiceStopsRemainingFileActionsWithoutReplayingCompletedMoves() {
        val sent = mutableListOf<Int>()
        val result = executeFileActions(listOf(0, 2, 4)) {
            sent += it
            if (it == 2) null else true
        }
        assertEquals(FileActionResult.UNKNOWN, result)
        assertEquals(listOf(0, 2), sent)
    }

    @Test fun explicitFailureSurvivesLaterSuccess() {
        val sent = mutableListOf<Int>()
        val result = executeFileActions(listOf(1, 3)) {
            sent += it
            it != 1
        }
        assertEquals(FileActionResult.FAILED, result)
        assertEquals(listOf(1, 3), sent)
    }
}
