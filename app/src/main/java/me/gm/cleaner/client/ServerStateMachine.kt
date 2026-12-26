package me.gm.cleaner.client

import android.content.Context
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import me.gm.cleaner.starter.BootStartup
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.client.ui.VersionFingerprint
import me.gm.cleaner.client.ui.VersionStaleness
import me.gm.cleaner.client.ui.evaluateVersionStaleness
import me.gm.cleaner.client.ui.shouldNotifyStale
import me.gm.cleaner.core.common.err.ErrorCodes
import me.gm.cleaner.core.common.err.ErrorEvent

/**
 * cleaner_server 状态机。
 *
 * 职责边界：
 * - 手动/通知启停入口
 * - UI 状态同步
 * - Binder 死亡后的失败恢复协调
 * - 通过启动 generation 让停止操作失效正在进行的启动流程
 *
 * 广播与提前到达的启动信号共用本次开机目标。
 */
enum class ServerState {
    STOPPED,
    CHECKING,
    RECONNECTING,
    STARTING,
    RUNNING,
    FAILED
}

enum class StartSource { MANUAL, NOTIFICATION }
enum class StopSource { USER }

object ServerStateMachine {
    private const val TAG = "MC/StateMachine"
    private const val MAX_RECOVERY_RETRIES = 5
    private const val WATCHDOG_INTERVAL_MS = 5_000L
    private const val WATCHDOG_FAILURE_THRESHOLD = 3

    private val _state = MutableStateFlow(ServerState.STOPPED)
    val state: StateFlow<ServerState> = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycle = LaunchFlight(scope)

    @Volatile
    private var appContext: Context? = null
    private var crashCount = 0
    private var lastConnectedAt = 0L

    /** 假死监督的连续超时计数；任一次成功探测即清零。 */
    @Volatile
    private var unresponsiveCount = 0

    /** logcat 真死（serverException=2）的连续命中计数；非 2 即清零。 */
    @Volatile
    private var logcatDeadCount = 0

    @Volatile
    private var watchdogStarted = false

    fun init(context: Context) {
        appContext = context.applicationContext
        ServiceBootStateStore.ensureInitialized(context)
        markCheckingIfRequested()
        startWatchdog()
        if (BuildConfig.DEBUG) Log.d(TAG, "initialized")
    }

    /**
     * 假死监督循环：进程存活但 Binder 无响应的失效模式不会触发
     * Binder 死亡回调，必须由周期性带超时探测主动发现。
     * 仅当目标态为运行中且状态机已进入 RUNNING 时才实际探测。
     */
    private fun startWatchdog() {
        if (watchdogStarted) return
        watchdogStarted = true
        scope.launch {
            while (true) {
                delay(WATCHDOG_INTERVAL_MS)
                runCatching { ensureResponsive() }
                    .onFailure { Log.e(TAG, "watchdog cycle failed", it) }
            }
        }
    }

    private var sampled: CleanerClient.Connection? = null

    private fun ensureResponsive() {
        if (!CleanerServerLauncher.isOwnerUser || !ServiceBootStateStore.shouldRun() ||
            _state.value != ServerState.RUNNING) return
        val current = CleanerClient.connection ?: return
        if (sampled !== current) {
            sampled = current
            unresponsiveCount = 0
            logcatDeadCount = 0
        }
        if (current.ping.sample(CleanerClient.PING_TIMEOUT_MS) != true) {
            logcatDeadCount = 0
            // 超时的 ping 可能仍在途。独立的状态事务成功足以否定整进程失联。
            if (current.snapshot.sample(CleanerClient.PING_TIMEOUT_MS) != null) {
                unresponsiveCount = 0
                return
            }
            if (++unresponsiveCount >= WATCHDOG_FAILURE_THRESHOLD) {
                unresponsiveCount = 0
                requestRestart(current, "ping timeout")
            }
            return
        }
        unresponsiveCount = 0
        val exception = current.observer.sample(CleanerClient.PING_TIMEOUT_MS)
        if (CleanerClient.connection !== current) return
        logcatDeadCount = LogcatDeathPolicy.nextDeadCount(logcatDeadCount, exception)
        if (LogcatDeathPolicy.shouldRestart(logcatDeadCount, WATCHDOG_FAILURE_THRESHOLD)) {
            logcatDeadCount = 0
            val confirmed = current.observer.sample(CleanerClient.PING_TIMEOUT_MS)
            if (confirmed == LogcatDeathPolicy.EXCEPTION_OBSERVER_RECOVERY_REQUIRED) {
                requestRestart(current, "observer exhausted")
            }
        }
        val snapshot = current.snapshot.sample(CleanerClient.PING_TIMEOUT_MS) ?: return
        if (current === CleanerClient.connection) pollStaleVersion(snapshot)
    }

