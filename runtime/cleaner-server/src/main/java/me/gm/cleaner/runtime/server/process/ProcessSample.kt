package me.gm.cleaner.runtime.server.process

import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.common.RuntimeFileUtils.isIsolatedUid

/** 进程登记、延迟重试与状态采样使用同一身份，PID 单独不能跨时间使用。 */
internal data class ProcessKey(val pid: Int, val uid: Int, val start: Long) {
    val valid: Boolean get() = accepts(pid, uid) && start > 0

    companion object {
        // 请求本身缺少身份时，重复采样也无法修复传入的 PID 或 UID。
        fun capture(pid: Int, uid: Int): ProcessKey? {
            if (!accepts(pid, uid)) return null
            return anchor(pid, uid, RuntimeFileUtils.processIdentity(pid))
        }

        // UID 0 可能是尚未完成身份切换的 zygote，工作线程必须再次核验目标 UID。
        fun anchor(pid: Int, uid: Int, raw: LongArray): ProcessKey? {
            if (!accepts(pid, uid) || raw.size != 2 || raw[1] <= 0 ||
                (raw[0] != 0L && raw[0] != uid.toLong())) return null
            return ProcessKey(pid, uid, raw[1])
        }

        @JvmStatic
        fun accepts(pid: Int, uid: Int): Boolean = pid > 0 && uid >= 0
    }
}

internal sealed interface ProcessSample {
    data class Live(val key: ProcessKey) : ProcessSample
    data object Excluded : ProcessSample
    data object Unavailable : ProcessSample

    /** 暂时读不到身份不足以清除登记。 */
    fun invalidates(previous: ProcessKey): Boolean = when (this) {
        is Live -> key != previous
        Excluded -> true
        Unavailable -> false
    }

    // 查询与登记共用：读取挂载点后再次确认仍是同一个进程。
    fun stillCurrent(sample: ProcessSample): Boolean = this is Live && this == sample

    fun forQuery(recorded: Set<ProcessKey>?): ProcessSample? = when (this) {
        Excluded -> null
        Unavailable -> this
        is Live -> takeIf { recorded == null || key in recorded }
    }

    companion object {
        fun read(pid: Int, expectedUid: Int, awaitApp: Boolean = false): ProcessSample =
            classify(pid, expectedUid, RuntimeFileUtils.processIdentity(pid, awaitApp))

        fun classify(pid: Int, expectedUid: Int, raw: LongArray): ProcessSample {
            if (!ProcessKey.accepts(pid, expectedUid) || raw.size != 2) return Unavailable
            val uid = raw[0]
            return when {
                // Native 已确认退出，或两次 starttime 采样不一致。
                expectedUid.isIsolatedUid() || uid == -2L || uid == -3L -> Excluded
                uid !in 0L..Int.MAX_VALUE.toLong() || raw[1] <= 0 -> Unavailable
                uid.toInt() != expectedUid -> Excluded
                else -> Live(ProcessKey(pid, expectedUid, raw[1]))
            }
        }
    }
}
