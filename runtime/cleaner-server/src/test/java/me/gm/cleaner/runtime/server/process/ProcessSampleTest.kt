package me.gm.cleaner.runtime.server.process

import com.google.common.collect.HashMultimap
import me.gm.cleaner.runtime.server.vfs.mount.removeInstance
import org.junit.Assert.*
import org.junit.Test

class ProcessSampleTest {
    private val host = 10253
    private val key = ProcessKey(12131, host, 91)
    private fun sample(uid: Int, start: Long = key.start, expected: Int = host) =
        ProcessSample.classify(key.pid, expected, longArrayOf(uid.toLong(), start))

    @Test fun isolatedWebViewDoesNotJoinHostCensus() {
        val samples = listOf(10908, 11283, 11754, 12026, 12131).mapNotNull { pid ->
            val uid = if (pid == 12131) 99046 else host
            ProcessSample.classify(pid, host, longArrayOf(uid.toLong(), 99)).forQuery(null)
        }
        assertEquals(4, samples.size)
        assertTrue(samples.all { it is ProcessSample.Live })
        assertNull(sample(99046, expected = 99046).forQuery(null))
        assertNull(sample(199046, expected = 199046).forQuery(null))
    }

    @Test fun unreadableIdentityIsUnknownAndNeverAuthorizesCleanup() {
        for (result in listOf(sample(-1), sample(host, 0), ProcessSample.classify(7, host, longArrayOf()))) {
            assertSame(ProcessSample.Unavailable, result.forQuery(setOf(key)))
            assertFalse(result.invalidates(key))
            assertFalse(result.stillCurrent(result))
        }
    }

    @Test fun oldRecordNeverMatchesRecycledPidEvenForSameUid() {
        val original = sample(host)
        val replacement = sample(host, 92)
        assertTrue(original.stillCurrent(sample(host)))
        assertFalse(original.stillCurrent(replacement))
        assertTrue(replacement.invalidates(key))
        assertNull(replacement.forQuery(setOf(key)))
        assertEquals(replacement, replacement.forQuery(null))
        assertFalse(replacement.invalidates(key.copy(start = 92)))
    }

    @Test fun goneChangedOrWrongUserDoNotReceiveHostRules() {
        for (uid in listOf(-2, -3, 110253, 10254)) {
            assertTrue(sample(uid).invalidates(key))
            assertNull(sample(uid).forQuery(null))
        }
        assertEquals(ProcessSample.Live(key.copy(uid = 110253)), sample(110253, expected = 110253))
    }

    @Test fun refusalOnlyReleasesDirectoriesForLastInstance() {
        val records = HashMultimap.create<String, ProcessKey>()
        val replacement = key.copy(start = key.start + 1)
        val otherProcess = key.copy(pid = 10908)
        records.put("host", key)
        records.put("host", replacement)
        records.put("host", otherProcess)
        records.put("shared", key)
        assertEquals(listOf("shared"), records.removeInstance(key))
        assertEquals(setOf(replacement, otherProcess), records["host"])
        assertTrue(records.removeInstance(key).isEmpty())
        assertTrue(records.removeInstance(otherProcess).isEmpty())
        assertEquals(listOf("host"), records.removeInstance(replacement))
        assertTrue(records.isEmpty)
    }

    @Test fun startupAndFailureFlagsAreScopedToOneInstance() {
        val rejected = ProcessKey(20735, host, 11)
        val fresh = rejected.copy(start = 12)
        val live = ProcessSample.classify(20735, host, longArrayOf(host.toLong(), 12))
        assertNull(live.forQuery(setOf(rejected)))
        assertEquals(live, live.forQuery(setOf(fresh)))
        assertEquals(live, live.forQuery(null))
    }

    @Test fun invalidRequestsCannotRetryOrInvalidateLiveRecords() {
        for (bad in listOf(key.copy(pid = 0), key.copy(pid = -1), key.copy(uid = -1))) {
            assertFalse(ProcessKey.accepts(bad.pid, bad.uid))
            assertFalse(bad.valid)
            val result = ProcessSample.classify(bad.pid, bad.uid, longArrayOf(host.toLong(), key.start))
            assertFalse(result.invalidates(key))
        }
        assertFalse(key.copy(start = 0).valid)
        assertFalse(key.copy(start = -1).valid)
    }

    @Test fun temporaryReadFailurePreservesValidMultiUserRequest() {
        for (uid in listOf(0, 1027, 10273, 99901027, 99910273)) {
            val expected = key.copy(uid = uid)
            assertTrue(expected.valid)
            val missing = sample(-1, expected = uid)
            assertSame(ProcessSample.Unavailable, missing)
            assertFalse(missing.invalidates(expected))
            assertEquals(ProcessSample.Live(expected), sample(uid, expected = uid))
        }
    }
}
