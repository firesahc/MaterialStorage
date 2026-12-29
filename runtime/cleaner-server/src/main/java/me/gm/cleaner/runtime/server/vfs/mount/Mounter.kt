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
import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.runtime.server.orchestrator.ServerErrorJournal
import api.SystemService
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.RecordingMountChanges
import me.gm.cleaner.runtime.server.MountReconciliation.Result
import me.gm.cleaner.runtime.server.MountReconciliation.View
import me.gm.cleaner.runtime.server.process.MountTarget
import me.gm.cleaner.runtime.server.process.RecoveredStart
import me.gm.cleaner.runtime.server.process.ProcessKey
import me.gm.cleaner.runtime.server.process.ProcessSample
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
    private val directories = MountDirectories()
    private var shuttingDown = false

    private val exits = ProcessExitChecks(handler, lock, pidRecords, mountFailedPids, ::forgetLocked)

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
    private val failedPackages = FailedMountPackages()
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
        if (!ProcessKey.accepts(pid, uid)) return
        // 入队时锚定进程代次，不能让排队期间复用 PID 的同 UID 进程接收旧请求。
        val raw = RuntimeFileUtils.processIdentity(pid)
        if (raw.size != 2 || (raw[0] >= 0 && raw[1] <= 0)) {
            reportUnavailable()
            return
        }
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

    internal fun recoverAsync(request: RecoveredStart) {
        handler.post {
            request.verify(handler) { verified ->
                if (verified) synchronized(lock) {
                    bindMountLocked(request.packageName, request.key, recovery = request)
                }
            }
        }
    }

    fun bindMount(packageName: String, pid: Int, uid: Int): Boolean = synchronized(lock) {
        if (!ProcessKey.accepts(pid, uid)) return false
        val sample = ProcessSample.read(pid, uid, awaitApp = true)
        sample is ProcessSample.Live && bindMountLocked(packageName, sample.key)
    }

    internal val isFuseBpfEnabled: Boolean
        get() = VfsRuntimePolicy.isFuseBpfEnabled()

    private fun bindMountLocked(
        packageName: String, key: ProcessKey, awaitApp: Boolean = false, recovery: RecoveredStart? = null,
        selectedPolicy: RedirectPolicySnapshot? = null,
        batch: BatchAttempt? = null,
    ): Boolean {
        if (shuttingDown || !key.valid) return false
        val (pid, uid, start) = key
        val sample = ProcessSample.read(pid, uid, awaitApp)
        if (sample !is ProcessSample.Live || sample.key != key) {
            if (sample.invalidates(key)) {
                gateRefusalCount.incrementAndGet()
                forgetLocked(key)
            } else {
                // 临时读取故障保留登记，沿用有界重试。
                if (batch == null) scheduleMountRetryLocked(packageName, key, recovery)
            }
            return false
        }
        val userId = uid.toUserId()
        val policy = selectedPolicy ?: VfsRuntimePolicy.currentPolicy()
        val plan = VfsRuntimePolicy.getMountPlan(packageName, userId, policy)
        val recordViaMount = !isFuseBpfEnabled && policy.behavior.shouldRecordExternal(packageName, userId)
        if (recovery != null && !recovery.userActive()) return false
        // 新启动无需空挂载。主动重挂载仍需空计划，以恢复旧 namespace。
        if ((awaitApp || recovery != null) && plan?.isEmpty() != false && !recordViaMount) return false
        dropPreviousGenerationLocked(key)
        totalAttempts.incrementAndGet()
        // 代际标注：使 mount 与 FUSE apply（同代际快照）可在日志中直接配对。
        val policyGeneration = policy.generation
        Log.i("MC_REDIRECT", "[Mounter] bindMountLocked pkg=$packageName pid=$pid uid=$uid " +
                "attempt=${totalAttempts.get()} gen=$policyGeneration")
        // 执行时刻计划内容哈希：失败登记用同一快照，无采样竞态；
        // 空计划（无规则）无收敛对象，记 null 使失败不建条目。
        val planHash: Int? = plan?.takeIf { !it.isEmpty() }
            ?.let { it.sources.zip(it.targets).hashCode() }

        if (plan == null || plan.isEmpty()) {
            val result = RuntimeFileUtils.bind_mount_result(
                pid, uid,
                recordViaMount, false,
                emptyArray(), emptyArray(), start
            )
            Log.i("MC_REDIRECT", "[Mounter] bindMount result=${result.success} " +
                    "pkg=$packageName pid=$pid detail=${result.reason}")
            if (result.success) {
                // 仅记录的进程也持有可逆覆盖，停止服务时同样需要还原。
                directories.forget(key)
                pidRecords.removeInstance(key)
                if (recordViaMount) pidRecords.put(packageName, key)
            }
            return handleBindMountResultLocked(packageName, key, result, planHash, recovery, batch)
        }

        pidRecords.put(packageName, key)
        val paths = plan.mkdirList.distinct()
        directories.protect(key, paths)
        val prepared = RuntimeFileUtils.auto_prepare_dirs(paths.toTypedArray(), uid)
        directories.prepared(key, prepared)
        if (!prepared) {
            // 尚未进入 namespace 事务。保留旧计划，通过既有失败通道进行有界重试。
            val failure = RuntimeFileUtils.BindMountResult(false, "prepare_dirs", 0, "directory preparation failed")
            return handleBindMountResultLocked(packageName, key, failure, planHash, recovery, batch)
        }
        val result = RuntimeFileUtils.bind_mount_result(
            pid, uid,
            recordViaMount, isFuseBpfEnabled,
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
                recordViaMount, false,
                plan.sources.toTypedArray(), plan.targets.toTypedArray(), start
            )
            Log.i("MC_REDIRECT", "[Mounter] degraded retry result=${fallback.success} " +
                    "pkg=$packageName pid=$pid detail=${fallback.reason}")
            fallback
        } else {
            result
        }
        if (effective.success) {
            directories.replace(key, packageName, paths)
            // 同一次重试也可能由代表包单独执行，保留仍登记在此实例的等价包。
            pidRecords.keySet().filter { it != packageName && pidRecords.containsEntry(it, key) }
                .forEach { alias ->
                    val other = VfsRuntimePolicy.getMountPlan(alias, userId, policy)
                    if (other?.sources == plan.sources && other.targets == plan.targets) {
                        directories.observe(key, alias, paths)
                    } else pidRecords.remove(alias, key)
                }
        }
        return handleBindMountResultLocked(packageName, key, effective, planHash, recovery, batch)
    }

    private fun handleBindMountResultLocked(
        packageName: String,
        key: ProcessKey,
        result: RuntimeFileUtils.BindMountResult,
        planHash: Int?,
        recovery: RecoveredStart?,
        batch: BatchAttempt?,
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
        if (batch == null && planHash != null && disposition.retryable) {
            failedPackages.record(packageUser, SystemClock.elapsedRealtime(), planHash)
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
        if (batch != null) {
            // 协调批次使用同一退避时钟，下一轮重新枚举并确认身份，避免另发 PID 定时器。
            if (!disposition.retryable) batch.result = Result.REJECTED
        } else if (disposition.retryable) {
            scheduleMountRetryLocked(packageName, key, recovery)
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
    private fun scheduleMountRetryLocked(packageName: String, key: ProcessKey, recovery: RecoveredStart?) {
        if (!key.valid) return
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
            fun retry(verified: Boolean) {
                synchronized(lock) {
                    if (mountRetryCount[key] !== ticket) return
                    if (!verified || recovery?.eligible() == false) mountRetryCount.remove(key)
                    else bindMountLocked(packageName, key, recovery = recovery)
                }
            }
            if (recovery == null) retry(true) else recovery.verify(handler, finish = ::retry)
        }
    }

    private fun dropPreviousGenerationLocked(key: ProcessKey) {
        // 同一 PID 的旧启动、失败和未执行重试均不能转移给新实例。
        (pidRecords.values().asSequence() + mountFailedPids.asSequence() + mountRetryCount.keys.asSequence())
            .filter { it.pid == key.pid && it != key }.toSet().forEach(::forgetLocked)
    }

    private fun forgetLocked(key: ProcessKey) {
        exits.remove(key)
        mountFailedPids.remove(key)
        mountRetryCount.remove(key)
        pidRecords.removeInstance(key)
        directories.forget(key)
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
        if (shuttingDown) return@synchronized
        val targets = if (checkMountState) checkAndRecordLocked(processes) else processes
        if (remount) remountLocked(targets)
    }

    private fun checkAndRecordLocked(procList: List<VerifiedProcess>): List<VerifiedProcess> {
        val missing = mutableListOf<VerifiedProcess>()
        val policy = VfsRuntimePolicy.currentPolicy()
        for ((info, key) in procList) {
            val user = key.uid.toUserId()
            val sample = ProcessSample.Live(key)
            if (!sample.stillCurrent(ProcessSample.read(key.pid, key.uid))) continue
            val selection = selectProcessPlan(info.pkgList, user, policy, !isFuseBpfEnabled)
            if (selection is ProcessMountSelectionPolicy.Selection.Conflict) {
                missing += info to key
                continue
            }
            if (selection !is ProcessMountSelectionPolicy.Selection.Selected) continue
            val plan = VfsRuntimePolicy.getMountPlan(selection.packageName, user, policy) ?: continue
            val view = RedirectView.read(key.pid, user, plan.sources.zip(plan.targets))
            if (!sample.stillCurrent(ProcessSample.read(key.pid, key.uid))) continue
            when (view) {
                RedirectView.MATCH -> {
                    dropPreviousGenerationLocked(key)
                    for (pkg in info.pkgList) {
                        pidRecords.put(pkg, key)
                        directories.observe(key, pkg, plan.mkdirList)
                    }
                }
                RedirectView.MISMATCH -> missing += info to key
                RedirectView.UNKNOWN -> Unit
            }
        }
        return missing
    }

    // 等待已取得旧快照的在途事务结束。确认与登记在同一锁内，避免确认后被旧写入覆盖。
    internal fun verify(target: MountTarget, change: RecordingMountChanges.Change): View = synchronized(lock) {
        if (shuttingDown || VfsRuntimePolicy.recordingChange() !== change) return@synchronized View.STALE
        val view = target.inspect()
        if (view != View.MATCH || VfsRuntimePolicy.recordingChange() !== change) return@synchronized view
        val key = target.key
        val user = key.uid.toUserId()
        dropPreviousGenerationLocked(key)
        mountRetryCount.remove(key)
        mountFailedPids.remove(key)
        pidRecords.removeInstance(key)
        directories.forget(key)
        for (pkg in target.info.pkgList) {
            val plan = VfsRuntimePolicy.getMountPlan(pkg, user, change.policy)
            if (plan != null) directories.observe(key, pkg, plan.mkdirList)
            if (plan != null || !isFuseBpfEnabled && change.policy.behavior.shouldRecordExternal(pkg, user)) {
                pidRecords.put(pkg, key)
            }
        }
        view
    }

    private class BatchAttempt(val change: RecordingMountChanges.Change) {
        var result = Result.RETRY
    }

    internal fun reconcileOne(
        info: ActivityManager.RunningAppProcessInfo, key: ProcessKey, change: RecordingMountChanges.Change,
    ): Result = synchronized(lock) {
        if (shuttingDown || VfsRuntimePolicy.recordingChange() !== change) return@synchronized Result.RETRY
        val batch = BatchAttempt(change)
        if (key in remountLocked(listOf(info to key), batch)) Result.APPLIED else batch.result
    }

    private fun remountLocked(
        procList: List<VerifiedProcess>, batch: BatchAttempt? = null,
    ): Set<ProcessKey> {
        val applied = mutableSetOf<ProcessKey>()
        val current = procList.filter { (_, key) ->
            ProcessSample.read(key.pid, key.uid) == ProcessSample.Live(key)
        }
        for ((procInfo, key) in current) {
            if (ProcessSample.read(key.pid, key.uid) != ProcessSample.Live(key)) continue
            dropPreviousGenerationLocked(key)
            val userId = procInfo.uid.toUserId()
            // bind_mount 会重建整个进程的 /storage namespace，不能对 pkgList 逐包调用，
            // 否则最后一个未配置包会清除前面已经应用的规则。
            if (batch != null) {
                if (VfsRuntimePolicy.recordingChange() !== batch.change) continue
                mountRetryCount.remove(key)
            }
            val policy = batch?.change?.policy ?: VfsRuntimePolicy.currentPolicy()
            val selection = selectProcessPlan(procInfo.pkgList, userId, policy, !isFuseBpfEnabled)
            when (selection) {
                ProcessMountSelectionPolicy.Selection.None -> Unit
                is ProcessMountSelectionPolicy.Selection.Conflict -> {
                    handleProcessRuleConflictLocked(procInfo, key, selection.packageNames)
                    batch?.result = Result.REJECTED
                }
                is ProcessMountSelectionPolicy.Selection.Selected -> {
                    val equivalentPackages = procInfo.pkgList
                        .filter { it != selection.packageName }
                    if (bindMountLocked(selection.packageName, key, selectedPolicy = policy, batch = batch)) {
                        applied.add(key)
                        // 等价包与代表包共享同一 namespace，登记相同的 pid 与目录。
                        equivalentPackages.forEach { packageName ->
                            val plan = VfsRuntimePolicy.getMountPlan(packageName, userId, policy)
                                ?: return@forEach
                            pidRecords.put(packageName, key)
                            directories.observe(key, packageName, plan.mkdirList)
                        }
                    }
                }
            }
        }
        return applied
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
        mountRetryCount.remove(key)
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
        if (reset.success) {
            pidRecords.removeInstance(key)
            directories.forget(key)
        }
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

    fun notifyProcessKilled(packageName: String, pid: Int) = exits.schedule(pid, packageName = packageName)

    internal fun recheckExit(pid: Int, uid: Int) = exits.schedule(pid, uid = uid)

    internal fun getRecordedPids(packageName: String): Set<ProcessKey> = synchronized(lock) {
        pidRecords[packageName].toSet()
    }

    internal fun getAllRecordedPids(): Set<ProcessKey> = synchronized(lock) {
        pidRecords.values().toSet()
    }

    internal fun getMountFailedPids(): Set<ProcessKey> = synchronized(lock) {
        mountFailedPids.toSet()
    }

    internal fun getPreparationFailures(): Set<ProcessKey> = synchronized(lock) { directories.failures() }

    fun getMountedPackages(): Set<String> = synchronized(lock) {
        directories.packages()
    }

    fun getMountedDirs(): List<String> = synchronized(lock) {
        directories.paths().toList()
    }

    internal fun withMountedDirs(action: (Set<String>?) -> Unit) = synchronized(lock) {
        action(if (shuttingDown) null else directories.paths())
    }

    fun resetAllMounts() = synchronized(lock) {
        shuttingDown = true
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
        exits.clear()
        pidRecords.clear()
        directories.clear()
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

    fun consumeDueFailedPackages(nowMs: Long = SystemClock.elapsedRealtime()): List<Pair<String, Int>> =
        synchronized(lock) {
            exits.validateLocked()
            failedPackages.takeDue(nowMs) { pkg, user ->
                VfsRuntimePolicy.getMountPlan(pkg, user)?.let { it.sources.zip(it.targets).hashCode() }
            }
        }

    fun onDestroy() {
        thread.quit()
    }

    companion object {
        /** mount 失败重试最大次数 */
        private const val MAX_MOUNT_RETRIES = 3

        /** mount 失败重试延迟序列（毫秒）：2s → 5s → 15s */
        private val RETRY_DELAYS_MS = longArrayOf(2000, 5000, 15000)
    }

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
