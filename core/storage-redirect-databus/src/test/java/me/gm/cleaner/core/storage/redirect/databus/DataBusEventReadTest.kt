package me.gm.cleaner.core.storage.redirect.databus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class DataBusEventReadTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun firstUnreadableEventBlocksLaterEntries() {
        val first = directory.newFile("01.json")
        val second = directory.newFile("02.json")
        val visited = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val prefix = DataBus.readEventPrefix(
            arrayOf(second, first), "",
            read = { visited.add(it.name); null },
            report = { file, error ->
                assertNull(error)
                failures.add(file.name)
            },
        )
        assertEquals(emptyList<DataBusProtocol.EventFile>(), prefix)
        assertEquals(listOf(first.name), visited)
        assertEquals(listOf(first.name), failures)
    }

    @Test
    fun readErrorStopsAtLastSuccessAndResumesInOrder() {
        val files = arrayOf(
            directory.newFile("03.json"), directory.newFile("01.json"),
            directory.newFile("02.json"), directory.newFile("00.json"),
            directory.newFolder("01-dir.json"), directory.newFile("01.tmp"),
        )
        val visited = mutableListOf<String>()
        val failure = IOException("read failed")
        val prefix = DataBus.readEventPrefix(
            files, "00.json",
            read = { file ->
                visited.add(file.name)
                if (file.name == "02.json") throw failure
                "content"
            },
            report = { file, error ->
                assertEquals("02.json", file.name)
                assertSame(failure, error)
            },
        )
        assertEquals(listOf("01.json", "02.json"), visited)
        assertEquals("01.json", prefix.single().name)
        val resumed = DataBus.readEventPrefix(
            files, prefix.single().name,
            read = { "ok" },
            report = { _, _ -> error("unexpected failure") },
        )
        assertEquals(listOf("02.json", "03.json"), resumed.map { it.name })
    }
}
