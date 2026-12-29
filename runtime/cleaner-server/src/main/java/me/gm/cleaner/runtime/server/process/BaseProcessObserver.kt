package me.gm.cleaner.runtime.server.process

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ActivityManager
import android.util.Log
import androidx.annotation.CallSuper
import api.SystemService
import me.gm.cleaner.core.common.RuntimeFileUtils.isIsolatedUid
import me.gm.cleaner.core.common.RuntimeFileUtils.toAppId
import me.gm.cleaner.core.common.AndroidFilesystemConfig.AID_APP_START
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.runtime.server.RecordingMountChanges
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.lifecycle.BaseObserver
import me.gm.cleaner.runtime.server.vfs.mount.Mounter
import me.gm.cleaner.runtime.server.MountReconciliation
import me.gm.cleaner.runtime.server.MountReconciliation.Result
import java.util.concurrent.CopyOnWriteArraySet

abstract class BaseProcessObserver : BaseObserver() {
    protected val mounter: Mounter = Mounter()

    val mountedStorage: CopyOnWriteArraySet<Int> = CopyOnWriteArraySet()

    protected fun isMounterActiveForUser(userId: Int): Boolean =
        mountedStorage.contains(userId)

    protected fun isMounterActiveForUid(uid: Int): Boolean =
        uid >= 0 && isMounterActiveForUser(uid.toUserId())

    protected fun recoverStart(event: ActivityManagerLogsObserver.ParsedProcLine) {
        RecoveredStart.candidate(event, mountedStorage)?.let(mounter::recoverAsync)
    }

    protected fun recheckExit(event: ActivityManagerLogsObserver.ParsedProcLine) {
        val uid = RecoveryPrincipal.uid(event.principal) ?: return
        if (event.pid > 0) mounter.recheckExit(event.pid, uid)
    }

    private fun getRunningAppProcesses(packageNames: Array<String>): List<ActivityManager.RunningAppProcessInfo> =
        SystemService.getRunningAppProcessesNoThrow().filter { procInfo ->
            !procInfo.uid.isIsolatedUid() &&
                isMounterActiveForUid(procInfo.uid) && procInfo.pkgList.any { packageNames.contains(it) }
        }

    internal fun reconcileRecording(
        change: RecordingMountChanges.Change, batch: MountReconciliation,
        recording: Boolean, mediaProvider: String,
    ): Boolean {
        var incomplete = false
        fun enumerate(): Map<ProcessKey, MountTarget>? {
            incomplete = false
            val running = SystemService.getRunningAppProcesses()
            if (running.isEmpty()) return null
            val targets = linkedMapOf<ProcessKey, MountTarget>()
            for (info in running.distinctBy { it.pid }) {
                val uid = info.uid
                if (uid.isIsolatedUid() || info.pid == android.os.Process.myPid() ||
                    info.processName == "system" || info.processName == "system_server") continue
                val packages = info.pkgList ?: continue
                if (packages.isEmpty()) continue
                val user = uid.toUserId()
                val redirect = change.redirects(packages, user)
                if (!redirect && (!recording || !change.affects(packages, user) ||
                        mediaProvider in packages)) continue
                if (!isMounterActiveForUid(uid)) {
                    if (redirect) incomplete = true
                    continue
                }
                if (!redirect && uid.toAppId() < AID_APP_START &&
                    PackageInfoMapper.getPackageName(uid, info.processName) !in packages) continue
                when (val sample = ProcessSample.read(info.pid, uid)) {
                    ProcessSample.Excluded -> continue
                    ProcessSample.Unavailable -> incomplete = true
                    is ProcessSample.Live -> targets[sample.key] =
                        MountTarget(info, sample.key, change, recording, redirect)
                }
            }
            return targets
        }
        return batch.reconcile(
            current = { VfsRuntimePolicy.recordingChange() === change },
            enumerate = ::enumerate,
            inspect = MountTarget::inspect,
            verify = { mounter.verify(it, change) },
            incomplete = { incomplete },
        ) { target ->
            val uid = target.key.uid
            if (!isMounterActiveForUid(uid)) return@reconcile Result.RETRY
            if (!target.redirect) {
                // AMS 的 pkgList 可能包含宿主加载的其他包，不据此扩大记录权限。
                val owners = SystemService.getPackagesForUidNoThrow(uid)
                if (owners.isEmpty() || target.info.pkgList.any { it !in owners }) return@reconcile Result.RETRY
            }
            mounter.reconcileOne(target.info, target.key, change)
        }
    }

