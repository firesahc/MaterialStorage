package me.gm.cleaner.client.ui.storageredirect

import me.gm.cleaner.R
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.PolicyStoreResult

internal enum class FileActionResult { COMPLETED, FAILED, UNKNOWN }

/** 每项至多执行一次。返回值明确为失败时仍处理其他勾选项，通信结果未知时停止。 */
internal fun executeFileActions(chosen: List<Int>, execute: (Int) -> Boolean?): FileActionResult {
    var result = FileActionResult.COMPLETED
    for (index in chosen) {
        when (execute(index)) {
            true -> Unit
            false -> result = FileActionResult.FAILED
            null -> return FileActionResult.UNKNOWN
        }
    }
    return result
}

/** 按提交顺序报告结果，不能把第二步失败解释成所有规则都未保存。 */
internal fun ruleSaveMessages(mount: PolicyStoreResult, readOnly: PolicyStoreResult?): List<Int> {
    val failed = when {
        !mount.success -> mount
        readOnly == null -> return listOf(R.string.editor_save_unknown)
        !readOnly.success -> readOnly
        else -> return emptyList()
    }
    val reason = when (failed.failureKind) {
        PolicyStoreFailureKind.CORRUPT_SOURCE -> R.string.storage_redirect_policy_corrupt
        PolicyStoreFailureKind.REVISION_CONFLICT -> R.string.storage_redirect_policy_conflict
        PolicyStoreFailureKind.INVALID_MUTATION -> R.string.storage_redirect_policy_invalid
        PolicyStoreFailureKind.IO_FAILURE, null -> R.string.editor_save_unknown
    }
    val subject = when {
        !mount.success -> R.string.editor_mount_result
        mount.changed -> R.string.editor_partial_result
        else -> R.string.editor_read_only_result
    }
    return listOf(subject, reason)
}
