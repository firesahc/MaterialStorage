package me.gm.cleaner.runtime.server.vfs.mount

import android.app.ActivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.ArrayMap
import android.util.ArraySet
import android.util.Log
import androidx.core.os.postDelayed
import com.google.common.collect.Multimaps
import com.google.common.collect.SetMultimap
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.common.err.ErrorCodes
import me.gm.cleaner.core.common.err.ErrorEvent
import me.gm.cleaner.core.common.err.ErrorLogThrottle
import me.gm.cleaner.runtime.server.orchestrator.ServerErrorJournal
import api.SystemService
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.process.ProcessKey
import me.gm.cleaner.runtime.server.process.ProcessSample
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private typealias VerifiedProcess = Pair<ActivityManager.RunningAppProcessInfo, ProcessKey>

/** 仅撤销指定进程实例，返回不再有任何实例使用目录的包。由 Mounter 在锁内调用。 */
internal fun SetMultimap<String, ProcessKey>.removeInstance(key: ProcessKey): List<String> =
    keySet().toList().filter { pkg -> remove(pkg, key) && !containsKey(pkg) }

class Mounter {
    private val thread: HandlerThread = HandlerThread("Mounter").apply { start() }
    private val handler: Handler = Handler(thread.looper)
    private val lock: Any = Object()

    private val pidRecords: SetMultimap<String, ProcessKey> =
        Multimaps.newSetMultimap(ArrayMap()) { ArraySet() }
    private val mountFailedPids: MutableSet<ProcessKey> = mutableSetOf()
    private val mkdirRecords: SetMultimap<String, String> =
        Multimaps.newSetMultimap(ArrayMap()) { ArraySet() }

    private val pendingExitChecks = mutableSetOf<ProcessKey>()
    private var validationPending = false

    /** mount 尝试总次数（含重试），用于 collectStatus metrics */
    val totalAttempts: AtomicInteger = AtomicInteger(0)
    /** mount 失败总次数（含重试耗尽），用于 collectStatus metrics */
    val failureCount: AtomicInteger = AtomicInteger(0)
    /**
     * 目标门拒绝次数：目标 pid 已消失/被复用，或身份已变化，拒绝挂载。
     * 门拒是安全机制正常工作，不是失败，单独计数，不进 failureCount、
     * mountFailedPids 与 lastMountFailure。
     */
    val gateRefusalCount: AtomicInteger = AtomicInteger(0)
    /** 每 pid 重试计数，达到 MAX_MOUNT_RETRIES 后放弃 */
    private class Retry(val attempt: Int)
    private val mountRetryCount = mutableMapOf<ProcessKey, Retry>()
    /**
     * 重投候选（包 + 用户复合键，内容哈希锚定）：无 pid 级状态。
     * 即时重试耗尽后，心跳按冷却经正常 remount 链重投；
     * 计划内容一变旧条目失配作废；take 语义（取出即删，无残留可漏）。
     */
    private val failedPackages = mutableMapOf<Pair<String, Int>, FailedPackage>()
    private var lastMountFailure: MountFailure? = null

    /**
     * 错误日志节流：同一错误码 30 秒内只完整输出一次，
     * 防止挂载风暴（如 EBUSY 循环）刷屏掩盖其他层故障信号。
     */
    private val errorLogThrottle = ErrorLogThrottle()

    private val unavailableSamples = AtomicInteger()

    private fun reportUnavailable() {
        val count = unavailableSamples.incrementAndGet()
        if (count == 1 || count % 100 == 0) {
            Log.w("MC_REDIRECT", "[Mounter] process identity unavailable, skipped=$count")
        }
    }

    fun mountForAllPackages(): Boolean =
        VfsRuntimePolicy.shouldMountForAllPackages()

    fun bindMountAsync(packageName: String, pid: Int, uid: Int) {
        // 入队时锚定进程代次，不能让排队期间复用 PID 的同 UID 进程接收旧请求。
        val raw = RuntimeFileUtils.processIdentity(pid)
        if (raw[0] < 0) {
            if (raw[0] == -1L) reportUnavailable() else gateRefusalCount.incrementAndGet()
            return
        }
        val start = raw[1]
        handler.post {
            synchronized(lock) {
                bindMountLocked(packageName, ProcessKey(pid, uid, start), awaitApp = true)
            }
        }
    }

