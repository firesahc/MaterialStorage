package me.gm.cleaner.client

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SupervisorFilesTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun invalidRequestCannotReplaceCurrentIntent() {
        val files = SupervisorFiles(dir.root)
        val token = files.createIfAbsent { true }!!
        assertTrue(token.matches(Regex("[0-9a-f]{32}")))
        assertNull(files.createIfAbsent { false })
        assertEquals(token, files.current())
        assertFalse(files.held())
        assertFalse(files.restartIfCurrent(token, 42))
        files.requestBinder()
        assertFalse(dir.root.resolve("mc_supervisor.rebind").exists())
    }

    @Test fun revokedAndReplacedGenerationRejectsDelayedCommands() {
        val files = SupervisorFiles(dir.root)
        val old = files.createIfAbsent { true }!!
        val lock = dir.root.resolve("mc_supervisor.lock")
        lock.writeText("preserve")
        files.revoke()
        assertNull(files.current())
        val next = files.createIfAbsent { true }!!
        assertNotEquals(old, next)
        assertEquals("preserve", lock.readText())
        assertFalse(files.restartIfCurrent(old, 42))
        assertFalse(files.restartIfCurrent(next, 1))
        assertFalse(dir.root.resolve("mc_supervisor.restart").exists())
    }
}
