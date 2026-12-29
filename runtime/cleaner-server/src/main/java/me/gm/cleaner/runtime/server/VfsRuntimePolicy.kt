package me.gm.cleaner.runtime.server

import api.SystemService
import me.gm.cleaner.core.storage.redirect.domain.MountPlanDeriver
import me.gm.cleaner.core.storage.redirect.domain.PlatformCapabilities
import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RuntimeMountPlan

/**
 * VFS 层运行态策略视图。
 *
 * VFS/Mounter 只通过这里消费策略快照和平台能力，避免继续把
 * ServicePreferences、系统属性探测散落到 mount 热路径中。
 * 记录语义由 [RuntimeBehaviorPolicy] 决定，这里只做视图委托。
 */
object VfsRuntimePolicy {
    @Volatile
    private var policySnapshot: RedirectPolicySnapshot? = null

    // 刷新可能来自多个入口，只在挂载协调完成后确认记录与重定向任务。
    private val recordingChanges = RecordingMountChanges()

    // 仅供心跳判断是否唤醒，执行前必须经 recordingChange 取得已安装的完整任务。
    internal fun peekRecordingChange() = recordingChanges.pending()

    @Synchronized
    internal fun recordingChange() = recordingChanges.pending()

    @Synchronized
    internal fun recheckRecordingUser(userId: Int) = recordingChanges.recheckUser(userId)

    @Synchronized
    internal fun acknowledgeRecording(change: RecordingMountChanges.Change) =
        recordingChanges.acknowledge(change)

    @Volatile
    private var platformCapabilities: PlatformCapabilities? = null

    @Synchronized
    fun stopPolicy(): RedirectPolicySnapshot =
        RuntimePolicyProjector.projectStopped().also {
            recordingChanges.stop()
            policySnapshot = it
        }

    fun updateCapabilities(capabilities: PlatformCapabilities) {
        platformCapabilities = capabilities
    }

    @Synchronized
    @JvmOverloads
    fun refreshPolicy(userIds: List<Int> = SystemService.getUserIdsNoThrow()): RedirectPolicySnapshot {
        // 旧行为包含旧代的有效规则用户，不能拼到新规则上。不可信时暂停记录。
        return install(RuntimePolicyProjector.project(userIds))
    }

    @Synchronized
    fun refreshBehavior(revision: String): RedirectPolicySnapshot? {
        val previous = policySnapshot ?: return null
        val config = try {
            me.gm.cleaner.core.config.ServicePreferences.behaviorStore.read()
        } catch (e: Exception) {
            android.util.Log.e("VfsRuntimePolicy", "Cannot read behavior settings", e)
            return null
        }
        if (revision != config.behaviorRevision) return null
        return install(RuntimePolicyProjector.projectBehavior(previous, config))
    }

    private fun install(snapshot: RedirectPolicySnapshot): RedirectPolicySnapshot {
        recordingChanges.install(snapshot)
        policySnapshot = snapshot
        return snapshot
    }

    fun refreshCapabilities(): PlatformCapabilities {
        val capabilities = PlatformCapabilitiesDetector.detect()
        updateCapabilities(capabilities)
        return capabilities
    }

    fun currentPolicy(): RedirectPolicySnapshot =
        policySnapshot ?: synchronized(this) { policySnapshot ?: refreshPolicy() }

    fun currentCapabilities(): PlatformCapabilities =
        platformCapabilities ?: refreshCapabilities()

    fun getStorageRedirectPackages(): Set<String> =
        currentPolicy().storage.redirectRules.keys

    fun getPackageRuleCount(packageName: String): Int =
        currentPolicy().storage.redirectRules[packageName]
            ?.values
            ?.sumOf { it.size }
            ?: 0

    @JvmOverloads
    fun getMountPlan(
        packageName: String, userId: Int, policy: RedirectPolicySnapshot = currentPolicy(),
    ): RuntimeMountPlan? {
        val rules = policy
            .storage.redirectRules[packageName]
            ?.let { userRules -> userRules[userId] }
            ?: return null
        return MountPlanDeriver.derive(packageName, userId, rules)
    }

    fun getMountTargets(packageName: String, userId: Int): List<String> =
        getMountPlan(packageName, userId)?.targets ?: emptyList()

    fun isFuseBpfEnabled(): Boolean =
        currentCapabilities().isFuseBpfEnabled

    // 仅决定是否也查询无规则包的身份。最终挂载资格始终按用户和包复核。
    fun shouldMountForAllPackages(): Boolean {
        val behavior = currentPolicy().behavior
        return !isFuseBpfEnabled() && behavior.behaviorTrusted &&
            behavior.recordExternalAppSpecificStorage && behavior.externalRecordingMode != "balanced"
    }
}