    fun bindMount(packageName: String, pid: Int, uid: Int): Boolean = synchronized(lock) {
        val sample = ProcessSample.read(pid, uid, awaitApp = true)
        sample is ProcessSample.Live && bindMountLocked(packageName, sample.key)
    }

    internal val isFuseBpfEnabled: Boolean
        get() = VfsRuntimePolicy.isFuseBpfEnabled()

    private fun bindMountLocked(packageName: String, key: ProcessKey, awaitApp: Boolean = false): Boolean {
        val (pid, uid, start) = key
        val sample = ProcessSample.read(pid, uid, awaitApp)
        if (sample !is ProcessSample.Live || sample.key != key) {
            if (sample.invalidates(key)) {
                gateRefusalCount.incrementAndGet()
                forgetLocked(key)
            } else {
                // 临时读取故障保留登记，沿用有界重试。
                scheduleMountRetryLocked(packageName, key)
            }
            return false
        }
        dropPreviousGenerationLocked(key)
        totalAttempts.incrementAndGet()
        // 代际标注：使 mount 与 FUSE apply（同代际快照）可在日志中直接配对。
        val policyGeneration = VfsRuntimePolicy.currentPolicy().generation
        Log.i("MC_REDIRECT", "[Mounter] bindMountLocked pkg=$packageName pid=$pid uid=$uid " +
                "attempt=${totalAttempts.get()} gen=$policyGeneration")
        val userId = uid.toUserId()
        val recordExternalAppSpecificStorage =
            VfsRuntimePolicy.shouldRecordExternalAppSpecificStorage(packageName)
        val plan = VfsRuntimePolicy.getMountPlan(packageName, userId)
        // 执行时刻计划内容哈希：失败登记用同一快照，无采样竞态；
        // 空计划（无规则）无收敛对象，记 null 使失败不建条目。
        val planHash: Int? = plan?.takeIf { !it.isEmpty() }
            ?.let { it.sources.zip(it.targets).hashCode() }

        if (plan == null || plan.isEmpty()) {
            val result = RuntimeFileUtils.bind_mount_result(
                pid, uid,
                !isFuseBpfEnabled && recordExternalAppSpecificStorage, false,
                emptyArray(), emptyArray(), start
            )
            Log.i("MC_REDIRECT", "[Mounter] bindMount result=${result.success} " +
                    "pkg=$packageName pid=$pid detail=${result.reason}")
            return handleBindMountResultLocked(packageName, key, result, planHash)
        }

        pidRecords.put(packageName, key)
        if (!mkdirRecords.containsKey(packageName)) {
            val mkdirRecord = mutableSetOf<String>()
            plan.mkdirList.forEach { record(mkdirRecord, it) }
            if (RuntimeFileUtils.auto_prepare_dirs(mkdirRecord.toTypedArray(), uid)) {
                mkdirRecords.putAll(packageName, mkdirRecord)
            }
        }
        val result = RuntimeFileUtils.bind_mount_result(
            pid, uid,
            !isFuseBpfEnabled && recordExternalAppSpecificStorage, isFuseBpfEnabled,
            plan.sources.toTypedArray(), plan.targets.toTypedArray(), start
        )
        Log.i("MC_REDIRECT", "[Mounter] bindMount result=${result.success} pkg=$packageName " +
                "pid=$pid sources=${plan.sources} targets=${plan.targets} detail=${result.reason}")
        // Issue #3：fuse_bypass 只是 FUSE 私有目录拦截优化，失败时降级为无 bypass
        // 再试一次，不记失败、不调度 pid 重试。回滚已保证 namespace 干净，
        // 且 fuseBypass=false 时 native 直接跳过 bypass 块，不会二次触发。
        val effective = if (MountFailureRetryPolicy.shouldFallbackWithoutBypass(
                result.stage, result.namespaceDirty,
                result.targetTerminated, isFuseBpfEnabled)) {
            Log.w("MC_REDIRECT", "[Mounter] fuse bypass failed (${result.reason}), " +
                    "degraded retry without bypass pkg=$packageName pid=$pid")
            recordBypassSkippedLocked(packageName, pid, uid, result)
            val fallback = RuntimeFileUtils.bind_mount_result(
                pid, uid,
                !isFuseBpfEnabled && recordExternalAppSpecificStorage, false,
                plan.sources.toTypedArray(), plan.targets.toTypedArray(), start
            )
            Log.i("MC_REDIRECT", "[Mounter] degraded retry result=${fallback.success} " +
                    "pkg=$packageName pid=$pid detail=${fallback.reason}")
            fallback
        } else {
            result
        }
        return handleBindMountResultLocked(packageName, key, effective, planHash)
    }

