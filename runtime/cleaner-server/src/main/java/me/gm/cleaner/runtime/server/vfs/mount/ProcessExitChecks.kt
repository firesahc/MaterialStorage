package me.gm.cleaner.runtime.server.vfs.mount

import android.os.Handler
import androidx.core.os.postDelayed
import com.google.common.collect.SetMultimap
import me.gm.cleaner.runtime.server.process.ProcessKey
import me.gm.cleaner.runtime.server.process.ProcessSample

/** 退出日志只触发复核。PID、候选 UID 和包名均不能单独授权清理。 */
internal class ProcessExitChecks(
    private val handler: Handler,
    private val lock: Any,
    private val records: SetMultimap<String, ProcessKey>,
    private val failed: Set<ProcessKey>,
    private val forget: (ProcessKey) -> Unit,
) {
    private val pending = mutableSetOf<ProcessKey>()
    private var scheduled = false

    fun schedule(pid: Int, packageName: String? = null, uid: Int? = null) {
        if (pid <= 0 || (packageName == null && (uid == null || uid < 0))) return
        handler.post {
            synchronized(lock) {
                val candidates = if (packageName == null) records.values() else records[packageName]
                candidates.filterTo(pending) { matches(it, pid, uid) }
                failed.filterTo(pending) { matches(it, pid, uid) }
                if (scheduled || pending.isEmpty()) return@synchronized
                scheduled = true
                handler.postDelayed(500L) {
                    synchronized(lock) {
                        scheduled = false
                        validateLocked()
                    }
                }
            }
        }
    }

    // 退出可能早于进程回收，读取失败时保留待查项，交给既有心跳复核。
    fun validateLocked() {
        pending.toList().forEach { key ->
            if (ProcessSample.read(key.pid, key.uid).invalidates(key)) forget(key)
        }
    }

    fun remove(key: ProcessKey) = pending.remove(key)
    fun clear() = pending.clear()

    companion object {
        fun matches(key: ProcessKey, pid: Int, uid: Int?): Boolean =
            key.pid == pid && (uid == null || key.uid == uid)
    }
}
