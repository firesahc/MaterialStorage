package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot
import me.gm.cleaner.runtime.server.VfsRuntimePolicy

internal fun selectProcessPlan(
    packages: Array<String>, user: Int, policy: RedirectPolicySnapshot, recording: Boolean,
) = ProcessMountSelectionPolicy.resolve(
    packageNames = packages,
    redirectRuleSignature = { pkg ->
        VfsRuntimePolicy.getMountPlan(pkg, user, policy)?.let { it.sources.zip(it.targets) }
    },
    shouldUnmountDataRestriction = { recording && policy.behavior.shouldRecordExternal(it, user) },
)

/**
 * 为一个 mount namespace 选择唯一的配置代表。
 *
 * Native bind_mount 每次都会重建整个 /storage，所以同一进程只能执行一次。共享进程内
 * 所有包的有序重定向规则必须一致。记录所需的目录处理按进程取并集，
 * 选取有记录需求的包执行挂载，事件是否记录仍按实际包名判断。
 */
internal object ProcessMountSelectionPolicy {
    sealed interface Selection {
        data class Selected(val packageName: String) : Selection
        data class Conflict(val packageNames: Set<String>) : Selection
        object None : Selection
    }

    fun resolve(
        packageNames: Array<String>,
        redirectRuleSignature: (String) -> List<Pair<String, String>>?,
        shouldUnmountDataRestriction: (String) -> Boolean,
    ): Selection {
        val distinctPackages = packageNames.distinct()
        if (distinctPackages.isEmpty()) return Selection.None

        val first = distinctPackages.first()
        val signature = redirectRuleSignature(first).orEmpty()
        if (distinctPackages.drop(1).any { redirectRuleSignature(it).orEmpty() != signature }) {
            return Selection.Conflict(distinctPackages.toCollection(linkedSetOf()))
        }
        return Selection.Selected(distinctPackages.firstOrNull(shouldUnmountDataRestriction) ?: first)
    }
}
