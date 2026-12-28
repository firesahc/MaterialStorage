package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy

/** 在 VfsRuntimePolicy 的同步边界下消费。范围按进程所有包的记录需求并集计算。 */
internal class RecordingMountChanges {
    class Change(
        private val before: RuntimeBehaviorPolicy,
        private val after: RuntimeBehaviorPolicy,
        private val superseded: Boolean = false,
        private val mountedUsers: Set<Int> = emptySet(),
    ) {
        fun withActiveUser(userId: Int) = Change(before, after, superseded, mountedUsers + userId)

        fun needsRecording(packages: Array<String>, userId: Int): Boolean =
            packages.any { after.shouldRecordExternal(it, userId) }

        fun affects(packages: Array<String>, userId: Int): Boolean =
            superseded || userId in mountedUsers || packages.any { before.shouldRecordExternal(it, userId) } !=
                needsRecording(packages, userId)
    }

    private var installed: RuntimeBehaviorPolicy? = null
    private var pending: Change? = null

    fun install(next: RuntimeBehaviorPolicy) {
        val previous = installed
        installed = next
        if (previous == null) return
        val enabled = next.behaviorTrusted && next.recordExternalAppSpecificStorage
        val wasEnabled = previous.behaviorTrusted && previous.recordExternalAppSpecificStorage
        if (enabled != wasEnabled ||
            enabled && (previous.recordingExcludedPackages != next.recordingExcludedPackages ||
                previous.externalRecordingMode != next.externalRecordingMode ||
                when (next.externalRecordingMode) {
                    "custom" -> previous.externalRecordingPackages != next.externalRecordingPackages
                    "balanced" -> previous.redirectUsers != next.redirectUsers
                    else -> false
                })
        ) {
            // 在旧轮已有部分进程切换时，不能用初态和终态相等来取消校验。
            pending = Change(previous, next, pending != null)
        }
    }

    // 服务启动或重新挂卷时，不能单靠配置差异判断进程当前的挂载视图。
    fun recheckUser(userId: Int) {
        val current = installed ?: return
        pending = (pending ?: Change(current, current)).withActiveUser(userId)
    }

    fun pending(): Change? = pending

    fun acknowledge(change: Change) {
        if (pending === change) pending = null
    }
}
