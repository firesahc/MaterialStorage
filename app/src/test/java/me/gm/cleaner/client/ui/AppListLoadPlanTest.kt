package me.gm.cleaner.client.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/**
 * 应用列表加载顺序单测。
 *
 * 首轮已是全量时不得重复刷新，避免列表闪一下；
 * 本地降级且恢复失败时不得重载，避免白跑一次全量扫描。
 */
class AppListLoadPlanTest {
    @Test
    fun `空列表与本地列表均不生成清理建议`() {
        for ((full, size) in listOf(true to 0, false to 0, false to 10)) {
            assertTrue(AppListLoadPlan.uninstalledCandidates(full, size) {
                error("不能检查卸载")
            }.isEmpty())
        }
        assertEquals(listOf("pkg"), AppListLoadPlan.uninstalledCandidates(true, 2) {
            listOf("pkg")
        })
    }

    @Test
    fun `取消应向上传播且一次失败不影响后续尝试`() {
        assertThrows(CancellationException::class.java) {
            AppListLoadPlan.attempt { throw CancellationException() }
        }
        assertTrue(AppListLoadPlan.attempt { error("加载失败") }.isFailure)
        assertTrue(AppListLoadPlan.attempt { true }.getOrThrow())
    }

    @Test
    fun `并发刷新共享加载且防抖取消不影响重试`() = runBlocking {
        val first = CompletableDeferred<Boolean>()
        var calls = 0
        val request = AppListLoadRequest(this) {
            calls++
            if (calls == 1) first.await() else true
        }
        val policy = async(start = CoroutineStart.UNDISPATCHED) { request.await() }
        val refresh = async(start = CoroutineStart.UNDISPATCHED) { request.await() }
        policy.cancelAndJoin()
        first.complete(false)
        assertFalse(refresh.await())
        assertEquals(1, calls)
        assertTrue(request.await())
        assertEquals(2, calls)
    }


    @Test
    fun `加载取快照后配置变更只在终态按最新值补刷`() = runBlocking {
        var policy = 1
        var displayed = 0
        var applied = 0
        val snapshotRead = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val request = AppListLoadRequest(this) {
            val snapshot = policy
            snapshotRead.complete(Unit)
            finish.await()
            displayed = snapshot
            true
        }
        val load = async { request.await() }
        snapshotRead.await()
        policy = 2
        val obsolete = async(start = CoroutineStart.UNDISPATCHED) {
            request.refreshPolicy { error("已取消的防抖任务不应发布") }
        }
        obsolete.cancelAndJoin()
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            request.refreshPolicy {
                displayed = policy
                applied++
                true
            }
        }
        assertEquals(0, applied)
        policy = 3
        finish.complete(Unit)
        assertTrue(load.await())
        current.await()
        assertEquals(3, displayed)
        assertEquals(1, applied)
    }

    @Test
    fun `增量更新遇到整表替换时在新列表补算且不覆盖新结果`() = runBlocking {
        val state = MutableStateFlow("旧列表")
        val finish = CompletableDeferred<Unit>()
        var attempts = 0
        val request = AppListLoadRequest(this) {
            state.value = "新列表"
            true
        }
        val policy = async(start = CoroutineStart.UNDISPATCHED) {
            request.refreshPolicy {
                attempts++
                val old = state.value
                finish.await()
                state.compareAndSet(old, "$old+新规则")
            }
        }
        request.await()
        finish.complete(Unit)
        policy.await()
        assertEquals("新列表+新规则", state.value)
        assertEquals(2, attempts)
    }

    @Test
    fun `连续提交冲突也只补算一次且不会发起整表扫描`() = runBlocking {
        var attempts = 0
        val request = AppListLoadRequest(this) { error("不应发起整表扫描") }
        request.refreshPolicy {
            attempts++
            check(attempts <= 2)
            false
        }
        assertEquals(2, attempts)
    }

    @Test
    fun `列表扫描与连接恢复并行且降级首轮先于慢恢复发布`() = runBlocking {
        val listStarted = CompletableDeferred<Unit>()
        val recoveryStarted = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Boolean>()
        val firstPublished = CompletableDeferred<Unit>()
        var published = 0
        val job = async {
            AppListLoadPlan.loadWithRecovery(load = {
                listStarted.complete(Unit)
                releaseList.await()
                published++
                firstPublished.complete(Unit)
                published > 1
            }, recover = {
                recoveryStarted.complete(Unit)
                releaseRecovery.await()
            })
        }
        kotlinx.coroutines.withTimeout(5_000) {
            listStarted.await()
            recoveryStarted.await()
            releaseList.complete(Unit)
            firstPublished.await()
            assertEquals(1, published)
            releaseRecovery.complete(true)
            job.await()
        }
        assertEquals(2, published)
    }

    @Test
    fun `首轮全量且恢复成功不重载`() {
        assertFalse(AppListLoadPlan.shouldReloadAfterRecovery(true, true))
    }

    @Test
    fun `首轮全量且恢复失败不重载`() {
        assertFalse(AppListLoadPlan.shouldReloadAfterRecovery(true, false))
    }

    @Test
    fun `首轮降级且恢复失败不重载`() {
        assertFalse(AppListLoadPlan.shouldReloadAfterRecovery(false, false))
    }

    @Test
    fun `首轮降级且恢复成功需要重载`() {
        assertTrue(AppListLoadPlan.shouldReloadAfterRecovery(false, true))
    }
}
