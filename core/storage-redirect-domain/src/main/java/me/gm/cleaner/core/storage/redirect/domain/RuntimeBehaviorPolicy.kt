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
) {
    fun shouldRecordShared(packageName: String): Boolean =
        behaviorTrusted && recordSharedStorage && packageName !in recordingExcludedPackages

    fun shouldShowPrompt(packageName: String): Boolean =
        behaviorTrusted && packageName !in suppressedPromptPackages

    /** 外部应用专属存储是否纳入记录：总开关开且包不在名单内。 */
    fun shouldRecordExternal(packageName: String): Boolean =
        behaviorTrusted && recordExternalAppSpecificStorage && packageName !in recordingExcludedPackages
}
