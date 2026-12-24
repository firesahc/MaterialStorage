package me.gm.cleaner.runtime.server.recording

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class FileSystemObserverTest {
    @Test
    fun recordFailureReachesConsumerForDirectAndCanonicalPaths() {
        val canonical = File(".").canonicalPath
        for (input in listOf(canonical, ".")) {
            val failure = IllegalStateException("record failed")
            val result = runCatching {
                dispatchSharedEvent(input, { it == canonical }) {
                    assertEquals(canonical, it)
                    throw failure
                }
            }
            assertSame(failure, result.exceptionOrNull())
        }
    }

    @Test
    fun nonSharedPathIsSkippedAndCanonicalPathRecordedOnlyOnce() {
        val canonical = File(".").canonicalPath
        val recorded = mutableListOf<String>()
        dispatchSharedEvent(".", { false }) { recorded.add(it) }
        dispatchSharedEvent(".", { it == canonical }) { recorded.add(it) }
        assertEquals(listOf(canonical), recorded)
    }
}
