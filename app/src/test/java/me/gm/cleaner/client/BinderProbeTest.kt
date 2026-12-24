package me.gm.cleaner.client

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class BinderProbeTest {
    @Test fun blockedStatusDoesNotQueueOrBlockPingOrNewConnection() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val calls = AtomicInteger()
        val status = BinderProbe {
            calls.incrementAndGet()
            started.countDown()
            release.await()
            2
        }
        try {
            assertNull(status.sample(20))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            repeat(4) { assertNull(status.sample(20)) }
            assertEquals(1, calls.get())
            assertEquals(true, BinderProbe { true }.sample(2000))
            assertEquals(0, BinderProbe { 0 }.sample(2000))
        } finally {
            release.countDown()
        }
    }

    @Test fun exceptionIsUnknown() {
        assertNull(BinderProbe<Int> { error("transaction failed") }.sample(2000))
    }
}
