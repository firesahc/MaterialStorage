package me.gm.cleaner.runtime.server

import me.gm.cleaner.runtime.server.process.ProcessKey

/** 同一策略令牌在协调器锁内串行推进。只记永久失败的实例，成功以当次实际视图为准。 */
internal class MountReconciliation {
    enum class View { MATCH, MISMATCH, UNKNOWN, STALE, CONFLICT }
    enum class Result { APPLIED, RETRY, REJECTED }

    private val rejected = mutableSetOf<ProcessKey>()
    @Volatile var reason = ""
        private set

    fun <T> reconcile(
        current: () -> Boolean,
        enumerate: () -> Map<ProcessKey, T>?,
        inspect: (T) -> View,
        verify: (T) -> View = inspect,
        incomplete: () -> Boolean = { false },
        apply: (T) -> Result,
    ): Boolean {
        reason = "enumeration"
        val initial = enumerate() ?: return false
        val failed = mutableSetOf<ProcessKey>()
        for ((key, target) in initial) {
            if (!current()) return pending("superseded")
            val view = inspect(target)
            if (view != View.MISMATCH && view != View.CONFLICT) continue
            if (key in rejected) continue
            if (!current()) return pending("superseded")
            when (apply(target)) {
                Result.APPLIED -> Unit
                Result.RETRY -> failed += key
                Result.REJECTED -> rejected += key
            }
        }
        // 再枚举发现执行期间启动的实例。离开的旧实例不再承担本轮义务。
        val final = enumerate() ?: return false
        rejected.retainAll(final.keys)
        reason = if (incomplete()) "identity" else ""
        for ((key, target) in final) {
            if (!current()) return pending("superseded")
            val view = if (key in rejected || key in failed) inspect(target) else verify(target)
            when {
                key in rejected -> reason = "rejected"
                key in failed -> reason = "transaction"
                view != View.MATCH -> reason = view.name.lowercase()
            }
        }
        return if (!current()) pending("superseded") else reason.isEmpty()
    }

    private fun pending(stage: String): Boolean {
        reason = stage
        return false
    }
}

/** 由心跳唤醒，计时从一轮完成后开始。耗尽后只有新任务可以重新启动。 */
internal class MountRetryWindow {
    @Volatile var attempts = 0
        private set
    @Volatile private var next = 0L
    @Volatile var exhausted = false
        private set
    fun due(now: Long) = now >= next && attempts < 4
    fun begin() {
        attempts++
        next = Long.MAX_VALUE
    }
    fun failed(now: Long) {
        exhausted = attempts >= 4
        next = when (attempts) {
            1 -> now + 2000L
            2 -> now + 5000L
            3 -> now + 15000L
            else -> Long.MAX_VALUE
        }
    }
}
