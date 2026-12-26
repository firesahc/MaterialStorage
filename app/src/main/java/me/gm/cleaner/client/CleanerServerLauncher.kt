package me.gm.cleaner.client

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.common.err.ErrorCodes
import me.gm.cleaner.core.common.err.ErrorEvent
import me.gm.cleaner.starter.Starter

enum class LaunchReason { BOOT, MANUAL, NOTIFICATION, RECOVERY }

object CleanerServerLauncher {
    internal val isOwnerUser get() = android.os.Process.myUid().toUserId() == 0

    private const val TAG = "MC/Launcher"
    private const val LAUNCH_BUDGET_MS = 35_000L
    private val commands = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "CleanerLaunch").apply { isDaemon = true }
    }

    @Volatile var rootDeniedAtLaunch = false
        private set

    // libsu 的同步调用可能在协程取消后继续运行。限制并发并在执行前复核代次，
    // 已发出的迟到命令还必须通过 starter 的文件锁和 token 校验。
    private suspend fun <T> blocking(action: () -> T): T = suspendCancellableCoroutine { pending ->
        val task = commands.submit {
            if (pending.isActive) pending.resumeWith(runCatching(action))
        }
        pending.invokeOnCancellation { task.cancel(true) }
    }

    internal suspend fun launch(
        context: Context, reason: LaunchReason, onRoute: (Boolean) -> Unit, valid: () -> Boolean
    ): Boolean {
        val files = SupervisorFiles(context.createDeviceProtectedStorageContext().filesDir)
        val start = SystemClock.elapsedRealtime()
        var stage = "check"
        fun enter(next: String) {
            stage = next
            Log.i(TAG, "launch($reason) stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - start}")
        }
        return try {
            withTimeoutOrNull(LAUNCH_BUDGET_MS) {
                if (!valid()) return@withTimeoutOrNull false
                if (isServerAlive()) return@withTimeoutOrNull true
                if (!isOwnerUser) return@withTimeoutOrNull false
                // 上一代正在优雅退出，等待释放旧锁，禁止覆盖当前有效实例。
                while (valid() && files.held() && files.current() == null) delay(100)
                if (!valid()) return@withTimeoutOrNull false
                val existing = files.held()
                onRoute(existing)
                if (existing) {
                    enter("rebind")
                    files.requestBinder()
                } else {
                    enter("create_supervisor")
                    val root = blocking { valid() && Shell.getShell().isRoot }
                    if (!valid()) return@withTimeoutOrNull false
                    rootDeniedAtLaunch = !root
                    if (!root) {
                        recordSupFailure(ErrorCodes.SUP_START_FAILED, reason.name, "root denied at creation")
                        return@withTimeoutOrNull false
                    }
                    enter("prepare")
                    blocking {
                        synchronized(Starter) {
                            if (valid()) Starter.writeDataFiles(context)
                        }
                    }
                    val token = files.createIfAbsent { valid() && !isServerAlive() }
                    if (token != null) {
                        enter("starter")
                        val output = java.util.Collections.synchronizedList(mutableListOf<String>())
                        val success = blocking {
                            valid() && files.current() == token &&
                                Shell.cmd("${Starter.command} --control=${files.control.path} --token=$token")
                                    .to(output, output).exec().isSuccess
                        }
                        if (!valid()) return@withTimeoutOrNull false
                        if (!success && !files.held() && !isServerAlive()) {
                            recordSupFailure(ErrorCodes.SUP_START_FAILED, reason.name,
                                output.joinToString().take(200))
                            return@withTimeoutOrNull false
                        }
                    }
                }
                enter("binder")
                while (valid() && !isServerAlive()) {
                    if (!files.held()) return@withTimeoutOrNull false
                    delay(250)
                }
                if (!valid()) return@withTimeoutOrNull false
                enter("configuration")
                val attached = CleanerClient.connection ?: return@withTimeoutOrNull false
                if (valid() && attached.configuration.sample(3_000L) == null) {
                    Log.w(TAG, "configuration pending, keeping supervised child")
                }
                enter("complete")
                valid() && isServerAlive()
            } ?: run {
                recordSupFailure(ErrorCodes.SUP_START_FAILED, reason.name, "timeout at $stage")
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "launch($reason) failed at $stage", e)
            recordSupFailure(ErrorCodes.SUP_START_FAILED, reason.name, "$stage: ${e.javaClass.simpleName}")
            false
        }
    }

    fun isServerAlive(): Boolean = CleanerClient.connection?.binder?.isBinderAlive == true

    /** 服务监督域失败事件入库：App 进程侧独立留痕（与 server 端 journal 分进程）。 */
    private fun recordSupFailure(code: String, reason: String, detail: String) {
        ClientErrorJournal.record(
            ErrorEvent(
                code = code,
                subject = reason,
                atElapsed = SystemClock.elapsedRealtime(),
                detail = detail,
            )
        )
    }
}
