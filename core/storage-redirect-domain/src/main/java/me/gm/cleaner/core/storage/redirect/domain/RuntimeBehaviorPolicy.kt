package me.gm.cleaner.core.storage.redirect.domain

/** 仅运行时消费者所需的记录与提示策略。显示过滤单独随查询裁决。 */
data class RuntimeBehaviorPolicy(
    val recordingExcludedPackages: Set<String> = emptySet(),
    val suppressedPromptPackages: Set<String> = emptySet(),
    val behaviorRevision: String = "",
    val behaviorTrusted: Boolean = true,
    val recordSharedStorage: Boolean = false,
    val recordExternalAppSpecificStorage: Boolean = false,
    /** FUSE BPF 拦截范围开关：偏好层真相的透传字段，本层不解释其语义。 */
    val fuseBpfBlockAll: Boolean = false,
    val aggressivelyPromptForReadingMediaFiles: Boolean = false,
    val upsertRecords: Boolean = true,
    val externalRecordingMode: String = "full",
    val externalRecordingPackages: Set<String> = emptySet(),
    /** 仅从同代有效重定向规则派生，按包索引实际用户。 */
    val redirectUsers: Map<String, Set<Int>> = emptyMap(),
) {
    fun shouldRecordShared(packageName: String): Boolean =
        behaviorTrusted && recordSharedStorage && packageName !in recordingExcludedPackages

    fun shouldShowPrompt(packageName: String): Boolean =
        behaviorTrusted && packageName !in suppressedPromptPackages

    /** 专属总开关在投影前已与共享记录开关合并。 */
    fun shouldRecordExternal(packageName: String, userId: Int): Boolean =
        userId >= 0 && behaviorTrusted && recordExternalAppSpecificStorage &&
            packageName !in recordingExcludedPackages && when (externalRecordingMode) {
                "balanced" -> redirectUsers[packageName]?.contains(userId) == true
                "custom" -> packageName in externalRecordingPackages
                "full" -> true
                else -> false
            }

    companion object {
        fun validMode(mode: String) = mode == "balanced" || mode == "custom" || mode == "full"
    }
}
