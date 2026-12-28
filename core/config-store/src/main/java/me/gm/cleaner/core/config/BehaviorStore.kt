package me.gm.cleaner.core.config

import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

data class BehaviorConfig(
    val hiddenRecordPackages: Set<String> = emptySet(),
    val recordingExcludedPackages: Set<String> = emptySet(),
    val suppressedPromptPackages: Set<String> = emptySet(),
    val migrationPending: Boolean = false,
    /** null 代表尚未选择，已启用的旧配置保持完整范围。 */
    val externalRecordingMode: String? = null,
    val externalRecordingPackages: Set<String> = emptySet(),
) {
    // 内容版本只包含对应消费者需要的字段。迁移提示的确认不触发运行时刷新。
    val displayRevision by lazy { revision(hiddenRecordPackages) }
    val behaviorRevision by lazy {
        revision(recordingExcludedPackages, suppressedPromptPackages,
            setOf(externalRecordingMode.orEmpty()), externalRecordingPackages)
    }

    init {
        require(if (externalRecordingMode == null) externalRecordingPackages.isEmpty()
                else RuntimeBehaviorPolicy.validMode(externalRecordingMode))
        require(externalRecordingPackages.all { name ->
            name.isNotEmpty() && name.split('.').all { part ->
                part.isNotEmpty() && part.all { it.isLetterOrDigit() || it == '_' }
            }
        })
    }

    private fun revision(vararg sets: Set<String>): String {
        val bytes = sets.joinToString("\u0000") { it.sorted().joinToString("\n") }.toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}

/** 只有管理端提交。服务端每次投影从原子替换后的完整文件读取，不缓存可写副本。 */
class BehaviorStore(private val dir: File) {
    private val target = dir.resolve("behavior.json")
    private val legacy = dir.resolve("deny_list")

    private fun checked(values: Collection<String>): Set<String> {
        require(values.all { it.isNotBlank() && it.none { c -> c.isWhitespace() || c.isISOControl() } })
        return values.toSet()
    }

    private fun readText(file: File) =
        Files.readAllBytes(file.toPath()).decodeToString(throwOnInvalidSequence = true)

    fun read(): BehaviorConfig {
        if (Files.notExists(target.toPath())) {
            if (Files.notExists(legacy.toPath())) return BehaviorConfig()
            val old = checked(readText(legacy).lines().filterNot(String::isBlank))
            return BehaviorConfig(old, old, old, old.isNotEmpty())
        }
        val json = JSONObject(readText(target))
        require(json.get("schemaVersion") == 1)
        fun packages(key: String): Set<String> {
            val array = json.getJSONArray(key)
            return checked(List(array.length()) { array.get(it) as String })
        }
        val scoped = json.has("externalRecordingMode") || json.has("externalRecordingPackages")
        return BehaviorConfig(
            packages("hiddenRecordPackages"),
            packages("recordingExcludedPackages"),
            packages("suppressedPromptPackages"),
            json.get("migrationPending") as Boolean,
            if (scoped) json.get("externalRecordingMode") as String else null,
            if (scoped) packages("externalRecordingPackages") else emptySet(),
        )
    }

    /** 以已提交内容为基准做增量更新。文件存在且格式正确即已迁移，空集合也不再回灌。 */
    @Synchronized
    fun update(transform: (BehaviorConfig) -> BehaviorConfig): BehaviorConfig {
        val current = read()
        val next = transform(current)
        if (current == next && Files.exists(target.toPath())) return current
        val json = JSONObject().put("schemaVersion", 1)
            .put("hiddenRecordPackages", JSONArray(checked(next.hiddenRecordPackages).sorted()))
            .put("recordingExcludedPackages", JSONArray(checked(next.recordingExcludedPackages).sorted()))
            .put("suppressedPromptPackages", JSONArray(checked(next.suppressedPromptPackages).sorted()))
            .put("migrationPending", next.migrationPending)
        next.externalRecordingMode?.let {
            json.put("externalRecordingMode", it)
                .put("externalRecordingPackages", JSONArray(next.externalRecordingPackages.sorted()))
        }
        writeUtf8Atomically(target, json.toString())
        return read().also { check(it == next) }
    }
}
