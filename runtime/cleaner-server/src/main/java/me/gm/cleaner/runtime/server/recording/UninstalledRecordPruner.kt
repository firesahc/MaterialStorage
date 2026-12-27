package me.gm.cleaner.runtime.server.recording

/** 盘点完整且删除候选逐包复核后，才允许执行一次删除。 */
internal fun pruneUninstalledRecords(
    recorded: Collection<String>,
    users: () -> Set<Int>,
    packages: (Int) -> Collection<String>?,
    installed: (String, Int) -> Boolean,
    delete: (Set<String>) -> Unit,
) {
    if (recorded.isEmpty()) return
    val candidates = recorded.toMutableSet()
    try {
        val ids = users()
        check(0 in ids && ids.all { it >= 0 })
        for (id in ids) {
            val names = checkNotNull(packages(id))
            check(names.isNotEmpty() && names.none { it.isBlank() })
            candidates.removeAll(names.toSet())
        }
        // 跨 Binder 分片返回的非空列表也可能不完整，不能直接依据差集删除。
        candidates.removeAll { name -> ids.any { installed(name, it) } }
        check(users() == ids)
    } catch (e: Exception) {
        throw IllegalStateException("Package inventory unavailable", e)
    } catch (e: LinkageError) {
        throw IllegalStateException("Package inventory unavailable", e)
    }
    if (candidates.isNotEmpty()) delete(candidates)
}
