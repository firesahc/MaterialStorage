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
import me.gm.cleaner.runtime.server.vfs.mount.RecordingView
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
        change: RecordingMountChanges.Change, redirects: Set<String>, mediaProvider: String
    ): Boolean {
        val running = SystemService.getRunningAppProcesses()
        if (running.isEmpty()) return false
        var complete = true
        for (info in running.distinctBy { it.pid }) {
            if (info.uid.isIsolatedUid() || !isMounterActiveForUid(info.uid)) continue
            val packages = info.pkgList ?: continue
            val redirect = packages.any { it in redirects }
            if (!redirect && (!change.affects(packages, info.uid.toUserId()) || mediaProvider in packages ||
                    info.pid == android.os.Process.myPid() || info.processName == "system" ||
                    info.processName == "system_server" || packages.isEmpty())) continue
            if (!redirect && info.uid.toAppId() < AID_APP_START &&
                PackageInfoMapper.getPackageName(info.uid, info.processName) !in packages) continue
            if (VfsRuntimePolicy.recordingChange() !== change) return false
            if (!reconcileOne(info, change, redirect)) {
                complete = false
                Log.w("MC_REDIRECT", "Recording mount pending pid=${info.pid} uid=${info.uid}")
            }
        }
        return complete
    }

    private fun reconcileOne(info: RunningAppProcessInfo, change: RecordingMountChanges.Change,
                             redirect: Boolean): Boolean {
        val (pid, uid) = info.pid to info.uid
        val sample = ProcessSample.read(pid, uid)
        if (sample !is ProcessSample.Live) return sample == ProcessSample.Excluded
        val user = uid.toUserId()
        val expected = if (change.needsRecording(info.pkgList, user)) RecordingView.FUSE
                       else RecordingView.DIRECT
        val before = RecordingView.read(pid, user)
        if (!redirect && (before == expected || before == RecordingView.SYSTEM_FUSE)) {
            return sample.stillCurrent(ProcessSample.read(pid, uid))
        }
        // 不对无法识别的专属目录视图执行盲目重挂。配置的规则仍由既有事务处理。
        if (!redirect && before == RecordingView.UNKNOWN) return false
        // AMS 的 pkgList 还可能包含宿主加载的其他包。只有 UID 所属包可授权记录挂载。
        if (!redirect) {
            val owners = SystemService.getPackagesForUidNoThrow(uid)
            if (owners.isEmpty() || info.pkgList.any { it !in owners }) return false
        }
        if (!isMounterActiveForUid(uid) || VfsRuntimePolicy.recordingChange() !== change) return false
        val success = mounter.reconcileOne(info, sample.key)
        val after = RecordingView.read(pid, user)
        val current = ProcessSample.read(pid, uid)
        return current.invalidates(sample.key) ||
                (success && current == sample && (after == expected || after == RecordingView.SYSTEM_FUSE))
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
            getRunningAppProcesses(due),
            false,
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
