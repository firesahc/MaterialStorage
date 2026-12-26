package me.gm.cleaner.client

import android.content.Context
import android.content.pm.PackageInfo
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import android.os.Bundle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.model.LayerStatus
import me.gm.cleaner.model.PackageStatus
import me.gm.cleaner.server.ICleanerService

data class OrchestratedLayerStatus(
    val state: String = "UNAVAILABLE",
    val lastError: String? = null,
    val metrics: Map<String, String> = emptyMap(),
) {
    val isHealthy: Boolean
        get() = state == "HEALTHY"

    val isUnavailable: Boolean
        get() = state == "UNAVAILABLE"
}

data class OrchestratedRuntimeStatus(
    val health: String = "CRITICAL",
    val vfs: OrchestratedLayerStatus = OrchestratedLayerStatus(),
    val mediaProviderJavaHook: OrchestratedLayerStatus = OrchestratedLayerStatus(),
    val fuseNativeHook: OrchestratedLayerStatus = OrchestratedLayerStatus(),
    val dataBus: OrchestratedLayerStatus = OrchestratedLayerStatus(),
    val controlPlane: OrchestratedLayerStatus = OrchestratedLayerStatus(),
) {
    val isHealthy: Boolean
        get() = health == "HEALTHY"
}

object CleanerClient {
    /** 存活探测超时：超过此时长仍未返回即判定 server 假死。 */
    const val PING_TIMEOUT_MS: Long = 3_000L

    private val _serverVersionLiveData: MutableLiveData<Int> = MutableLiveData(-1)
    val serverVersionLiveData: LiveData<Int> = _serverVersionLiveData
    var serverVersion: Int
        get() = _serverVersionLiveData.value ?: -1
        private set(value) {
            _serverVersionLiveData.postValue(value)
        }

    internal class Connection(
        val binder: IBinder,
        val token: String?,
        val pid: Int,
        val recipient: IBinder.DeathRecipient,
    ) {
        val remote: ICleanerService = ICleanerService.Stub.asInterface(binder)
        val ping = BinderProbe { binder.pingBinder() }
        val observer = BinderProbe { remote.serverException }
        val snapshot = BinderProbe { getOrchestratedStatus(remote) }
        // 首页刷新不能占用监督器的探测槽，否则会误报健康探测失败。
        val uiSnapshot = BinderProbe { getOrchestratedStatus(remote) }
        val configuration = BinderProbe {
            if (connection === this) runCatching { remote.notifySrChanged() }
            if (connection === this) runCatching { remote.notifyReadOnlyChanged() }
            Unit
        }
    }

    // 即使极快重连令 RUNNING 未发生可观察的变化，也要让首页切换至新连接。
    private val activeConnection = MutableStateFlow<Connection?>(null)
    internal val connections = activeConnection.asStateFlow()
    internal val connection: Connection? get() = activeConnection.value
    val service: ICleanerService? get() = connection?.remote

    @Synchronized
    internal fun detach(expected: Connection): Boolean {
        if (connection !== expected) return false
        activeConnection.value = null
        runCatching { expected.binder.unlinkToDeath(expected.recipient, 0) }
        serverVersion = -1
        return true
    }

    fun pingBinder(): Boolean = connection?.binder?.pingBinder() == true

    @Synchronized
    internal fun detachCurrent(): Connection? = connection?.also { detach(it) }

    fun isServiceOpen(): Boolean = ServiceBootStateStore.shouldRun() &&
            pingBinder() && HooksBridgeProvider.isMediaProviderConnected()

    fun onBinderReceived(
        context: Context, newBinder: IBinder, extras: Bundle, fromRootProvider: Boolean = false,
    ) {
        val files = SupervisorFiles(context.createDeviceProtectedStorageContext().filesDir)
        val token = extras.getString("mc_supervisor")
        val pid = extras.getInt("mc_child")
        val attached = synchronized(this) {
            if (!ServiceBootStateStore.shouldRun()) return
            if (connection?.binder == newBinder) return
            if (!CleanerServerLauncher.isOwnerUser) {
                // 次用户不能读取主用户控制文件，仅接受经过 Provider 调用方检查的 Root 回传。
                if (!fromRootProvider) return
            } else if (token != null) {
                if (pid <= 1 || token != files.current() || !files.held()) return
            } else if (files.held()) return // 未监督的旧版只允许在升级过渡期连接
            if (connection?.binder?.isBinderAlive == true) return
            lateinit var candidate: Connection
            candidate = Connection(newBinder, token, pid) {
                if (detach(candidate)) ServerStateMachine.onBinderDied()
            }
            try {
                newBinder.linkToDeath(candidate.recipient, 0)
            } catch (_: android.os.RemoteException) {
                return
            }
            connection?.let { detach(it) }
            activeConnection.value = candidate
            candidate
        }
        ServerStateMachine.onBinderReceived()
        BinderProbe.execute {
            val version = runCatching { attached.remote.serverVersion }.getOrDefault(-1)
            synchronized(this) {
                if (connection === attached) serverVersion = version
            }
        }
    }