    private fun requestRestart(current: CleanerClient.Connection, cause: String) {
        val context = appContext ?: return
        if (_state.value != ServerState.RUNNING || !ServiceBootStateStore.shouldRun() ||
            current !== CleanerClient.connection) return
        val token = current.token
        if (token != null && !supervisor(context).restartIfCurrent(token, current.pid)) return
        ClientErrorJournal.record(ErrorEvent(
            code = ErrorCodes.SUP_WATCHDOG_RESTART, subject = "watchdog",
            atElapsed = SystemClock.elapsedRealtime(), detail = cause,
        ))
        // 仅向采样到的 Binder 请求优雅退出。卡死时由其 supervisor 回收直接子进程。
        scope.launch { runCatching { current.remote.exit() } }
    }

    /** 上次提示过的版本组合；null 表示当前不处于版本过期状态。 */
    private var lastStaleFingerprint: VersionFingerprint? = null

    /**
     * 版本过期检测：运行中组件版本与已安装包不一致时提示"请重启手机"。
     *
     * 状态驱动而非事件驱动：包被替换那一刻的事件会因 App 进程被安装器杀死
     * 而永久丢失（实测从未送达），且用户不打开主界面就看不到状态卡横幅。
     * 按版本组合去重：同一次不一致只提示一次，组合变化（又更新了 APK）再提示；
     * App 冷启动后记忆丢失会再次提示一次（既定行为）。
     */
    private fun pollStaleVersion(orchestrated: OrchestratedRuntimeStatus) {
        val ctx = appContext ?: return
        val nativeMetrics = orchestrated.fuseNativeHook.metrics
        val controlMetrics = orchestrated.controlPlane.metrics
        val fingerprint = VersionFingerprint(
            appRunning = BuildConfig.VERSION_CODE.toLong(),
            installed = CleanerClient.installedVersionCode(ctx),
            serverRunning = controlMetrics["serverVersionCode"]?.toLongOrNull() ?: 0L,
            hookRunning = nativeMetrics["hookVersionCode"]?.toLongOrNull() ?: 0L,
        )
        val staleness = evaluateVersionStaleness(
            appRunning = fingerprint.appRunning,
            installed = fingerprint.installed,
            serverRunning = fingerprint.serverRunning,
            hookRunning = fingerprint.hookRunning,
            hookAvailable = nativeMetrics.isNotEmpty(),
        )
        if (staleness == VersionStaleness.OK) {
            // 已恢复一致（如用户重启手机后 Hook 换到新版）：重置记忆。
            lastStaleFingerprint = null
            return
        }
        if (!shouldNotifyStale(lastStaleFingerprint, fingerprint)) return
        lastStaleFingerprint = fingerprint
        Log.w(
            TAG,
            "stale version detected ($staleness): " +
                "app=${fingerprint.appRunning} server=${fingerprint.serverRunning} " +
                "hook=${fingerprint.hookRunning} installed=${fingerprint.installed}"
        )
        runCatching { NotificationService.showSelfUpdatedNotification(ctx) }
            .onFailure { Log.w(TAG, "show stale version notification failed", it) }
    }

    val isServiceOpen: Boolean
        get() = _state.value == ServerState.RUNNING &&
                ServiceBootStateStore.shouldRun() &&
                HooksBridgeProvider.isMediaProviderConnected()

    /**
     * 兼容旧 UI 命名：仅表示本次 boot 内用户手动停止。
     */
    val isSessionManuallyStopped: Boolean
        get() = ServiceBootStateStore.isStopped() &&
                ServiceBootStateStore.source == BootTargetSource.MANUAL

    private fun supervisor(context: Context) =
        SupervisorFiles(context.createDeviceProtectedStorageContext().filesDir)

    internal fun markCheckingIfRequested() = synchronized(lifecycle) {
        if (ServiceBootStateStore.shouldRun()) {
            _state.compareAndSet(ServerState.STOPPED, ServerState.CHECKING)
        }
    }

    suspend fun start(source: StartSource, context: Context): Boolean =
        coordinate(context, source.toLaunchReason(), source)

    suspend fun recoverIfTargetRunning(
        context: Context,
        reason: LaunchReason = LaunchReason.RECOVERY,
    ): Boolean = coordinate(context, reason, null)

