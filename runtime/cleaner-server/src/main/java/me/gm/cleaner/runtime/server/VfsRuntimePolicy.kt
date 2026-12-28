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

    // 刷新可能来自多个入口，只在挂载协调完成后推进已处理的记录策略。
    private val recordingChanges = RecordingMountChanges()

    @Synchronized
    internal fun recordingChange() = recordingChanges.pending()

    @Synchronized
    internal fun acknowledgeRecording(change: RecordingMountChanges.Change) =
        recordingChanges.acknowledge(change)

    @Volatile
    private var platformCapabilities: PlatformCapabilities? = null

    @Synchronized
    fun stopPolicy(): RedirectPolicySnapshot =
        RuntimePolicyProjector.projectStopped().also { policySnapshot = it }

    fun updateCapabilities(capabilities: PlatformCapabilities) {
        platformCapabilities = capabilities
    }

    @Synchronized
    @JvmOverloads
    fun refreshPolicy(userIds: List<Int> = SystemService.getUserIdsNoThrow()): RedirectPolicySnapshot {
        val projected = RuntimePolicyProjector.project(userIds)
        val previous = policySnapshot?.behavior
        val snapshot = if (!projected.behavior.behaviorTrusted &&
            previous != null && previous.behaviorTrusted && previous.behaviorRevision.isNotEmpty()
        ) projected.copy(behavior = previous) else projected
        return install(snapshot)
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
        recordingChanges.install(snapshot.behavior)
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

    fun shouldRecordExternalAppSpecificStorage(packageName: String): Boolean =
        currentPolicy().behavior.shouldRecordExternal(packageName)

    fun isFuseBpfEnabled(): Boolean =
        currentCapabilities().isFuseBpfEnabled

    fun shouldMountForAllPackages(): Boolean =
        !isFuseBpfEnabled() && currentPolicy().behavior.recordExternalAppSpecificStorage
}
