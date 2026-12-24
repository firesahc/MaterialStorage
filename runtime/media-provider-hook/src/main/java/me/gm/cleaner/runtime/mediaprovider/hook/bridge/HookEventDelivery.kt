package me.gm.cleaner.runtime.mediaprovider.hook.bridge

import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * 只暂存尚未调用 Binder 的事件。进程退出、超时或溢出均可能丢失，不能替代服务端持久队列。
 * callback 切换和入队共用一把锁，锁外调用 Binder。断线后在途事务不推测提交结果。
 */
internal class HookEventDelivery<C : Any>(
    private val now: () -> Long,
    private val isDead: (Exception) -> Boolean,
    private val executor: Executor,
    private val write: (C, String, String) -> Long,
    private val signal: (C, String) -> Boolean,
    private val onFailure: (String, Failure) -> Unit,
) {
    enum class Failure { OVERFLOW, UNCONFIRMED, UNKNOWN_COMMIT, SIGNAL_FAILED }

    private data class Event(val queue: String, val content: String, val createdAt: Long)

    private val pending = ArrayDeque<Event>()
    private var chars = 0
    private var draining = false
    private var buffered = 0L
    private var recovered = 0L
    private var expired = 0L
    private val failures = LongArray(Failure.values().size)
    private val nextReport = LongArray(failures.size)

    @Volatile
    var callback: C? = null
        private set

    fun attach(value: C?) {
        synchronized(this) {
            callback = value
            expire()
            if (value == null || pending.isEmpty() || draining) return
            draining = true
        }
        executor.execute(::drain)
    }

    fun submit(queue: String, content: String) {
        val target = synchronized(this) {
            val current = callback
            if (current == null || draining) {
                expire()
                // 断线期间最多保留约 1 MiB 的 UTF-16 内容。保留队首，拒绝新到事件。
                if (pending.size < 256 && content.length <= 512 * 1024 - chars) {
                    pending.addLast(Event(queue, content, now()))
                    chars += content.length
                    buffered++
                    return
                }
                null
            } else current
        }
        if (target == null) fail(queue, Failure.OVERFLOW)
        else deliver(target, queue, content, replay = false)
    }

    private fun drain() {
        while (true) {
            val (target, event) = synchronized(this) {
                expire()
                val current = callback
                if (current == null || pending.isEmpty()) {
                    draining = false
                    return
                }
                current to removeFirst()
            }
            deliver(target, event.queue, event.content, replay = true)
        }
    }

    private fun deliver(target: C, queue: String, content: String, replay: Boolean) {
        val seq = try {
            write(target, queue, content)
        } catch (failure: Exception) {
            invalidateIfDead(target, failure)
            return fail(queue, Failure.UNKNOWN_COMMIT)
        }
        if (seq < 0L) return fail(queue, Failure.UNCONFIRMED)
        if (replay) synchronized(this) { recovered++ }
        // 事件已提交，即使第二次事务失败也只能补扫，不能重写事件。
        val notified = try {
            signal(target, queue)
        } catch (failure: Exception) {
            invalidateIfDead(target, failure)
            false
        }
        if (!notified) fail(queue, Failure.SIGNAL_FAILED)
    }

    // Binder 死亡通知可能晚于事务异常。当前事务不补发，尚未出队的事件等待新回调；
    // 若阻塞期间已经换代，旧事务的异常不能清掉新回调。
    private fun invalidateIfDead(target: C, failure: Exception) {
        if (!isDead(failure)) return
        synchronized(this) {
            if (callback === target) callback = null
        }
    }

    private fun fail(queue: String, reason: Failure) {
        synchronized(this) {
            failures[reason.ordinal]++
            // 报错会再次发布健康快照，断线高峰按类别限频，计数仍逐条保留。
            val time = now()
            if (time < nextReport[reason.ordinal]) return
            nextReport[reason.ordinal] = time + 10_000L
        }
        onFailure(queue, reason)
    }

    private fun removeFirst() = pending.removeFirst().also { chars -= it.content.length }

    // 使用单调时钟。在入队、重连、补发和诊断采样时回收，无常驻定时器。
    private fun expire() {
        if (pending.isEmpty()) return
        val deadline = now() - 60_000L
        while (pending.isNotEmpty() && pending.first.createdAt <= deadline) {
            removeFirst()
            expired++
        }
    }

    @Synchronized
    fun metrics(): Map<String, Long> {
        expire()
        return mapOf(
            "pending" to pending.size.toLong(),
            "buffered" to buffered,
            "recovered" to recovered,
            "expired" to expired,
            "overflow" to failures[Failure.OVERFLOW.ordinal],
            "unconfirmed" to failures[Failure.UNCONFIRMED.ordinal],
            "unknownCommit" to failures[Failure.UNKNOWN_COMMIT.ordinal],
            "signalFailed" to failures[Failure.SIGNAL_FAILED.ordinal],
        )
    }
}
