package me.gm.cleaner.runtime.server.process

import android.os.Handler
import android.util.Log
import api.SystemService
import me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_APP_END
import me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_APP_START
import me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_USER_OFFSET
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.runtime.server.VfsRuntimePolicy

/** 只为未命中主索引的规范 AM 主体名提出候选。数值本身不授权挂载。 */
internal object RecoveryPrincipal {
    private val pattern = Regex("u(0|[1-9][0-9]{0,4})_?([sa])(0|[1-9][0-9]{0,3})")

    fun uid(principal: String): Int? {
        val (user, kind, number) = pattern.matchEntire(principal)?.destructured ?: return null
        val id = number.toInt() + if (kind == "a") AID_APP_START else 0
        if (id !in 1..AID_APP_END) return null
        val uid = user.toLong() * AID_USER_OFFSET + id
        return uid.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }
}

internal class RecoveredStart(
    val key: ProcessKey,
    val packageName: String,
    private val processName: String,
    private val activeUsers: Set<Int>,
) {
    private val userId = key.uid.toUserId()

    fun userActive(): Boolean = userId in activeUsers

    fun eligible(): Boolean = userActive() && needed(packageName, userId)

    // 在挂载工作线程查询 AMS / PMS，避免阻塞 AM 日志读取和挂载锁。
    // 新进程可能尚未 attach；仅在这个窗口短暂等候，并始终使用入队时的代次。
    fun verify(handler: Handler, attempt: Int = 0, finish: (Boolean) -> Unit) {
        if (!eligible() || ProcessSample.read(key.pid, key.uid, true) != ProcessSample.Live(key)) {
            finish(false)
            return
        }
        val running = SystemService.getRunningAppProcessesNoThrow().filter { it.pid == key.pid }
        if (running.isEmpty() && attempt < WAIT_MS.size) {
            handler.postDelayed({ verify(handler, attempt + 1, finish) }, WAIT_MS[attempt])
            return
        }
        val proc = running.singleOrNull()
        val verified = proc != null && matches(
            proc.uid, proc.processName, proc.pkgList?.toList().orEmpty(),
            SystemService.getPackagesForUidNoThrow(key.uid),
        ) && ProcessSample.read(key.pid, key.uid) == ProcessSample.Live(key)
        Log.i("MC_REDIRECT", "[Recovery] verified=$verified pkg=$packageName pid=${key.pid} uid=${key.uid}")
        finish(verified)
    }

    // 多包共用进程时不能根据单个候选包重建整个挂载命名空间。
    internal fun matches(uid: Int, name: String?, packages: List<String>, owners: List<String>): Boolean =
        uid == key.uid && name == processName && packages.singleOrNull() == packageName &&
                owners.singleOrNull() == packageName

    companion object {
        private val WAIT_MS = longArrayOf(60, 180, 450)

        internal fun needed(
            pkg: String,
            user: Int,
            policy: RedirectPolicySnapshot = VfsRuntimePolicy.currentPolicy(),
            fuseBpf: Boolean = VfsRuntimePolicy.isFuseBpfEnabled(),
        ): Boolean {
            if (!fuseBpf && policy.behavior.shouldRecordExternal(pkg)) return true
            return VfsRuntimePolicy.getMountPlan(pkg, user, policy)?.isEmpty() == false
        }

        fun candidate(event: ActivityManagerLogsObserver.ParsedProcLine, users: Set<Int>): RecoveredStart? {
            val uid = RecoveryPrincipal.uid(event.principal) ?: return null
            val user = uid.toUserId()
            if (event.pid <= 0 || user !in users || event.processName.isBlank()) return null
            val pkg = PackageInfoMapper.getPackageName(uid, event.processName) ?: return null
            if (!needed(pkg, user)) return null
            val key = ProcessKey.capture(event.pid, uid) ?: return null
            Log.d("MC_REDIRECT", "[Recovery] candidate pkg=$pkg pid=${key.pid} uid=$uid")
            return RecoveredStart(key, pkg, event.processName, users)
        }
    }
}
