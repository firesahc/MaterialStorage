package me.gm.cleaner.client.ui

import me.gm.cleaner.model.PackageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MountStateTest {
    private val mounted = PackageStatus.PID_FLAG_MOUNTED or PackageStatus.PID_FLAG_STARTUP_AWARE

    @Test fun unknownAndUnmanagedCannotAloneJustifyRemount() {
        val unmanaged = PackageStatus.PID_FLAG_UNMANAGED
        assertFalse(hasMountProblem(unmanaged))
        assertEquals(AppListModel.STATE_MOUNTED, aggregateMountState(intArrayOf(mounted, unmanaged)))
        assertEquals(AppListModel.STATE_UNKNOWN, aggregateMountState(intArrayOf(unmanaged)))
        for (unknown in listOf(0, PackageStatus.PID_FLAG_UNKNOWN, PackageStatus.PID_FLAG_STARTUP_AWARE)) {
            assertFalse(hasMountProblem(unknown))
            assertEquals(AppListModel.STATE_UNKNOWN, aggregateMountState(intArrayOf(mounted, unknown)))
        }
    }

    @Test fun verifiedFailuresRemainVisible() {
        for (problem in listOf(PackageStatus.PID_FLAG_NOT_MOUNTED, PackageStatus.PID_FLAG_DELETED,
            PackageStatus.PID_FLAG_PARTIALLY_MOUNTED, PackageStatus.PID_FLAG_OVERRIDE)) {
            assertTrue(hasMountProblem(problem))
            assertEquals(AppListModel.STATE_MOUNT_EXCEPTION, aggregateMountState(intArrayOf(mounted, problem)))
            assertEquals(AppListModel.STATE_UNMOUNTED, aggregateMountState(intArrayOf(problem)))
        }
        assertEquals(AppListModel.STATE_UNMOUNTED, aggregateMountState(intArrayOf()))
    }
}
