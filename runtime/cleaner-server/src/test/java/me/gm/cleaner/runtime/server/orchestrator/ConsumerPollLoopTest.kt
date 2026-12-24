package me.gm.cleaner.runtime.server.orchestrator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsumerPollLoopTest {
    private var time = 0L
    private val tasks = mutableListOf<Pair<Long, () -> Unit>>()
    private var preparations = 0
    private var beats = 0
    private val scans = mutableListOf<Boolean>()
    private val errors = mutableListOf<String>()

    private fun loop(
        prepare: () -> Unit = { preparations++ },
        poll: (Boolean) -> Unit = { scans.add(it) },
    ) = ConsumerPollLoop(
        post = { delay, block -> tasks.add((time + delay) to block) },
        now = { time },
        prepare = prepare,
        poll = poll,
        heartbeat = { beats++ },
        report = { stage, _ -> errors.add(stage) },
    )

    private fun next() {
        val task = tasks.minBy { it.first }
        tasks.remove(task)
        time = task.first
        task.second()
    }

    @Test
    fun startupAndReconnectOnlyEnqueueAndShareOneTimer() {
        val loop = loop()
        loop.start()
        repeat(10) { loop.requestRescan() }
        assertTrue(scans.isEmpty())
        assertEquals(0, preparations)
        next()
        next()
        repeat(10) { loop.requestRescan() }
        assertEquals(listOf(true, false), scans)
        next()
        assertEquals(listOf(true, false, true), scans)
        assertEquals(1, beats)
        assertEquals(1, preparations)
        assertEquals(1, tasks.size)
    }

    @Test
    fun rescanDuringPollCannotReenterConsumer() {
        lateinit var scheduler: ConsumerPollLoop
        scheduler = loop(poll = {
            if (scans.isEmpty()) scheduler.requestRescan()
            scans.add(it)
        })
        scheduler.start()
        next()
        assertEquals(listOf(true), scans)
        next()
        assertEquals(listOf(true, true), scans)
        assertEquals(1, tasks.size)
    }

    @Test
    fun missingSignalForcesScanAfterThirtySeconds() {
        loop().start()
        next()
        repeat(14) { next() }
        assertEquals(1, scans.count { it })
        next()
        assertEquals(30_000L, time)
        assertEquals(2, scans.count { it })
        assertEquals(15, beats)
    }

    @Test
    fun preparationOrCycleFailureDoesNotCancelPolling() {
        val scheduler = loop(
            prepare = { if (++preparations == 1) error("initialization failed") },
            poll = { scans.add(it); if (scans.size == 1) error("cycle failed") },
        )
        scheduler.start()
        repeat(3) { next() }
        assertEquals(2, preparations)
        assertEquals(2, errors.size)
        assertEquals(listOf(true, true), scans)
        assertEquals(2, beats)
        assertEquals(1, tasks.size)
    }
}
