package me.gm.cleaner.runtime.server.process

/** 一个实例只监督一个观察器。时间均为 elapsedRealtime，探针结果须与取样时的读取代次匹配。 */
internal class ObserverStallPolicy {
    enum class Probe { INPUT, QUIET, UNKNOWN }
    enum class Action(val requiresRecovery: Boolean = false) {
        WAIT, PROBE, REOPEN, CLOSE_BLOCKED(true), PROCESSING_BLOCKED(true)
    }

    private var started = -1L
    private var progress = -1L
    private var processing = false
    private var confirmations = 0
    private var reopening = -1L
    private val failures = java.util.ArrayDeque<Long>()

    @Synchronized
    fun opened(now: Long) {
        started = now
        progress = now
        processing = false
        confirmations = 0
        reopening = -1L
    }

    @Synchronized
    fun processing(now: Long, busy: Boolean) {
        progress = now
        processing = busy
        reopening = -1L
        confirmations = 0
    }

    @Synchronized
    fun inspect(now: Long): Action = when {
        started < 0 -> Action.WAIT
        reopening >= 0 -> if (now - reopening >= CLOSE_TIMEOUT_MS) Action.CLOSE_BLOCKED else Action.WAIT
        now - progress < STALL_MS -> Action.WAIT
        // 正在处理挂载或回调时，杀读取子进程无法打断阻塞，另开线程又会造成双消费。
        processing -> Action.PROCESSING_BLOCKED
        now - started < START_GRACE_MS -> Action.WAIT
        else -> Action.PROBE
    }

    @Synchronized
    fun confirm(now: Long, sampledProgress: Long, result: Probe): Action {
        if (sampledProgress != progress || inspect(now) != Action.PROBE) return Action.WAIT
        confirmations = if (result == Probe.INPUT) confirmations + 1 else 0
        if (confirmations < 2) return Action.WAIT
        reopening = now
        return Action.REOPEN
    }

    @Synchronized
    fun progressAt(): Long = progress

    /** EOF、读写异常、确认停滞共用滚动预算。返回负数表示停止本地恢复。 */
    @Synchronized
    fun onFailure(now: Long): Long {
        started = -1L
        while (failures.isNotEmpty() && now - failures.first >= WINDOW_MS) failures.removeFirst()
        if (failures.size >= MAX_RETRIES) return -1L
        failures.addLast(now)
        return 1_000L shl (failures.size - 1)
    }

    private companion object {
        const val START_GRACE_MS = 300_000L
        const val STALL_MS = 180_000L
        const val CLOSE_TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 30 * 60_000L
        const val MAX_RETRIES = 3
    }
}
