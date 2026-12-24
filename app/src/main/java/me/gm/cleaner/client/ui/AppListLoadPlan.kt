package me.gm.cleaner.client.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 应用列表加载顺序的纯策略（无 Android 依赖，可 JVM 单测）。
 *
 * 旧顺序把列表加载串在服务恢复之后；服务未存活时 `recoverIfTargetRunning`
 * 会走完整启动流程，慢路径可能阻塞 10 秒以上。而主界面的"已配置应用"只依赖
 * 本地配置 + PackageManager，不需要服务在线。
 *
 * 新顺序：先出列表（服务不可用走本地降级），再恢复服务；只有首轮是本地降级
 * 且恢复成功时才补一次全量重载。
 */
internal object AppListLoadPlan {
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