    private fun handleBindMountResultLocked(
        packageName: String,
        key: ProcessKey,
        result: RuntimeFileUtils.BindMountResult,
        planHash: Int?,
    ): Boolean {
        val (pid, uid) = key
        val packageUser = packageName to uid.toUserId()
        if (result.success) {
            // 成功不终结长期条目：条目只由 take 终结。
            // process 粒度的成功不得清 package/user 粒度的 obligation。
            mountFailedPids.remove(key)
            mountRetryCount.remove(key)
            return true
        }
        if (MountFailureRetryPolicy.isExpectedTargetDisappearance(
                result.stage,
                result.namespaceDirty,
            )) {
            // 仅确认的目标退出(target_gone)或身份不匹配(target_identity)在干净
            // namespace 下视为生命周期结果；读取/解析错误走下方常规分类。
            // 脏 namespace 不走此分支，必须保留下方 fail-closed 安全处置。
            // 且不留任何失败痕迹（失败集合残留会让 VFS 永久 DEGRADED）。
            gateRefusalCount.incrementAndGet()
            forgetLocked(key)
            Log.i(
                "MC_REDIRECT",
                "[Mounter] target gate refused pkg=$packageName pid=$pid uid=$uid " +
                    "stage=${result.stage} detail=${result.reason}",
            )
            return false
        }
        mountFailedPids.add(key)
        failureCount.incrementAndGet()

        // 处置分类：污染 / 永久失败 / 可重试失败 三分支。
        val disposition = MountFailureRetryPolicy.classify(
            stage = result.stage,
            errno = result.errno,
            namespaceDirty = result.namespaceDirty,
            targetTerminated = result.targetTerminated,
        )
        // 永久失败与空计划不建条目（重投必然复现或无收敛对象；
        // 配置修正后计划内容变化，下次失败自然建新条目）。
        if (planHash != null && disposition.retryable) {
            failedPackages[packageUser] = FailedPackage(
                // 单调时钟：NTP/用户改时间不得拉长或 Judas 冷却。
                lastFailedAtMs = SystemClock.elapsedRealtime(),
                failedPlanHash = planHash,
            )
        }
        val safetyStop = if (disposition.forceStopTargetPackage) {
            // namespace 已污染且 native 未能终止目标：由 server 补充强停，
            // 防止应用继续运行在脏挂载视图上产生不可预期的文件访问。
            val userId = uid.toUserId()
            val stopped = SystemService.forceStopPackageNoThrow(packageName, userId)
            if (stopped) {
                Log.w("MC_REDIRECT", "[Mounter] safety stop applied pkg=$packageName pid=$pid")
            } else {
                Log.e("MC_REDIRECT", "[Mounter] safety stop FAILED pkg=$packageName pid=$pid")
            }
            stopped
        } else {
            false
        }

        recordMountFailureLocked(packageName, pid, uid, result, disposition, safetyStop)
        lastMountFailure = MountFailure(
            timeMillis = System.currentTimeMillis(),
            packageName = packageName,
            pid = pid,
            uid = uid,
            reason = result.reason,
            stage = result.stage,
            errno = result.errno,
            failedIndex = result.failedIndex,
            source = result.source,
            target = result.target,
            phaseName = result.phaseName,
            namespaceDirty = result.namespaceDirty,
            retryable = disposition.retryable,
            targetTerminated = result.targetTerminated,
            forceStopAttempted = disposition.forceStopTargetPackage,
            forceStopSucceeded = safetyStop,
        )
        if (disposition.retryable) {
            scheduleMountRetryLocked(packageName, key)
        } else {
            mountRetryCount.remove(key)
            Log.w(
                "MC_REDIRECT",
                "[Mounter] permanent mount failure, no retry pkg=$packageName " +
                        "stage=${result.stage} dirty=${result.namespaceDirty}"
            )
        }
        return false
    }

