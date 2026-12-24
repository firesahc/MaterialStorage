package me.gm.cleaner.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** 与目标状态变更共用同一把锁。等待者退出不取消共享启动，停用则撤销整代提交权限。 */
internal class LaunchFlight(private val scope: CoroutineScope) {
    @Volatile var generation = 0L
        private set
    private var pending: Deferred<Boolean>? = null
    val launching get() = pending?.isCompleted == false

    @Synchronized
    fun joinOrStart(
        start: () -> Unit,
        run: suspend (Long) -> Unit,
        finish: () -> Boolean,
    ): Deferred<Boolean> {
        pending?.takeUnless { it.isCompleted }?.let { return it }
        val ticket = ++generation
        start()
        val request = scope.async(start = CoroutineStart.LAZY) {
            run(ticket)
            synchronized(this@LaunchFlight) {
                if (ticket != generation) return@synchronized false
                pending = null
                finish()
            }
        }
        pending = request
        request.start()
        return request
    }

    @Synchronized
    fun invalidate() {
        generation++
        pending = null
    }
}
