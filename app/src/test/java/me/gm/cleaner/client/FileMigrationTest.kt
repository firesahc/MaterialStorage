package me.gm.cleaner.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.gm.cleaner.client.FileMigration.Entry
import me.gm.cleaner.core.common.MigrationResult
import org.junit.Assert.*
import org.junit.Test

class FileMigrationTest {
    private val a = Entry("/a", "/b", "/other")
    private val c = Entry("/c", "/d")

    @Test fun emptyAndOverlappingBatchesNeverExecute() = runBlocking {
        for (batch in listOf(emptyList(), listOf(a, Entry("/b/sub", "/e")),
            listOf(a, Entry("/other", "/x")), listOf(a, Entry("/x", "/B")),
            listOf(a, Entry("/a", "/new")), listOf(Entry("/dir", "/dir/child")),
            listOf(Entry("/dir/child", "/dir")), listOf(Entry("/a", "/a")))) {
            val report = FileMigration.execute(batch, { error("unexpected request") },
                { _, _ -> error("unexpected scan") })
            assertEquals(batch.size, report.conflicts)
            assertFalse(report.unknown || report.scanUnconfirmed)
        }
    }

    @Test fun duplicateEntryRunsOnceAndOnlyActualSourceIsScanned() = runBlocking {
        var calls = 0
        val report = FileMigration.execute(listOf(a, a), { calls++; MigrationResult.MOVED_ALTERNATE },
            { changed, targets ->
                assertEquals(setOf("/other", "/b"), changed)
                assertEquals(setOf("/b"), targets)
                true
            })
        assertEquals(1, calls)
        assertEquals(1, report.completed)
        assertFalse(report.scanUnconfirmed)
    }

    @Test fun confirmedFailureContinuesAndPartialCopyNeverScansSource() = runBlocking {
        val batch = listOf(a, c, Entry("/e", "/f"), Entry("/g", "/h"), Entry("/i", "/j", copy = true))
        val codes = listOf(MigrationResult.CONFLICT, MigrationResult.FAILED, MigrationResult.RETAINED,
            MigrationResult.PARTIAL, MigrationResult.COPIED).iterator()
        val report = FileMigration.execute(batch, { codes.next() }, { changed, targets ->
            assertEquals(setOf("/f", "/h", "/j"), changed)
            assertEquals(changed, targets)
            false
        })
        assertEquals(FileMigration.Report(1, 1, 1, 1, 1, false, true), report)
    }

    @Test fun unknownReplyStopsBatchWithoutLegacyRetry() = runBlocking {
        for (code in listOf(null, MigrationResult.UNKNOWN, 999, -1)) {
            var calls = 0
            val report = FileMigration.execute(listOf(a, c, Entry("/e", "/f")), {
                if (++calls == 1) MigrationResult.MOVED else if (code == -1) error("binder") else code
            }, { paths, _ -> assertEquals(setOf("/a", "/b"), paths); error("scanner") })
            assertEquals(2, calls)
            assertTrue(report.unknown && report.scanUnconfirmed)
            assertEquals(1, report.completed)
        }
    }

    @Test fun cancellationStopsRequests() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                FileMigration.execute(listOf(a, c), { calls++; throw CancellationException() },
                    { _, _ -> error("unexpected scan") })
            }
        }
        assertEquals(1, calls)
    }
}
