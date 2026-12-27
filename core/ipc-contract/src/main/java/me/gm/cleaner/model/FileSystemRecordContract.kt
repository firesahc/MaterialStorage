package me.gm.cleaner.model

object FileSystemRecordContract {
    // 行为配置提交结果。Hook 确认不代表进程挂载已成功。
    const val SYNC_PENDING = 0
    const val SERVER_APPLIED = 1
    const val HOOK_CONFIRMED = 2
    const val PLATFORM_LIMITED = 3

    const val DATABASE_NAME: String = "filesystem.db"

    const val PRUNE_DELETE_ALL: Int = 0
    const val PRUNE_DELETE_APP_SPECIFIC: Int = -1
    const val PRUNE_UNINSTALLED: Int = -2
    const val PRUNE_DISTINCT: Int = -3
    const val PRUNE_QUERIED: Int = -4
}
