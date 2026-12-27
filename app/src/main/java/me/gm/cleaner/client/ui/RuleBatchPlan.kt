package me.gm.cleaner.client.ui

import me.gm.cleaner.core.config.ConfigSourceHealth
import me.gm.cleaner.core.config.ConfiguredPolicySnapshot
import me.gm.cleaner.core.config.ConfiguredPolicyStore
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.PolicyStoreResult
import me.gm.cleaner.core.config.normalizePolicyPath
import me.gm.cleaner.core.config.replaceReadOnlyRules
import me.gm.cleaner.core.config.replaceRedirectRules
import org.json.JSONObject

internal typealias MountPairs = List<Pair<String, String>>

internal fun parseMountImport(text: String): Map<String, MountPairs> {
    val json = JSONObject(text)
    return json.keys().asSequence().associateWith { pkg ->
        require(pkg.isNotBlank() && pkg.none { it.isWhitespace() || it.isISOControl() })
        val array = json.getJSONArray(pkg)
        List(array.length()) { index ->
            val pair = array.getJSONArray(index)
            require(pair.length() == 2)
            (pair.get(0) as String) to (pair.get(1) as String)
        }
    }
}

// 与配置存储一致，预览时用绝对规范路径比较，保留规则顺序和重复项。
private fun normalized(path: String) = normalizePolicyPath(path, "preview")

internal enum class RuleChange { ADD, REPLACE, CLEAR, KEEP }

private fun change(before: List<*>, after: List<*>) = when {
    before == after -> RuleChange.KEEP
    before.isEmpty() -> RuleChange.ADD
    after.isEmpty() -> RuleChange.CLEAR
    else -> RuleChange.REPLACE
}

internal fun ConfiguredPolicySnapshot.mountPairs() = redirect.envelope.redirectPolicies.associate {
    it.scope.packageName to it.rules.map { rule -> rule.source to rule.target }
}

/** 单个操作只修改一类规则。展示和写入共享同一份已生成的规则，确认后不重新套用模板。 */
internal class RuleBatchPlan private constructor(
    val changes: Map<String, RuleChange>,
    private val write: (ConfiguredPolicyStore) -> PolicyStoreResult,
) {
    val changedCount = changes.count { it.value != RuleChange.KEEP }

    fun commit(store: ConfiguredPolicyStore) = write(store)

    companion object {
        fun mounts(snapshot: ConfiguredPolicySnapshot, rules: Map<String, MountPairs>): RuleBatchPlan {
            val old = snapshot.mountPairs()
            val next = rules.mapValues { (_, entries) ->
                entries.map { (source, target) -> normalized(source) to normalized(target) }
            }
            val changes = next.mapValues { (pkg, entries) -> change(old[pkg].orEmpty(), entries) }
            return RuleBatchPlan(changes) { store ->
                store.updateRedirect(snapshot.redirect.revision) { original ->
                    next.entries.asSequence().filter { changes[it.key] != RuleChange.KEEP }.fold(original) { policy, (pkg, entries) ->
                        policy.replaceRedirectRules(entries, listOf(pkg))
                    }
                }
            }
        }

        fun readOnly(snapshot: ConfiguredPolicySnapshot, rules: Map<String, List<String>>): RuleBatchPlan {
            val old = snapshot.readOnly.envelope.readOnlyRules.groupBy({ it.scope.packageName }, { it.visiblePath })
            val next = rules.mapValues { (_, entries) -> entries.map(::normalized) }
            val changes = next.mapValues { (pkg, entries) -> change(old[pkg].orEmpty(), entries) }
            // 只读模板的实际路径依赖挂载规则。与配置存储共用写锁，避免检查后又被其他编辑改写。
            return RuleBatchPlan(changes) { store ->
                synchronized(store) {
                    val redirect = store.readRedirect()
                    if (redirect.health == ConfigSourceHealth.CORRUPT || redirect.revision != snapshot.redirect.revision) {
                        PolicyStoreResult(false, false, snapshot.readOnly.revision, PolicyStoreFailureKind.REVISION_CONFLICT)
                    } else {
                        store.updateReadOnly(snapshot.readOnly.revision) { original ->
                            next.entries.asSequence().filter { changes[it.key] != RuleChange.KEEP }.fold(original) { policy, (pkg, entries) ->
                                policy.replaceReadOnlyRules(entries, listOf(pkg))
                            }
                        }
                    }
                }
            }
        }
    }
}
