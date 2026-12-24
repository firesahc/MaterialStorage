package me.gm.cleaner.runtime.mediaprovider.hook.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class HookEventDeliveryTest {
    private class DeadCallback : Exception()
    private var beforeDeath: () -> Unit = {}
    private var time = 0L
    private val tasks = mutableListOf<Runnable>()
    private val writes = mutableListOf<String>()
    private val signals = mutableListOf<String>()
    private val failures = mutableListOf<HookEventDelivery.Failure>()
    private val delivery = HookEventDelivery<String>(
        now = { time },
        isDead = { it is DeadCallback },
        executor = Executor { tasks.add(it) },
        write = { target, _, content ->
            writes.add("$target:$content")
            when (content) {
                "dead" -> {
                    beforeDeath()
                    throw DeadCallback()
                }
                "unknown" -> error("reply lost after commit")
                "negative" -> -1L
                else -> 1L
            }
        },
        signal = { _, queue ->
            signals.add(queue)
            if (queue == "dead") throw DeadCallback()
            if (queue == "lost") error("notification failed")
            queue != "silent"
        },
        onFailure = { _, reason -> failures.add(reason) },
    )

    @Test
    fun disconnectAndReplacementRetainOrderWithOneDrain() {
        delivery.submit("filesystem", "1")
        delivery.attach("first")
        delivery.submit("redirect", "2")
        delivery.attach(null)
        tasks.removeAt(0).run()
        assertTrue(writes.isEmpty())
        delivery.attach("second")
        delivery.attach("third")
        tasks.single().run()
        assertEquals(listOf("third:1", "third:2"), writes)
        assertEquals(listOf("filesystem", "redirect"), signals)
        assertEquals(2L, delivery.metrics().getValue("recovered"))
        assertEquals(0L, delivery.metrics().getValue("pending"))
    }

    @Test
    fun unknownCommitNegativeReplyAndSignalFailureAreNeverReplayed() {
        delivery.submit("filesystem", "unknown")
        delivery.submit("filesystem", "negative")
        delivery.submit("lost", "committed")
        delivery.attach("a")
        tasks.removeAt(0).run()
        delivery.submit("silent", "committed")
        delivery.attach(null)
        delivery.attach("b")
        assertTrue(tasks.isEmpty())
        assertEquals(4, writes.size)
        assertEquals(1, failures.count { it == HookEventDelivery.Failure.SIGNAL_FAILED })
        assertEquals(listOf("lost", "silent"), signals)
        assertEquals(1L, delivery.metrics().getValue("unknownCommit"))
        assertEquals(1L, delivery.metrics().getValue("unconfirmed"))
        assertEquals(2L, delivery.metrics().getValue("signalFailed"))
    }

    @Test
    fun ageCountAndTotalContentAreBounded() {
        repeat(257) { delivery.submit("q", it.toString()) }
        assertEquals(256L, delivery.metrics().getValue("pending"))
        time = 60_000L
        delivery.submit("q", "x".repeat(512 * 1024))
        delivery.submit("q", "y")
        assertEquals(1L, delivery.metrics().getValue("pending"))
        assertEquals(256L, delivery.metrics().getValue("expired"))
        assertEquals(2L, delivery.metrics().getValue("overflow"))
        assertEquals(List(2) { HookEventDelivery.Failure.OVERFLOW }, failures)
        time += 60_000
        delivery.attach("current")
        assertTrue(tasks.isEmpty())
        assertEquals(257L, delivery.metrics().getValue("expired"))
    }

    @Test
    fun deadDuringWriteRetainsOnlyUnsentTailUntilReplacement() {
        delivery.submit("q", "dead")
        delivery.submit("q", "2")
        delivery.attach("a")
        tasks.removeAt(0).run()
        delivery.submit("q", "3")
        assertEquals(listOf("a:dead"), writes)
        assertEquals(1L, delivery.metrics().getValue("unknownCommit"))
        assertEquals(2L, delivery.metrics().getValue("pending"))
        delivery.attach("b")
        tasks.single().run()
        assertEquals(listOf("a:dead", "b:2", "b:3"), writes)
    }

    @Test
    fun deadDuringSignalDoesNotReplayConfirmedEventOrDiscardTail() {
        delivery.submit("dead", "1")
        delivery.submit("q", "2")
        delivery.attach("a")
        tasks.removeAt(0).run()
        assertEquals(listOf("a:1"), writes)
        assertEquals(1L, delivery.metrics().getValue("signalFailed"))
        delivery.attach("b")
        tasks.single().run()
        assertEquals(listOf("a:1", "b:2"), writes)
    }

    @Test
    fun failureOfOldTransactionCannotClearReplacementWithEqualValue() {
        val first = String(charArrayOf('a'))
        val replacement = String(charArrayOf('a'))
        beforeDeath = { delivery.attach(replacement) }
        delivery.submit("q", "dead")
        delivery.submit("q", "2")
        delivery.attach(first)
        tasks.single().run()
        assertTrue(delivery.callback === replacement)
        assertEquals(listOf("a:dead", "a:2"), writes)
        assertEquals(0L, delivery.metrics().getValue("pending"))
    }
}
