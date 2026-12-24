package me.gm.cleaner.runtime.server.orchestrator

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import me.gm.cleaner.runtime.server.CleanerServer
import me.gm.cleaner.runtime.server.consumer.FileSystemEventConsumer
import me.gm.cleaner.runtime.server.consumer.QuerySessionLeaseConsumer
import me.gm.cleaner.runtime.server.consumer.RedirectNoticeConsumer

/**
 * DataBus 事件消费者调度器。
 *
 * 负责绑定、加载游标、补偿消费和定时轮询，避免三层编排器直接持有事件队列细节。
 *
 * 线程模型：消费循环运行在专用 [HandlerThread] 上，而非 server 主线程。
 * 事件消费链路包含 Room 写入（FileSystemRecordDao）等主线程禁止操作；
 * 单次轮询异常只记录并继续调度，不终止轮询链。
 */
class EventConsumerScheduler(
    private val server: CleanerServer,
) {
    private companion object {
        private const val TAG = "EventConsumerScheduler"
    }

    var onHeartbeat: (() -> Unit)? = null

    // 与 cleaner_server 同生命周期，只创建一个 HandlerThread，不在重连时重建。
    private var loop: ConsumerPollLoop? = null

    @Synchronized
    fun start() {
        if (loop != null) return
        val thread = HandlerThread("CleanerEventConsumer").apply { start() }
        val handler = Handler(thread.looper)
        loop = ConsumerPollLoop(
            post = { delay, task -> handler.postDelayed({ task() }, delay) },
            now = SystemClock::elapsedRealtime,
            prepare = {
                RedirectNoticeConsumer.bind(server)
                FileSystemEventConsumer.loadCursor()
                RedirectNoticeConsumer.loadCursor()
            },
            poll = { force ->
                FileSystemEventConsumer.pollAndConsume(force)
                RedirectNoticeConsumer.pollAndConsume(force)
                QuerySessionLeaseConsumer.pollAndApply()
            },
            heartbeat = { onHeartbeat?.invoke() },
            report = { stage, failure -> Log.e(TAG, "$stage failed", failure) },
        ).also { it.start() }
        Log.i(TAG, "started (interval=${ConsumerPollLoop.INTERVAL_MS}ms, background thread)")
    }

    @Synchronized
    fun requestRescan() {
        // 启动之前的重连由首次强扫覆盖。
        loop?.requestRescan()
    }
}

/** post 始终投递到同一个串行工作线程。立即补扫不创建定时链，也不额外驱动健康心跳。 */
internal class ConsumerPollLoop(
    private val post: (Long, () -> Unit) -> Unit,
    private val now: () -> Long,
    private val prepare: () -> Unit,
    private val poll: (Boolean) -> Unit,
    private val heartbeat: () -> Unit,
    private val report: (String, Throwable) -> Unit,
) {
    companion object {
        const val INTERVAL_MS = 2_000L
        private const val RESCAN_MS = 30_000L
    }

    private var prepared = false
    private var nextRescan = 0L
    private var rescanPending = false

    fun start() {
        requestRescan()
        post(INTERVAL_MS, ::tick)
    }

    @Synchronized
    fun requestRescan() {
        if (rescanPending) return
        rescanPending = true
        post(0L) {
            synchronized(this) { rescanPending = false }
            runPoll(force = true)
        }
    }

    private fun tick() {
        runPoll(force = now() >= nextRescan)
        guard("heartbeat", heartbeat)
        post(INTERVAL_MS, ::tick)
    }

    private fun runPoll(force: Boolean) = guard("poll cycle") {
        if (!prepared) {
            prepare()
            prepared = true
        }
        poll(force)
        // signal 只作为优化，提交后通知失败或时间戳未变化也有机会被发现。
        if (force) nextRescan = now() + RESCAN_MS
    }

    private inline fun guard(stage: String, operation: () -> Unit) {
        try {
            operation()
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            report(stage, failure)
        }
    }
}