    fun remountForPackages(packageNames: Array<String>) {
        mounter.forProcList(getRunningAppProcesses(packageNames), false, true)
    }

    private fun getRunningAppProcesses(packageNames: Iterable<String>): List<ActivityManager.RunningAppProcessInfo> =
        SystemService.getRunningAppProcessesNoThrow().filter { procInfo ->
            !procInfo.uid.isIsolatedUid() &&
                isMounterActiveForUid(procInfo.uid) && procInfo.pkgList.any { packageNames.contains(it) }
        }

    fun remountAll() {
        mounter.forProcListAsync(
            getRunningAppProcesses(VfsRuntimePolicy.getStorageRedirectPackages()),
            false,
            true,
        )
    }

    fun remountAllWithCheck() {
        mounter.forProcListAsync(
            getRunningAppProcesses(VfsRuntimePolicy.getStorageRedirectPackages()),
            true,
            true,
        )
    }

    fun recordAll() {
        mounter.forProcListAsync(
            getRunningAppProcesses(VfsRuntimePolicy.getStorageRedirectPackages()),
            true,
            false,
        )
    }

    fun isFuseBpfEnabled(): Boolean = mounter.isFuseBpfEnabled

    internal fun getStartUpAwarePids(packageName: String): Set<ProcessKey> = mounter.getRecordedPids(packageName)

    internal fun getAllStartUpAwarePids(): Set<ProcessKey> = mounter.getAllRecordedPids()

    internal fun getMountFailedPids(): Set<ProcessKey> = mounter.getMountFailedPids()

    internal fun getPreparationFailures(): Set<ProcessKey> = mounter.getPreparationFailures()

    fun getMountedPackages(): Set<String> = mounter.getMountedPackages()

    fun getTotalMountAttempts(): Int = mounter.getTotalAttempts()

    fun getMountFailureCount(): Int = mounter.getFailureCount()

    fun getGateRefusalCount(): Int = mounter.getGateRefusalCount()

    /**
     * 心跳重收敛：取出到期失败包，经正常 remount 链（新鲜 procList +
     * 选择策略 + 隔离过滤 + 身份门）重投，不直调单 pid 挂载。
     */
    fun requeueFailedMounts() {
        val due = mounter.consumeDueFailedPackages()
        if (due.isEmpty()) return
        Log.i("MC_REDIRECT", "[Observer] heartbeat requeue packages=$due")
        mounter.forProcListAsync(
            getRunningAppProcesses(due.map { it.first }).filter { info ->
                info.pkgList.any { (it to info.uid.toUserId()) in due }
            },
            true,
            true,
        )
    }

    fun getMountedDirs(): List<String> = mounter.getMountedDirs()

    internal fun withMountedDirs(action: (Set<String>?) -> Unit) = mounter.withMountedDirs(action)

    fun getLastMountFailure(): Mounter.MountFailure? = mounter.getLastMountFailure()

    /** 最近一次挂载失败对应的统一错误码（ErrorCodes 注册表），无失败时为空串。 */
    fun getLastMountErrorCode(): String = mounter.getLastMountErrorCode()

    fun resetAllMounts() {
        mounter.resetAllMounts()
    }

    @CallSuper
    override fun onDestroy() {
        super.onDestroy()
        mounter.onDestroy()
    }
}