    private suspend fun coordinate(
        context: Context, reason: LaunchReason, source: StartSource?,
    ): Boolean = withContext(Dispatchers.IO) {
        ServiceBootStateStore.ensureInitialized(context)
        val app = context.applicationContext
        val request = synchronized(lifecycle) {
            if (source != null) {
                ServiceBootStateStore.setTarget(BootTargetState.RUNNING, source.toBootTargetSource())
                crashCount = 0
            }
            if (!ServiceBootStateStore.shouldRun()) return@withContext false
            if (reason == LaunchReason.BOOT && ServiceBootStateStore.source != BootTargetSource.BOOT) {
                return@withContext false
            }
            if (CleanerServerLauncher.isServerAlive()) {
                _state.value = ServerState.RUNNING
                return@withContext true
            }
            lifecycle.joinOrStart(
                start = { _state.value = ServerState.CHECKING },
                run = { generation ->
                    CleanerServerLauncher.launch(app, reason, onRoute = { existing ->
                        synchronized(lifecycle) {
                            if (isLaunchValid(generation)) {
                                _state.compareAndSet(ServerState.CHECKING,
                                    if (existing) ServerState.RECONNECTING else ServerState.STARTING)
                            }
                        }
                    }) { isLaunchValid(generation) }
                },
                finish = {
                    val alive = ServiceBootStateStore.shouldRun() && CleanerServerLauncher.isServerAlive()
                    _state.value = when {
                        !ServiceBootStateStore.shouldRun() -> ServerState.STOPPED
                        alive -> ServerState.RUNNING
                        else -> ServerState.FAILED
                    }
                    if (_state.value == ServerState.FAILED) scheduleRecovery(app)
                    alive
                },
            )
        }
        request.await()
    }

    suspend fun stop(source: StopSource) = withContext(Dispatchers.IO) {
        val context = checkNotNull(appContext)
        val previous = synchronized(lifecycle) {
            Log.i(TAG, "stop($source)")
            lifecycle.invalidate()
            ServiceBootStateStore.setTarget(BootTargetState.STOPPED, BootTargetSource.MANUAL)
            crashCount = 0
            _state.value = ServerState.STOPPED
            if (CleanerServerLauncher.isOwnerUser) supervisor(context).revoke()
            CleanerClient.detachCurrent()
        }
        if (previous != null && CleanerServerLauncher.isOwnerUser) {
            scope.launch { runCatching { previous.remote.exit() } }
        }
        Unit
    }

    fun onBinderReceived() = synchronized(lifecycle) {
        if (!ServiceBootStateStore.shouldRun() || !CleanerServerLauncher.isServerAlive()) return
        _state.value = ServerState.RUNNING
        lastConnectedAt = SystemClock.elapsedRealtime()
    }

    fun onBinderDied(): Unit = synchronized(lifecycle) {
        if (CleanerClient.connection != null) return
        if (!ServiceBootStateStore.shouldRun()) {
            _state.value = ServerState.STOPPED
            return
        }
        if (lifecycle.launching) return
        if (SystemClock.elapsedRealtime() - lastConnectedAt >= 60_000L) crashCount = 0
        _state.value = ServerState.FAILED
        appContext?.let { scheduleRecovery(it) }
    }

    private fun scheduleRecovery(context: Context) {
        if (!CleanerServerLauncher.isOwnerUser || ++crashCount > MAX_RECOVERY_RETRIES ||
            CleanerServerLauncher.rootDeniedAtLaunch) return
        val wait = backoffMillis(crashCount)
        val previous = lifecycle.generation
        scope.launch {
            delay(wait)
            if (isLaunchValid(previous) && !CleanerServerLauncher.isServerAlive()) {
                recoverIfTargetRunning(context)
            }
        }
    }

    fun onXposedConnected(changed: Boolean) {
        if (BuildConfig.DEBUG) Log.d(TAG, "onXposedConnected: $changed")
        // 已鉴权的注册可能早于 Application.onCreate，在主线程初始化完成后再检查。
        if (changed) Handler(Looper.getMainLooper()).post {
            val context = appContext ?: return@post
            if (XposedConnectionState.isConnected.value) BootStartup.onMediaConnected(context)
        }
    }

    fun reset() {
        if (BuildConfig.DEBUG) Log.i(TAG, "reset")
        crashCount = 0
        logcatDeadCount = 0
        _state.value = if (ServiceBootStateStore.shouldRun()) ServerState.FAILED else ServerState.STOPPED
    }

    private fun isLaunchValid(token: Long): Boolean =
        lifecycle.generation == token && ServiceBootStateStore.shouldRun()

    private fun backoffMillis(crash: Int): Long {
        val seconds = when {
            crash <= 0 -> 1L
            crash > 5 -> 30L
            else -> (1L shl (crash - 1)).coerceAtMost(30L)
        }
        return seconds * 1000
    }

    private fun StartSource.toBootTargetSource(): BootTargetSource = when (this) {
        StartSource.MANUAL -> BootTargetSource.MANUAL
        StartSource.NOTIFICATION -> BootTargetSource.NOTIFICATION
    }

    private fun StartSource.toLaunchReason(): LaunchReason = when (this) {
        StartSource.MANUAL -> LaunchReason.MANUAL
        StartSource.NOTIFICATION -> LaunchReason.NOTIFICATION
    }
}
