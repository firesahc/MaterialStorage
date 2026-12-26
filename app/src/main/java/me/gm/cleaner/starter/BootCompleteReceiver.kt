package me.gm.cleaner.starter

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.client.CleanerServerLauncher
import me.gm.cleaner.client.BootTargetSource
import me.gm.cleaner.client.BootTargetState
import me.gm.cleaner.client.LaunchReason
import me.gm.cleaner.client.ServerStateMachine
import me.gm.cleaner.client.ServiceBootStateStore
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.dao.RootPreferences

class BootCompleteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (Process.myUid().toUserId() > 0) return
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> Unit
            else -> {
                if (BuildConfig.DEBUG) {
                    Log.w("CleanerTest", "BootCompleteReceiver ignored action=${intent?.action}")
                }
                return
            }
        }
        val isStartOnBoot = RootPreferences.isStartOnBoot
        if (BuildConfig.DEBUG) {
            Log.i(
                "CleanerTest",
                "BootCompleteReceiver.onReceive: action=${intent.action}, " +
                        "isStartOnBoot=$isStartOnBoot"
            )
        }
        ServiceBootStateStore.ensureInitialized(context)
        val target = ServiceBootStateStore.initializeForBoot(isStartOnBoot)

        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            me.gm.cleaner.net.UpdateChecker.checkAndNotify(context)
        }

        if (!isStartOnBoot || target != BootTargetState.RUNNING ||
            ServiceBootStateStore.source != BootTargetSource.BOOT
        ) {
            return
        }

        if (!BootStartup.schedule(context)) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    withTimeoutOrNull(7_000L) {
                        ServerStateMachine.recoverIfTargetRunning(context, LaunchReason.BOOT)
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }

}

internal object BootStartup {
    private const val BOOT_JOB = 7041

    // 只填补广播尚未到达的空档，避免覆盖本次开机中用户已经做出的选择。
    private fun claim(trigger: String): Boolean {
        if (!CleanerServerLauncher.isOwnerUser || !RootPreferences.isStartOnBoot) return false
        if (!ServiceBootStateStore.claimEarlyBoot()) return false
        Log.i("MC/BootState", "early boot trigger=$trigger")
        ServerStateMachine.markCheckingIfRequested()
        return true
    }

    fun onHomeOpened(context: Context) {
        if (claim("home")) schedule(context)
        // 即使调度失败，首页也会与列表加载并行恢复当前目标。
    }

    fun onMediaConnected(context: Context) {
        if (claim("media") && !schedule(context)) {
            CoroutineScope(Dispatchers.IO).launch {
                ServerStateMachine.recoverIfTargetRunning(context, LaunchReason.BOOT)
            }
        }
    }

    fun schedule(context: Context): Boolean {
        if (CleanerServerLauncher.isServerAlive()) return true
        return runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val job = JobInfo.Builder(
                BOOT_JOB, ComponentName(context, BootLaunchJob::class.java)
            ).setOverrideDeadline(0).build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }.getOrDefault(false)
    }
}

/** 锁屏和解锁广播共用同一个任务 ID。任务被替换只取消等待者，不取消共享启动。 */
class BootLaunchJob : JobService() {
    private var waiter: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        waiter = CoroutineScope(Dispatchers.Main).launch {
            try {
                repeat(3) { index ->
                    if (ServiceBootStateStore.source != BootTargetSource.BOOT ||
                        !ServiceBootStateStore.shouldRun()) return@launch
                    if (ServerStateMachine.recoverIfTargetRunning(this@BootLaunchJob, LaunchReason.BOOT)) {
                        return@launch
                    }
                    if (index < 2) delay(1000L shl index)
                }
            } finally {
                if (currentCoroutineContext().isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        waiter?.cancel()
        return ServiceBootStateStore.shouldRun() && ServiceBootStateStore.source == BootTargetSource.BOOT
    }
}
