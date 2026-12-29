package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy

/** 与策略一起在 VfsRuntimePolicy 的同步边界内安装和确认。 */
internal class RecordingMountChanges {
    /** 对象身份是挂载任务令牌。无关设置重新发布不会重置已有任务的重试次数。 */
    class Change(
        val policy: RedirectPolicySnapshot,
        internal val before: RuntimeBehaviorPolicy? = null,
        internal val superseded: Boolean = false,
        internal val mountedUsers: Set<Int> = emptySet(),
        // 键存在即需核对重定向。新增规则没有旧目标，删除规则没有新计划。
        internal val redirects: Map<Pair<String, Int>, Set<String>> = emptyMap(),
    ) {
        val redirectPackages: Set<String> = redirects.keys.mapTo(linkedSetOf()) { it.first }

        fun redirects(packages: Array<String>, userId: Int): Boolean =
            packages.any { it to userId in redirects }

        fun previousTargets(packages: Array<String>, userId: Int): Set<String> =
            packages.flatMapTo(linkedSetOf()) { redirects[it to userId].orEmpty() }

        fun needsRecording(packages: Array<String>, userId: Int): Boolean =
            packages.any { policy.behavior.shouldRecordExternal(it, userId) }

        fun affects(packages: Array<String>, userId: Int): Boolean =
            superseded || userId in mountedUsers || before != null &&
                packages.any { before.shouldRecordExternal(it, userId) } != needsRecording(packages, userId)
    }

    private var installed: RedirectPolicySnapshot? = null
    @Volatile
    private var pending: Change? = null

    fun install(next: RedirectPolicySnapshot) {
        val previous = installed
        val task = pending
        val recording = previous != null && recordingChanged(previous.behavior, next.behavior)
        val old = previous?.storage?.redirectRules.orEmpty()
        val rules = next.storage.redirectRules
        installed = next
        if (!recording && old == rules) return

        // 对有序规则列表直接比较。同资格换源、变更顺序和重复项都需要新的核验。
        // 继承未完成的旧目标，不继承旧执行计划，防止 X → Y → Z 漏撤部分生效的 Y。
        val redirects = task?.redirects.orEmpty().toMutableMap()
        for (pkg in old.keys + rules.keys) {
            val from = old[pkg].orEmpty()
            val to = rules[pkg].orEmpty()
            for (user in from.keys + to.keys) {
                if (from[user] == to[user]) continue
                val key = pkg to user
                redirects[key] = redirects[key].orEmpty() + from[user].orEmpty().map { it.target }
            }
        }
        pending = Change(
            policy = next,
            before = task?.before ?: previous?.behavior?.takeIf { recording },
            // 记录设置连续变化时，首尾相同也可能有部分进程处于中间状态。
            superseded = task?.superseded == true || recording && task?.before != null,
            mountedUsers = task?.mountedUsers.orEmpty(),
            redirects = redirects,
        )
    }

    private fun recordingChanged(previous: RuntimeBehaviorPolicy, next: RuntimeBehaviorPolicy): Boolean {
        val enabled = next.behaviorTrusted && next.recordExternalAppSpecificStorage
        val wasEnabled = previous.behaviorTrusted && previous.recordExternalAppSpecificStorage
        return enabled != wasEnabled ||
            enabled && (previous.recordingExcludedPackages != next.recordingExcludedPackages ||
                previous.externalRecordingMode != next.externalRecordingMode ||
                when (next.externalRecordingMode) {
                    "custom" -> previous.externalRecordingPackages != next.externalRecordingPackages
                    "balanced" -> previous.redirectUsers != next.redirectUsers
                    else -> false
                })
    }

    // 服务启动或重新挂卷时，不能单靠配置差异判断进程当前的挂载视图。
    fun recheckUser(userId: Int) {
        val current = installed ?: return
        val task = pending
        val redirects = task?.redirects.orEmpty().toMutableMap()
        for ((pkg, users) in current.storage.redirectRules) {
            if (userId in users) redirects.putIfAbsent(pkg to userId, emptySet())
        }
        pending = Change(
            current, task?.before, task?.superseded == true,
            task?.mountedUsers.orEmpty() + userId, redirects,
        )
    }

    fun pending(): Change? = pending

    fun acknowledge(change: Change) {
        if (pending === change) pending = null
    }

    fun stop() {
        installed = null
        pending = null
    }
}
