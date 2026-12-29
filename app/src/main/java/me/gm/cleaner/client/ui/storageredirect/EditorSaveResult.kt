package me.gm.cleaner.client.ui.storageredirect

import me.gm.cleaner.R
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.PolicyStoreResult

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
