package me.gm.cleaner.runtime.server.consumer

import android.system.Os
import android.system.OsConstants
import android.util.Log
import api.SystemService
import java.io.File
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.storage.redirect.databus.DataBus
import me.gm.cleaner.core.storage.redirect.databus.DataBusProtocol
import me.gm.cleaner.core.storage.redirect.domain.OrderedRedirectInterpreter.isCanonicalAbsolutePath
import me.gm.cleaner.core.storage.redirect.domain.RecordingPath
import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicyDeriver
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.lifecycle.ObserverManager
import me.gm.cleaner.runtime.server.process.BaseProcessObserver
import org.json.JSONObject

internal data class QueryLease(
    val pkg: String,
    val uid: Int,
    val original: String,
    val path: String,
    val expires: Long,
) {
    fun allowed(behavior: RuntimeBehaviorPolicy, owners: List<String>): Boolean =
        pkg in owners && behavior.shouldRecordExternal(pkg, uid.toUserId())

    fun retired(behavior: RuntimeBehaviorPolicy, now: Long, mountedPath: String): Boolean =
        behavior.behaviorTrusted &&
                (expires <= now || !behavior.shouldRecordExternal(pkg, uid.toUserId()) || mountedPath != path)

    companion object {
        fun parse(content: String): QueryLease {
            val json = JSONObject(content)
            val lease = QueryLease(
                json.getString("packageName"), json.getInt("uid"), json.getString("originalPath"),
                json.getString("mountedPath"), json.getLong("expiresAt"),
            )
            require(lease.uid >= 0 && lease.pkg.isNotBlank())
            require(isCanonicalAbsolutePath(lease.path) && isCanonicalAbsolutePath(lease.original))
            require(lease.path != lease.original && lease.path != "/")
            require(RecordingPath.matchesUser(lease.original, lease.uid.toUserId()))
            require(RecordingPath.matchesUser(lease.path, lease.uid.toUserId()))
            return lease
        }
    }
}

internal fun mayReleaseLeaseDirectory(path: String, active: Set<String>, mounts: Set<String>?): Boolean =
    mounts != null && mounts.none { it.equals(path, ignoreCase = true) } &&
            active.none { it.equals(path, ignoreCase = true) }

/** 仅回收本进程确定新建且身份未变的空叶目录。重启、挂载状态未知时不猜测所有权。 */
object QuerySessionLeaseConsumer {
    private const val TAG = "QuerySessionLeaseConsumer"
    private const val CATEGORY = DataBusProtocol.LEASE_QUERY_SESSIONS
    private val leaseLock = Any()
    private var writes = 0L
    private data class DirectoryId(val dev: Long, val inode: Long, val changed: Long)
    private val created = mutableMapOf<String, DirectoryId>()

    fun writeLease(category: String, key: String, content: String): Boolean {
        if (category != CATEGORY) return DataBus.writeLease(category, key, content)
        val lease = try {
            QueryLease.parse(content)
        } catch (_: Exception) {
            return false
        }
        val policy = VfsRuntimePolicy.currentPolicy()
        val mapped = RedirectPolicyDeriver.getMountedPath(
            policy, lease.pkg, lease.uid.toUserId(), lease.original,
        )
        if (!policy.behavior.behaviorTrusted || lease.retired(policy.behavior, System.currentTimeMillis(), mapped)) {
            return false
        }
        return synchronized(leaseLock) {
            if (policy !== VfsRuntimePolicy.currentPolicy()) return false
            DataBus.writeLease(category, key, content).also { if (it) writes++ }
        }
    }

    @Synchronized
    fun pollAndApply(): Int {
        val policy = VfsRuntimePolicy.currentPolicy()
        if (!policy.behavior.behaviorTrusted) return 0
        val before = synchronized(leaseLock) { writes }
        val files = DataBus.readLeaseFiles(CATEGORY, requireComplete = true)
        if (files.isEmpty()) return 0
        val active = mutableSetOf<String>()
        val remove = mutableListOf<String>()
        val retired = mutableSetOf<String>()
        val owners = mutableMapOf<Int, List<String>>()
        var applied = 0
        var complete = true
        for (file in files) {
            val lease = try {
                QueryLease.parse(file.content)
            } catch (_: Exception) {
                complete = false
                remove.add(file.name)
                continue
            }
            val mapped = RedirectPolicyDeriver.getMountedPath(
                policy, lease.pkg, lease.uid.toUserId(), lease.original,
            )
            if (lease.retired(policy.behavior, System.currentTimeMillis(), mapped)) {
                remove.add(file.name)
                retired.add(lease.path)
                continue
            }
            // 对身份暂不可核实的租约保留占用，不为它创建目录。
            active.add(lease.path)
            val packages = owners.getOrPut(lease.uid) { SystemService.getPackagesForUidNoThrow(lease.uid) }
            if (!lease.allowed(policy.behavior, packages)) continue
            try {
                synchronized(VfsRuntimePolicy) {
                    if (policy === VfsRuntimePolicy.currentPolicy() &&
                        lease.expires > System.currentTimeMillis() && ensureDirectory(lease.path)
                    ) applied++
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot prepare lease directory: " + e.javaClass.simpleName)
            }
        }
        if (remove.isEmpty()) return applied
        // 顺序为挂载锁 → 策略锁 → 租约锁，引用核对与 rmdir 之间不能开始新的挂载。
        val observer = if (complete && retired.any { it in created }) {
            ObserverManager.getObserver(BaseProcessObserver::class.java)
        } else null
        fun retire(mounts: Set<String>?) {
            synchronized(VfsRuntimePolicy) {
                if (policy !== VfsRuntimePolicy.currentPolicy()) return
                synchronized(leaseLock) {
                    if (writes != before) return
                    for (path in retired) {
                        if (path in active) continue
                        val owned = created.remove(path) ?: continue
                        if (mayReleaseLeaseDirectory(path, active, mounts) && owned == identity(path)) {
                            RuntimeFileUtils.rm_dir(path)
                        }
                    }
                }
            }
        }
        observer?.withMountedDirs { paths ->
            retire(paths.takeIf { ObserverManager.getObserver(BaseProcessObserver::class.java) === observer })
        }
        // 批量清理租约文件不占用挂载锁。再次核对并发续租及策略切换。
        synchronized(VfsRuntimePolicy) {
            if (policy !== VfsRuntimePolicy.currentPolicy()) return applied
            synchronized(leaseLock) {
                if (writes != before) return applied
                if (observer == null) retired.filterNot(active::contains).forEach(created::remove)
                remove.forEach { DataBus.deleteLeaseFile(CATEGORY, it) }
            }
        }
        return applied
    }

    private fun ensureDirectory(path: String): Boolean {
        val dir = File(path)
        if (dir.canonicalPath != path) return false
        if (dir.isDirectory) return true
        dir.parentFile?.mkdirs()
        if (dir.mkdir()) identity(path)?.let { created[path] = it }
        return dir.isDirectory
    }

    private fun identity(path: String): DirectoryId? = try {
        val stat = Os.lstat(path)
        if (OsConstants.S_ISDIR(stat.st_mode)) DirectoryId(stat.st_dev, stat.st_ino, stat.st_ctime)
        else null
    } catch (_: Exception) {
        null
    }
}
