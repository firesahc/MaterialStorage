package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy

/** 在 VfsRuntimePolicy 的同步边界下消费。范围按进程所有包的记录需求并集计算。 */
internal class RecordingMountChanges {
    class Change(val before: RuntimeBehaviorPolicy, val after: RuntimeBehaviorPolicy,
                 private val superseded: Boolean = false) {
        fun affects(packages: Array<String>): Boolean =
            superseded || packages.any(before::shouldRecordExternal) != packages.any(after::shouldRecordExternal)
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
            enabled && previous.recordingExcludedPackages != next.recordingExcludedPackages
        ) {
            // 在旧轮已有部分进程切换时，不能用初态和终态相等来取消校验。
            pending = Change(previous, next, pending != null)
        }
    }

    fun pending(): Change? = pending

    fun acknowledge(change: Change) {
        if (pending === change) pending = null
    }
}