    /**
     * 区分“Binder/服务不可用或 RPC 失败”与“服务端合法空列表”。
     * 不可用时返回 null；服务端正常返回空时返回 emptyList()。
     */
    fun getInstalledPackagesOrNull(flags: Int): List<PackageInfo>? = try {
        if (service == null) null else service?.getInstalledPackages(flags)?.list
    } catch (e: Exception) {
        Log.w("MC/Test", "getInstalledPackagesOrNull: failed", e)
        null
    }

    /**
     * 区分“Binder/服务不可用或 RPC 失败”与“服务端合法空 map”。
     */
    fun getSrPackagesStatusOrNull(flags: Int): Map<String, PackageStatus>? = try {
        if (service == null) null else service?.getSrPackagesStatus(flags)
    } catch (e: Exception) {
        Log.w("MC/Test", "getSrPackagesStatusOrNull: failed", e)
        null
    }

    val mountedDirs: List<String>
        get() = try {
            if (pingBinder()) service?.mountedDirs ?: emptyList() else emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }

    /**
     * 状态面轮询 serverException（AIDL getServerException 已存在，无需新增接口）。
     *
     * 语义（见 CleanerService.getServerException）：
     * - 0=正常，2=观察器局部恢复耗尽或处理阻塞，3=尚未观测到 AmStart（启动期）。
     * - Binder 异常/连接缺失返回 null（未知），调用方不得将其计为异常。
     */
    fun getServerException(): Int? = try {
        service?.serverException
    } catch (e: Exception) {
        Log.w("MC/Test", "getServerException: failed", e)
        null
    }

    fun getOrchestratedStatus(): OrchestratedRuntimeStatus? = getOrchestratedStatus(service)

    private fun getOrchestratedStatus(remote: ICleanerService?): OrchestratedRuntimeStatus? {
        val status = try {
            remote?.orchestratedStatus
        } catch (e: Exception) {
            Log.w("MC/Test", "getOrchestratedStatus: failed", e)
            null
        } ?: return null
        return OrchestratedRuntimeStatus(
            health = status.health ?: "CRITICAL",
            vfs = status.vfs.toRuntimeLayer(),
            mediaProviderJavaHook = status.mediaProviderJavaHook.toRuntimeLayer(),
            fuseNativeHook = status.fuseNativeHook.toRuntimeLayer(),
            dataBus = status.dataBus.toRuntimeLayer(),
            controlPlane = status.controlPlane.toRuntimeLayer(),
        )
    }

    /**
     * 已安装包的版本号；读不到时返回 0（按未知处理，不判 stale）。
     *
     * 版本对账的唯一版本来源：状态卡与后台版本过期检测共用，避免各处
     * 重复 PackageManager 查询逻辑导致口径分叉。
     */
    fun installedVersionCode(context: Context): Long = runCatching {
        val pm = context.packageManager
        val name = context.packageName
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            pm.getPackageInfo(name, 0).longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(name, 0).versionCode.toLong()
        }
    }.getOrDefault(0L)

    fun resetConnection() {
        val current = connection ?: return
        if (!current.binder.isBinderAlive && detach(current)) ServerStateMachine.onBinderDied()
    }

    /** 等待 Binder 就绪，最多重试 [maxRetries] 次，每次间隔 [delayMs] */
    suspend fun waitForBinder(maxRetries: Int = 20, delayMs: Long = 500): Boolean {
        var retries = 0
        while (!pingBinder() && retries < maxRetries) {
            delay(delayMs)
            retries++
        }
        return pingBinder()
    }

    private fun LayerStatus?.toRuntimeLayer(): OrchestratedLayerStatus {
        if (this == null) return OrchestratedLayerStatus()
        val keys = metricKeys ?: emptyArray()
        val values = metricValues ?: emptyArray()
        val metrics = keys.indices.associate { index ->
            keys[index] to values.getOrElse(index) { "" }
        }
        return OrchestratedLayerStatus(
            state = state ?: "UNAVAILABLE",
            lastError = lastError?.takeIf { it.isNotBlank() && it != "null" },
            metrics = metrics,
        )
    }
}
