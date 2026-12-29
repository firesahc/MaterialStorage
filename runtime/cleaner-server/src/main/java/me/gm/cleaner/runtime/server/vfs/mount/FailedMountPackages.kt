package me.gm.cleaner.runtime.server.vfs.mount

/** 在 Mounter 锁内使用。冷却后只重投仍持有同一计划的包与用户，过期计划直接丢弃。 */
internal class FailedMountPackages {
    private data class Failure(val time: Long, val hash: Int)
    private val pending = mutableMapOf<Pair<String, Int>, Failure>()

    fun record(key: Pair<String, Int>, now: Long, hash: Int) {
        pending[key] = Failure(now, hash)
    }

    fun clear() = pending.clear()

    fun takeDue(now: Long, current: (String, Int) -> Int?): List<Pair<String, Int>> {
        val due = mutableListOf<Pair<String, Int>>()
        val discard = mutableListOf<Pair<String, Int>>()
        for ((key, failure) in pending) {
            val hash = current(key.first, key.second)
            if (hash != failure.hash) discard += key
            else if (MountFailureRetryPolicy.shouldRequeueFailedPackage(
                    now, failure.time, failure.hash, hash)) due += key
        }
        (discard + due).forEach(pending::remove)
        return due
    }
}
