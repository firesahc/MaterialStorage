package me.gm.cleaner.runtime.server.vfs.mount

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingViewTest {
    private val base = listOf(
        "1 99 0:1 / / rw - rootfs rootfs rw",
        "2 1 0:341 / /storage/emulated rw master:4 - fuse /dev/fuse rw",
        "3 1 0:341 / /mnt/user/0/emulated rw - fuse /dev/fuse rw",
    )
    private val source = "4 3 254:46 /media/0/Android/data /mnt/user/0/emulated/0/Android/data rw - f2fs /dev/block/dm-46 rw"
    private val target = "5 2 254:46 /media/0/Android/data /storage/emulated/0/Android/data rw - f2fs /dev/block/dm-46 rw"
    private val overlay = "6 4 0:341 /0/Android/data /mnt/user/0/emulated/0/Android/data rw - fuse /dev/fuse rw"
    private fun view(vararg extra: String) = RecordingView.classify((base + extra).asSequence(), 0)

    @Test fun directAndCoveredSource() {
        assertEquals(RecordingView.DIRECT, view(source, target))
        assertEquals(RecordingView.FUSE, view(source, overlay))
        assertEquals(RecordingView.FUSE, view(overlay, source, target,
            overlay.replace("6 4", "7 5").replace("/mnt/user/0", "/storage")))
    }

    @Test fun systemFuseAndForeignOverlaysAreNotReversibleRecordingMounts() {
        assertEquals(RecordingView.SYSTEM_FUSE, view())
        assertEquals(RecordingView.UNKNOWN, view(overlay.replace("6 4", "6 3")))
        assertEquals(RecordingView.UNKNOWN, view(source.replace("/media/", "/other/"), overlay))
        assertEquals(RecordingView.UNKNOWN, view(source, overlay.replace("0:341", "0:99")))
    }

    @Test fun mismatchesRemainPending() {
        assertEquals(RecordingView.UNKNOWN, view(source))
        assertEquals(RecordingView.UNKNOWN, view(source, target.replace("254:46", "254:45")))
        assertEquals(RecordingView.UNKNOWN, view(source, overlay.replace("/0/Android/data /", "/999/Android/data /")))
        assertEquals(RecordingView.UNKNOWN, view("broken"))
        assertEquals(RecordingView.UNKNOWN, RecordingView.classify(emptySequence(), 0))
    }

    @Test fun unrelatedRootWithMatchingSuffixIsNotDirect() {
        assertEquals(RecordingView.UNKNOWN, view(
            source.replace("/media/", "/other/"), target.replace("/media/", "/other/")))
    }

    @Test fun confirmedRootRedirectStillChecksUnderlyingRecordingSource() {
        val root = "7 2 0:341 /0/app /storage/emulated/0 rw - fuse /dev/fuse rw"
        val lines = base + source + target + root
        assertEquals(RecordingView.UNKNOWN, RecordingView.classify(lines.asSequence(), 0))
        assertEquals(RecordingView.DIRECT, RecordingView.classify(lines.asSequence(), 0, true))
        assertEquals(RecordingView.FUSE, RecordingView.classify((lines + overlay).asSequence(), 0, true))
        assertEquals(RecordingView.UNKNOWN, RecordingView.classify(
            (lines + overlay.replace("0:341", "0:99")).asSequence(), 0, true))
    }

    @Test fun secondaryUser() {
        val lines = (base + source + target).map { it.replace("/0/", "/999/") }
        assertEquals(RecordingView.DIRECT, RecordingView.classify(lines.asSequence(), 999))
    }
}
