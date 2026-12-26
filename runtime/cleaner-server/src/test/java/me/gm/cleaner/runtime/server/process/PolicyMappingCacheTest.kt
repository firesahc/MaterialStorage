package me.gm.cleaner.runtime.server.process

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PolicyMappingCacheTest {
    @Test
    fun replacementKeepsExistingReaderIntact() {
        val policy = AtomicReference(RedirectPolicySnapshot())
        val cache = PolicyMappingCache(policy::get) { listOf(it) }
        val original = policy.get()
        val reader = cache.current()
        assertSame(reader, cache.current())
        policy.set(original.copy())
        assertSame(policy.get(), cache.current().single())
        cache.invalidate()
        assertSame(original, reader.single())
    }

    @Test
    fun discardBuildWhenPolicyChanges() = checkConcurrentChange(changePolicy = true)

    @Test
    fun discardBuildWhenPackagesChangeWithinSamePolicy() = checkConcurrentChange(changePolicy = false)

    private fun checkConcurrentChange(changePolicy: Boolean) {
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val builds = AtomicInteger()
        val policy = AtomicReference(RedirectPolicySnapshot())
        val cache = PolicyMappingCache(policy::get) { snapshot ->
            val count = builds.incrementAndGet()
            if (count == 1) {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            snapshot to count
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<Pair<RedirectPolicySnapshot, Int>> { cache.current() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            if (changePolicy) policy.set(RedirectPolicySnapshot(generation = 1)) else cache.invalidate()
            val second = pool.submit<Pair<RedirectPolicySnapshot, Int>> { cache.current() }
            resume.countDown()
            val result = first.get(5, TimeUnit.SECONDS)
            assertSame(policy.get(), result.first)
            assertEquals(2, result.second)
            assertSame(result, second.get(5, TimeUnit.SECONDS))
            assertSame(result, cache.current())
            assertEquals(2, builds.get())
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }
}
