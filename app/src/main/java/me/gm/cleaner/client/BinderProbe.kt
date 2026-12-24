package me.gm.cleaner.client

import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 每个连接的每种事务至多一个在途调用。超时不排队，也不复用迟到结果。 */
internal class BinderProbe<T>(private val call: () -> T) {
    companion object {
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "CleanerBinder").apply { isDaemon = true }
        }
        fun execute(action: () -> Unit) = executor.execute(action)
    }

    private var active: FutureTask<T>? = null

    fun sample(timeoutMs: Long): T? {
        val task = synchronized(this) {
            if (active?.isDone == false) return null
            FutureTask<T> { call() }.also {
                active = it
                executor.execute(it)
            }
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.TimeoutException) {
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        }
    }
}
