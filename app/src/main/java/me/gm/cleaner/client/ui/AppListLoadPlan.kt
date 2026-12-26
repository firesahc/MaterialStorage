package me.gm.cleaner.client.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object AppListLoadPlan {
    /** 列表与恢复并发，首轮直接发布。仅本地降级且恢复成功时补一次全量。 */
    suspend fun loadWithRecovery(
        load: suspend () -> Boolean,
        recover: suspend () -> Boolean,
    ) = coroutineScope {
        val recovery = async { recover() }
        val full = load()
        if (shouldReloadAfterRecovery(full, recovery.await())) load()
    }

    /** 本地枚举可能不全，空快照也不能作为所有包都已卸载的证据。 */
    inline fun uninstalledCandidates(
        full: Boolean,
        count: Int,
        check: () -> List<String>,
    ): List<String> = if (full && count > 0) check() else emptyList()

    inline fun <T> attempt(operation: () -> T): Result<T> = try {
        Result.success(operation())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * 是否需要在服务恢复成功后补一次全量重载。
     *
     * - 首轮已是全量：再刷只会让列表闪一下；
     * - 恢复失败：服务仍不可用，重载还是同样的降级结果。
     */
    fun shouldReloadAfterRecovery(
        firstResultIsFullList: Boolean,
        recoverySucceeded: Boolean,
    ): Boolean = !firstResultIsFullList && recoverySucceeded
}

/** 调用方均在主线程。防抖任务取消时，独立的加载仍能为选择页发布终态。 */
internal class AppListLoadRequest(
    private val scope: CoroutineScope,
    private val load: suspend () -> Boolean,
) {
    private var active: Deferred<Boolean>? = null

    suspend fun await(): Boolean {
        val request = active?.takeUnless { it.isCompleted }
            ?: scope.async(start = CoroutineStart.LAZY) { load() }.also { active = it }
        return request.await()
    }

    /**
     * 整表加载取完快照后仍可能在预取图标。等其发布终态再读最新策略，
     * 等待者被防抖取消时不取消加载。仅当增量结果提交时列表已被替换才补算一次。
     */
    suspend fun refreshPolicy(applyCurrent: suspend () -> Boolean) {
        repeat(2) {
            while (true) {
                val pending = active?.takeUnless { it.isCompleted } ?: break
                pending.await()
            }
            currentCoroutineContext().ensureActive()
            if (applyCurrent()) return
        }
    }
}
