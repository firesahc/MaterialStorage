package me.gm.cleaner.runtime.mediaprovider.hook.policy

import me.gm.cleaner.core.storage.redirect.domain.OrderedRedirectInterpreter.CompiledRules
import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.storage.redirect.domain.RecordingPath
import org.json.JSONObject

/** 与规则一起构建、发布，热路径不再读取其他代的标记。 */
internal class PreferencesHolder(val behavior: RuntimeBehaviorPolicy = RuntimeBehaviorPolicy()) {
    val recordExternalAppSpecificStorage get() = behavior.recordExternalAppSpecificStorage
    val fuseBpfBlockAll get() = behavior.fuseBpfBlockAll

    fun recordEvent(packageName: String?, uid: Int, path: String?): Boolean {
        if (uid < 0 || packageName.isNullOrBlank() || path.isNullOrEmpty() ||
            !behavior.shouldRecordShared(packageName)
        ) return false
        val user = uid.toUserId()
        return when (RecordingPath.classify(packageName, user, path)) {
            RecordingPath.SHARED -> true
            RecordingPath.OWN_DATA -> behavior.shouldRecordExternal(packageName, user)
            RecordingPath.INVALID -> false
        }
    }

    fun queryPolicy(packageName: String, rules: Map<Int, CompiledRules>, uid: Int): QueryPolicy? {
        if (uid < 0) return null
        val record = behavior.shouldRecordExternal(packageName, uid.toUserId())
        val prompt = behavior.shouldShowPrompt(packageName)
        // 停录不会把普通提示提升为激进提示。
        val aggressive = !recordExternalAppSpecificStorage &&
                behavior.aggressivelyPromptForReadingMediaFiles && prompt
        if (!record && !aggressive) return null
        return QueryPolicy(this, rules[uid.toUserId()], uid, record, prompt, aggressive)
    }
}

class QueryPolicy internal constructor(
    private val source: PreferencesHolder,
    private val rules: CompiledRules?,
    private val uid: Int,
    val record: Boolean,
    val prompt: Boolean,
    val aggressive: Boolean,
) {
    fun refreshed(packageName: String): QueryPolicy? =
        if (HookPolicyCache.preferences === source) this else HookPolicyCache.queryPolicy(packageName, uid)

    fun retainsSession(original: String, mounted: String): Boolean =
        record && mountedPath(original) == mounted

    fun mountedPath(path: String): String? {
        val user = uid.toUserId()
        if (!RecordingPath.matchesUser(path, user)) return null
        return rules?.resolveMountedPath(path)?.takeIf { RecordingPath.matchesUser(it, user) }
    }
}

internal object PolicyPreferencesParser {
    fun parse(root: JSONObject, previous: PreferencesHolder,
              redirectUsers: Map<String, Set<Int>> = emptyMap()): PreferencesHolder {
        fun flag(key: String, default: Boolean = false): Boolean =
            if (root.has(key)) root.get(key) as Boolean else default

        fun packages(key: String): Set<String> {
            val values = root.getJSONArray(key)
            return buildSet {
                for (index in 0 until values.length()) {
                    val name = values.get(index)
                    require(name is String && name.isNotBlank() && name == name.trim())
                    add(name)
                }
            }
        }
        val recordKey = "recordingExcludedPackages"
        val promptKey = "suppressedPromptPackages"
        val split = root.has(recordKey) || root.has(promptKey) || root.has("behaviorRevision")
        // 新格式必须成对出现，空数组表示清空。旧快照缺字段时保留旧值，不回报已应用新版本。
        val legacyKey = HookPolicyCache.LEGACY_PACKAGE_LIST
        val legacy = if (!split && root.has(legacyKey)) packages(legacyKey) else null
        val recording = if (split) packages(recordKey)
            else legacy ?: previous.behavior.recordingExcludedPackages
        val prompts = if (split) packages(promptKey)
            else legacy ?: previous.behavior.suppressedPromptPackages
        val revision = if (root.has("behaviorRevision")) root.get("behaviorRevision") as String else ""
        val scoped = root.has("externalRecordingMode") || root.has("externalRecordingPackages")
        val mode = if (scoped) root.get("externalRecordingMode") as String else "full"
        require(RuntimeBehaviorPolicy.validMode(mode))
        return PreferencesHolder(RuntimeBehaviorPolicy(
            externalRecordingMode = mode,
            externalRecordingPackages = if (scoped) packages("externalRecordingPackages") else emptySet(),
            redirectUsers = redirectUsers,
            recordingExcludedPackages = recording,
            suppressedPromptPackages = prompts,
            behaviorRevision = revision,
            behaviorTrusted = flag("behaviorTrusted", true),
            recordSharedStorage = flag("recordSharedStorage"),
            recordExternalAppSpecificStorage = flag("recordExternalAppSpecificStorage"),
            fuseBpfBlockAll = flag("fuseBpfBlockAll"),
            aggressivelyPromptForReadingMediaFiles =
                flag("aggressivelyPromptForReadingMediaFiles"),
        ))
    }
}