    /**
     * 将 native 挂载失败结果归一化为 [ErrorEvent]：
     * 结构化字段（stage→错误码映射）保证机器可读，规则坐标仅入事件与诊断包。
     */
    private fun recordMountFailureLocked(
        packageName: String,
        pid: Int,
        uid: Int,
        result: RuntimeFileUtils.BindMountResult,
        disposition: MountFailureDisposition,
        forceStopSucceeded: Boolean,
    ) {
        // 错误码优先级：污染处置 > 身份复核 > 阶段映射。
        val code = when {
            result.namespaceDirty && disposition.forceStopTargetPackage ->
                ErrorCodes.MOUNT_SAFETY_STOP
            // 未收到 RESULT 时按最后进度保守处置，不能据此声称子进程执行过回滚。
            result.stage == "baseline_recovery_failed" -> ErrorCodes.MOUNT_ROLLBACK_FAILED
            result.stage == "target_identity" -> ErrorCodes.MOUNT_IDENTITY_MISMATCH
            else -> mountErrorCodeForStage(result.stage)
        }
        val event = ErrorEvent(
            code = code,
            errno = result.errno,
            subject = "$packageName/pid:$pid",
            pathDigest = if (result.failedIndex >= 0) {
                // 规则坐标以索引形式进入事件；明文路径保留在 MountFailure 供诊断包使用。
                "rule#${result.failedIndex}"
            } else {
                null
            },
            atElapsed = SystemClock.elapsedRealtime(),
            detail = buildString {
                append("stage=").append(result.stage)
                if (result.phase >= 0) append(" phase=").append(result.phaseName)
                if (result.namespaceDirty) append(" dirty=true")
                result.transactionEvidence.forEach { append(' ').append(it) }
                if (disposition.forceStopTargetPackage) {
                    append(" safetyStop=").append(if (forceStopSucceeded) "ok" else "failed")
                }
                if (!disposition.retryable && !result.namespaceDirty) append(" permanent=true")
                if (result.error.isNotBlank()) append(" os=").append(result.error)
            },
        )
        if (errorLogThrottle.tryAcquire(event.code, event.atElapsed)) {
            Log.w("MC_REDIRECT", "[Mounter] mount failed pkg=$packageName ${event.toCompactString()}")
        }
        ServerErrorJournal.record(event)
    }

    /**
     * 记录 bypass 降级事件（Issue #3）：仅可观测，不计入 failureCount、
     * mountRetryCount 与 lastMountFailure，降级不是失败。
     */
    private fun recordBypassSkippedLocked(
        packageName: String,
        pid: Int,
        uid: Int,
        result: RuntimeFileUtils.BindMountResult,
    ) {
        val event = ErrorEvent(
            code = ErrorCodes.MOUNT_BYPASS_SKIPPED,
            errno = result.errno,
            subject = "$packageName/pid:$pid",
            atElapsed = SystemClock.elapsedRealtime(),
            detail = buildString {
                append("stage=").append(result.stage)
                if (result.phase >= 0) append(" phase=").append(result.phaseName)
                if (result.error.isNotBlank()) append(" os=").append(result.error)
            },
        )
        if (errorLogThrottle.tryAcquire(event.code, event.atElapsed)) {
            Log.w("MC_REDIRECT", "[Mounter] bypass skipped pkg=$packageName ${event.toCompactString()}")
        }
        ServerErrorJournal.record(event)
    }

