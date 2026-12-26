package api

import android.os.IBinder
import android.os.IInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SystemServiceBinderTest {
    private class Endpoint {
        @Volatile var alive = true
        var onLink: () -> Unit = {}
        val recipients = mutableListOf<IBinder.DeathRecipient>()
        val binder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader, arrayOf(IBinder::class.java)
        ) { _, method, args ->
            when (method.name) {
                "isBinderAlive" -> alive
                "linkToDeath" -> {
                    recipients.add(args!![0] as IBinder.DeathRecipient)
                    onLink()
                    null
                }
                else -> error(method.name)
            }
        } as IBinder
    }

    private var endpoint: Endpoint? = Endpoint()
    private val cache = SystemServiceBinder("test", { endpoint?.binder }) { real ->
        IInterface { real }
    }

    @Test fun passesOriginalBinderAndCachesOneInterface() {
        val first = cache.service!!
        assertSame(endpoint!!.binder, first.asBinder())
        assertSame(first, cache.service)
        assertEquals(1, endpoint!!.recipients.size)
    }

    @Test fun missingServiceIsNotCached() {
        endpoint = null
        assertNull(cache.service)
        endpoint = Endpoint()
        assertSame(endpoint!!.binder, cache.service!!.asBinder())
    }

    @Test fun deathClearsOnlyItsOwnGeneration() {
        val first = cache.service!!
        val old = endpoint!!.recipients.single()
        old.binderDied()
        val second = cache.service!!
        assertNotSame(first, second)
        old.binderDied()
        assertSame(second, cache.service)
    }

    @Test fun staleDeathAfterReplacementCannotEvictLiveConnection() {
        val old = endpoint!!
        cache.service
        old.alive = false
        endpoint = Endpoint()
        val replacement = cache.service!!
        old.recipients.single().binderDied()
        assertSame(endpoint!!.binder, replacement.asBinder())
        assertSame(replacement, cache.service)
    }

    @Test fun deathDuringLinkIsNotPublished() {
        val old = endpoint!!
        old.onLink = {
            old.alive = false
            old.recipients.single().binderDied()
        }
        assertNull(cache.service)
        endpoint = Endpoint()
        assertSame(endpoint!!.binder, cache.service!!.asBinder())
    }

    @Test fun concurrentReadersShareOneRegistration() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val futures = List(32) { pool.submit<IInterface> { start.await(); cache.service!! } }
            start.countDown()
            val first = futures.first().get(5, TimeUnit.SECONDS)
            futures.forEach { assertSame(first, it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, endpoint!!.recipients.size)
        } finally {
            pool.shutdownNow()
        }
    }
}
