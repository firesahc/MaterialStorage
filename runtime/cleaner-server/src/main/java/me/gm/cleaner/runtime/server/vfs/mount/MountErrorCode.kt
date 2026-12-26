package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.core.common.err.ErrorCodes

/** native 失败阶段到统一错误码的映射。 */
internal fun mountErrorCodeForStage(stage: String): String = when (stage) {
    "invalid_args", "invalid_source", "invalid_target" -> ErrorCodes.MOUNT_ARGS_INVALID
    "wait_zygote" -> ErrorCodes.MOUNT_ZYGOTE_WAIT_TIMEOUT
    "setns" -> ErrorCodes.MOUNT_SETNS_FAILED
    "target_identity" -> ErrorCodes.MOUNT_IDENTITY_MISMATCH
    "unmount_storage", "baseline_recovery_failed" ->
        ErrorCodes.MOUNT_BASELINE_UMOUNT_FAILED
    "remount_storage", "remount_storage_slave", "mount_storage_self",
    "fuse_bypass_data_source", "fuse_bypass_obb_source",
    "fuse_bypass_data_target", "fuse_bypass_obb_target",
    -> ErrorCodes.MOUNT_BASELINE_REMOUNT_FAILED
    "unmount_data_restriction_fuse", "unmount_data_restriction_storage" ->
        ErrorCodes.MOUNT_BASELINE_UMOUNT_FAILED
    "mount_rule" -> ErrorCodes.MOUNT_RULE_FAILED
    "conflicting_process_rules" -> ErrorCodes.MOUNT_SHARED_PROCESS_CONFLICT
    "child_result_timeout", "namespace_transaction_timeout" ->
        ErrorCodes.MOUNT_PROC_TIMEOUT
    "namespace_rollback_failed" -> ErrorCodes.MOUNT_ROLLBACK_FAILED
    else -> ErrorCodes.MOUNT_INTERNAL_FAILED
}