    /**
     * 调度 mount 失败后的退避重试。
     *
     * 延迟策略：2s → 5s → 15s，达到 [MAX_MOUNT_RETRIES] 后放弃。
     * 使用现有的 Mounter HandlerThread，不增加新线程。
     */
    private fun scheduleMountRetryLocked(packageName: String, key: ProcessKey) {
        val pid = key.pid
        val attempt = mountRetryCount[key]?.attempt ?: 0
        if (attempt >= MAX_MOUNT_RETRIES) {
            mountRetryCount.remove(key)
            Log.w("MC_REDIRECT", "[Mounter] mount retry exhausted for pid=$pid pkg=$packageName")
            return
        }
        val ticket = Retry(attempt + 1)
        mountRetryCount[key] = ticket
        val delay = RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.size - 1)]
        Log.i("MC_REDIRECT", "[Mounter] scheduling mount retry #${attempt + 1} for pid=$pid " +
                "pkg=$packageName in ${delay}ms")
        handler.postDelayed(delay) {
            synchronized(lock) {
                if (mountRetryCount[key] === ticket) bindMountLocked(packageName, key)
            }
        }
    }

    private fun dropPreviousGenerationLocked(key: ProcessKey) {
        // 同一 PID 的旧启动、失败和未执行重试均不能转移给新实例。
        (pidRecords.values().asSequence() + mountFailedPids.asSequence() + mountRetryCount.keys.asSequence())
            .filter { it.pid == key.pid && it != key }.toSet().forEach(::forgetLocked)
    }

    private fun forgetLocked(key: ProcessKey) {
        pendingExitChecks.remove(key)
        mountFailedPids.remove(key)
        mountRetryCount.remove(key)
        pidRecords.removeInstance(key).forEach(::removeMountDirsLocked)
    }

    private fun record(mkdirRecord: MutableSet<String>, dir: String) {
        if (RuntimeFileUtils.childOf(RuntimeFileUtils.externalStorageDirParent, dir)) {
            mkdirRecord.add(dir)
            val parent = File(dir).parent ?: return
            record(mkdirRecord, parent)
        }
    }

    fun forProcListAsync(
        procList: List<ActivityManager.RunningAppProcessInfo>,
        checkMountState: Boolean,
        remount: Boolean
    ) {
        val candidates = sampleProcesses(procList)
        handler.post { processVerified(candidates, checkMountState, remount) }
    }

    private fun sampleProcesses(processes: List<ActivityManager.RunningAppProcessInfo>) =
        processes.mapNotNull { info ->
            val sample = ProcessSample.read(info.pid, info.uid)
            if (sample == ProcessSample.Unavailable) reportUnavailable()
            (sample as? ProcessSample.Live)?.let { info to it.key }
        }

    fun forProcList(
        procList: List<ActivityManager.RunningAppProcessInfo>,
        checkMountState: Boolean,
        remount: Boolean
    ) = processVerified(sampleProcesses(procList), checkMountState, remount)

    private fun processVerified(
        processes: List<VerifiedProcess>, checkMountState: Boolean, remount: Boolean
    ) = synchronized(lock) {
        val targets = if (checkMountState) checkAndRecordLocked(processes) else processes
        if (remount) remountLocked(targets)
    }

    private fun checkAndRecordLocked(procList: List<VerifiedProcess>): List<VerifiedProcess> {
        val remountPackages = mutableSetOf<Pair<String, Int>>()
        for ((procInfo, key) in procList) {
            if (ProcessSample.read(key.pid, key.uid) != ProcessSample.Live(key)) continue
            procInfo.pkgList.forEach { packageName ->
                val plan = VfsRuntimePolicy.getMountPlan(
                    packageName,
                    procInfo.uid.toUserId(),
                ) ?: return@forEach
                val targets = plan.targets
                val mountedIndices =
                    RuntimeFileUtils.check_mounts(procInfo.pid, targets.toTypedArray())
                if (mountedIndices == null ||
                    !ProcessSample.Live(key).stillCurrent(ProcessSample.read(key.pid, key.uid))) return@forEach
                if (targets.size == mountedIndices.size && mountedIndices.all { it >= 0 }) {
                    dropPreviousGenerationLocked(key)
                    pidRecords.put(packageName, key)
                    if (!mkdirRecords.containsKey(packageName)) {
                        mkdirRecords.putAll(packageName, plan.mkdirList)
                    }
                } else {
                    remountPackages += packageName to key.uid.toUserId()
                }
            }
        }
        return procList.filter { (info, key) ->
            info.pkgList.any { (it to key.uid.toUserId()) in remountPackages }
        }
    }

    private fun remountLocked(procList: List<VerifiedProcess>) {
        val current = procList.filter { (_, key) ->
            ProcessSample.read(key.pid, key.uid) == ProcessSample.Live(key)
        }
        for ((procInfo, key) in current) {
            dropPreviousGenerationLocked(key)
            procInfo.pkgList.forEach(::removeMountDirsLocked)
        }
        for ((procInfo, key) in current) {
            if (ProcessSample.read(key.pid, key.uid) != ProcessSample.Live(key)) continue
            val userId = procInfo.uid.toUserId()
            // bind_mount 会重建整个进程的 /storage namespace，不能对 pkgList 逐包调用，
            // 否则最后一个未配置包会清除前面已经应用的规则。
            val selection = ProcessMountSelectionPolicy.resolve(
                packageNames = procInfo.pkgList,
                redirectRuleSignature = { packageName ->
                    VfsRuntimePolicy.getMountPlan(packageName, userId)?.let { plan ->
                        plan.sources.zip(plan.targets)
                    }
                },
                shouldUnmountDataRestriction = { packageName ->
                    !isFuseBpfEnabled &&
                            VfsRuntimePolicy
                                .shouldRecordExternalAppSpecificStorage(packageName)
                },
            )
            when (selection) {
                ProcessMountSelectionPolicy.Selection.None -> Unit
                is ProcessMountSelectionPolicy.Selection.Conflict ->
                    handleProcessRuleConflictLocked(procInfo, key, selection.packageNames)
                is ProcessMountSelectionPolicy.Selection.Selected -> {
                    val equivalentPackages = procInfo.pkgList
                        .filter { it != selection.packageName }
                    equivalentPackages.forEach { packageName ->
                        clearProcessPackageStateLocked(packageName, key)
                    }
                    if (bindMountLocked(selection.packageName, key)) {
                        // 等价包与代表包共享同一 namespace，登记相同的 pid 与目录。
                        equivalentPackages.forEach { packageName ->
                            val plan = VfsRuntimePolicy.getMountPlan(packageName, userId)
                                ?: return@forEach
                            pidRecords.put(packageName, key)
                            if (!mkdirRecords.containsKey(packageName)) {
                                mkdirRecords.putAll(packageName, plan.mkdirList)
                            }
                        }
                    }
                }
            }
        }
    }

    /** 清理等价包在该进程上的状态登记；目录登记由统一的 removeMountDirsLocked 管理。 */
    private fun clearProcessPackageStateLocked(packageName: String, key: ProcessKey) {
        pidRecords.remove(packageName, key)
        mountRetryCount.remove(key)
    }

    /**
     * 共享进程内各包挂载签名冲突的显式降级：
     * 拒绝挂载任何一方，执行空规则事务恢复 baseline 清干净现状，
     * 并产出 MOUNT.SHARED.PROCESS_CONFLICT 错误事件供状态卡与诊断包定位。
     */
    private fun handleProcessRuleConflictLocked(
        procInfo: ActivityManager.RunningAppProcessInfo,
        key: ProcessKey,
        conflictingPackages: Set<String>,
    ) {
        procInfo.pkgList.forEach { packageName ->
            pidRecords.remove(packageName, key)
            mountRetryCount.remove(key)
        }
        totalAttempts.incrementAndGet()
        val reset = RuntimeFileUtils.bind_mount_result(
            pid = procInfo.pid,
            uid = procInfo.uid,
            unmountDataRestriction = false,
            fuseBypass = false,
            sources = emptyArray(),
            targets = emptyArray(),
            expectedStart = key.start,
        )
        if (MountFailureRetryPolicy.isExpectedTargetDisappearance(reset.stage, reset.namespaceDirty)) {
            gateRefusalCount.incrementAndGet()
            forgetLocked(key)
            return
        }
        failureCount.incrementAndGet()
        val packageSummary = conflictingPackages.sorted().joinToString(",")
        val resetSummary = if (reset.success) "baseline restored" else "reset=${reset.reason}"
        // P0：空规则 reset 同样可能污染 namespace（reset.namespaceDirty）或失败，
        // 不能只记事件就让进程继续跑在脏视图上。与 mount 失败同策略：脏且未终止则安全停止。
        if (reset.namespaceDirty && !reset.targetTerminated) {
            val userId = procInfo.uid.toUserId()
            conflictingPackages.forEach { pkg ->
                val stopped = SystemService.forceStopPackageNoThrow(pkg, userId)
                if (stopped) {
                    Log.w("MC_REDIRECT", "[Mounter] safety stop applied for conflict dirty pid=${procInfo.pid} pkg=$pkg")
                } else {
                    Log.e("MC_REDIRECT", "[Mounter] safety stop FAILED for conflict dirty pid=${procInfo.pid} pkg=$pkg")
                }
            }
        }
        lastMountFailure = MountFailure(
            timeMillis = System.currentTimeMillis(),
            packageName = packageSummary,
            pid = procInfo.pid,
            uid = procInfo.uid,
            reason = "conflicting shared-process rules; $resetSummary",
            stage = "conflicting_process_rules",
            errno = reset.errno,
        )
        ServerErrorJournal.record(
            ErrorEvent(
                code = ErrorCodes.MOUNT_SHARED_PROCESS_CONFLICT,
                errno = reset.errno,
                subject = "$packageSummary/pid:${procInfo.pid}",
                atElapsed = SystemClock.elapsedRealtime(),
                detail = resetSummary,
            )
        )
        Log.e(
            "MC_REDIRECT",
            "[Mounter] rejected conflicting rules for shared pid=${procInfo.pid} " +
                    "packages=$packageSummary, $resetSummary",
        )
    }

    fun notifyProcessKilled(packageName: String, pid: Int) {
        handler.post {
            synchronized(lock) {
                notifyProcessKilledLocked(packageName, pid)
            }
        }
    }

    private fun notifyProcessKilledLocked(packageName: String, pid: Int) {
        // AM 的 Killing 日志可能早于实际退出，也可能延迟到 PID 已经复用。
        pidRecords[packageName].filterTo(pendingExitChecks) { it.pid == pid }
        mountFailedPids.filterTo(pendingExitChecks) { it.pid == pid }
        if (validationPending || pendingExitChecks.isEmpty()) return
        validationPending = true
        handler.postDelayed(VALIDATE_PID_DELAY_MS) {
            synchronized(lock) {
                validationPending = false
                validatePidRecordsLocked()
            }
        }
    }

    // 仅复核收到退出通知的代次。若系统尚未回收或暂不可读，留待既有重投心跳复查。
    private fun validatePidRecordsLocked() {
        pendingExitChecks.toList().forEach { key ->
            if (ProcessSample.read(key.pid, key.uid).invalidates(key)) forgetLocked(key)
        }
    }

    private fun removeMountDirsLocked(packageName: String) {
        if (!mkdirRecords.containsKey(packageName)) {
            return
        }
        val others = mkdirRecords.asMap()
            .filterKeys { it != packageName }
            .values
            .flatten()
            .toSet()
        val dirs = mkdirRecords[packageName]
            .filter { !others.contains(it) }
            .sortedByDescending { it.length }
        mkdirRecords.removeAll(packageName)
        dirs.forEach { dir ->
            RuntimeFileUtils.rm_dir(dir)
        }
    }

    internal fun getRecordedPids(packageName: String): Set<ProcessKey> = synchronized(lock) {
        pidRecords[packageName].toSet()
    }

    internal fun getAllRecordedPids(): Set<ProcessKey> = synchronized(lock) {
        pidRecords.values().toSet()
    }

    internal fun getMountFailedPids(): Set<ProcessKey> = synchronized(lock) {
        mountFailedPids.toSet()
    }

    fun getMountedPackages(): Set<String> = synchronized(lock) {
        mkdirRecords.keySet().toSet()
    }

    fun getMountedDirs(): List<String> = synchronized(lock) {
        mkdirRecords.values().toList()
    }

    fun resetAllMounts() = synchronized(lock) {
        pidRecords.values().toSet().forEach { key ->
            val (pid, uid, start) = key
            if (ProcessSample.read(pid, uid) != ProcessSample.Live(key)) {
                Log.w("MC_REDIRECT", "[Mounter] skip reset for unverified pid=$pid")
                return@forEach
            }
            val result = RuntimeFileUtils.bind_mount_result(
                pid, uid,
                unmountDataRestriction = false,
                fuseBypass = false,
                sources = emptyArray(),
                targets = emptyArray(),
                expectedStart = start
            )
            if (!result.success) {
                Log.w(
                    "MC_REDIRECT",
                    "[Mounter] reset mount failed pid=$pid detail=${result.reason}"
                )
            }
        }

        mountFailedPids.clear()
        failedPackages.clear()
        mountRetryCount.clear()
        pendingExitChecks.clear()
        pidRecords.clear()
        mkdirRecords.keySet().toList().forEach { removeMountDirsLocked(it) }
    }

    fun getTotalAttempts(): Int = totalAttempts.get()

    fun getFailureCount(): Int = failureCount.get()

    fun getGateRefusalCount(): Int = gateRefusalCount.get()

    fun getLastMountFailure(): MountFailure? = synchronized(lock) {
        lastMountFailure
    }

    /** 最近一次挂载失败对应的统一错误码；无失败时返回空串。 */
    fun getLastMountErrorCode(): String = synchronized(lock) {
        lastMountFailure?.let { mountErrorCodeForStage(it.stage) } ?: ""
    }

    /**
     * 消费失败条目三岔：KEEP（冷却未到，原样保留）、TAKE（到期且哈希一致，
     * 取出去重投）、DISCARD（哈希失配或计划消失，旧条目作废）。
     * 消费按 (package,user) 键，执行按包去重（remount API 本来包级）；
     * 调用方经正常 remount 链重投（新鲜进程表 + 选择策略 + 隔离过滤 + 身份门）。
     */
    fun consumeDueFailedPackages(nowMs: Long = SystemClock.elapsedRealtime()): List<String> =
        synchronized(lock) {
            val takeKeys = mutableListOf<Pair<String, Int>>()
            val discardKeys = mutableListOf<Pair<String, Int>>()
            validatePidRecordsLocked()
            for ((packageUser, failed) in failedPackages) {
                val (packageName, userId) = packageUser
                val currentPlanHash = VfsRuntimePolicy.getMountPlan(packageName, userId)
                    ?.takeIf { !it.isEmpty() }
                    ?.let { it.sources.zip(it.targets).hashCode() }
                if (currentPlanHash == null || currentPlanHash != failed.failedPlanHash) {
                    discardKeys += packageUser
                } else if (MountFailureRetryPolicy.shouldRequeueFailedPackage(
                        nowMs = nowMs,
                        lastFailedAtMs = failed.lastFailedAtMs,
                        failedPlanHash = failed.failedPlanHash,
                        currentPlanHash = currentPlanHash,
                    )
                ) {
                    takeKeys += packageUser
                }
            }
            (discardKeys + takeKeys).forEach { failedPackages.remove(it) }
            takeKeys.map { it.first }.distinct()
        }

    fun onDestroy() {
        thread.quit()
    }

    companion object {
        private const val VALIDATE_PID_DELAY_MS: Long = 500L

        /** mount 失败重试最大次数 */
        private const val MAX_MOUNT_RETRIES = 3

        /** mount 失败重试延迟序列（毫秒）：2s → 5s → 15s */
        private val RETRY_DELAYS_MS = longArrayOf(2000, 5000, 15000)
    }

    /** 心跳重投候选：上次失败时刻 + 失败时计划内容哈希（单调时钟）。 */
    private data class FailedPackage(
        val lastFailedAtMs: Long,
        val failedPlanHash: Int,
    )

    data class MountFailure(
        val timeMillis: Long,
        val packageName: String,
        val pid: Int,
        val uid: Int,
        val reason: String,
        val stage: String = "",
        val errno: Int = 0,
        val failedIndex: Int = -1,
        val source: String = "",
        val target: String = "",
        /** native 事务阶段名，用于快速定位故障环节。 */
        val phaseName: String = "unknown",
        /** 目标命名空间可能残留部分效果。 */
        val namespaceDirty: Boolean = false,
        /** 处置分类：是否值得重试（污染/永久失败为 false）。 */
        val retryable: Boolean = false,
        /** native 侧已终止目标应用。 */
        val targetTerminated: Boolean = false,
        /** server 侧发起过安全停止。 */
        val forceStopAttempted: Boolean = false,
        /** 安全停止是否成功。 */
        val forceStopSucceeded: Boolean = false,
    )
}

