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

    // 其他策略刷新也可能已投影新名单，保留尚未协调的变化至行为同步入口。
    private val pendingRecordMounts = linkedSetOf<String>()

    @Synchronized
    fun takeRecordMountChanges(): Set<String> = pendingRecordMounts.toSet().also {
        pendingRecordMounts.clear()
    }

    @Synchronized
    fun retryRecordMounts(packages: Set<String>) {
        pendingRecordMounts.addAll(packages)
    }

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
        val previous = policySnapshot?.behavior
        val next = snapshot.behavior
        if (previous != null && (previous.recordExternalAppSpecificStorage || next.recordExternalAppSpecificStorage)) {
            val old = previous.recordingExcludedPackages
            val new = next.recordingExcludedPackages
            pendingRecordMounts += old - new
            pendingRecordMounts += new - old
        }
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