/** native 失败阶段到统一错误码的映射。 */
internal fun mountErrorCodeForStage(stage: String): String = when (stage) {
    "invalid_args", "invalid_source", "invalid_target" -> ErrorCodes.MOUNT_ARGS_INVALID
    "wait_zygote" -> ErrorCodes.MOUNT_ZYGOTE_WAIT_TIMEOUT
    "setns" -> ErrorCodes.MOUNT_SETNS_FAILED
    "target_identity" -> ErrorCodes.MOUNT_IDENTITY_MISMATCH
    "unmount_storage", "baseline_recovery_failed" ->
        ErrorCodes.MOUNT_BASELINE_UMOUNT_FAILED
    "remount_storage", "remount_storage_slave", "mount_storage_self",
    "fuse_bypass_data_source", "fuse_bypass_obb_source",
    "fuse_bypass_data_target", "fuse_bypass_obb_target",
    -> ErrorCodes.MOUNT_BASELINE_REMOUNT_FAILED
    "unmount_data_restriction_fuse", "unmount_data_restriction_storage" ->
        ErrorCodes.MOUNT_BASELINE_UMOUNT_FAILED
    "mount_rule" -> ErrorCodes.MOUNT_RULE_FAILED
    "conflicting_process_rules" -> ErrorCodes.MOUNT_SHARED_PROCESS_CONFLICT
    "child_result_timeout", "namespace_transaction_timeout" ->
        ErrorCodes.MOUNT_PROC_TIMEOUT
    "namespace_rollback_failed" -> ErrorCodes.MOUNT_ROLLBACK_FAILED
    else -> ErrorCodes.MOUNT_INTERNAL_FAILED
}
