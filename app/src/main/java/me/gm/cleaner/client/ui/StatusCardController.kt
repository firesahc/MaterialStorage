package me.gm.cleaner.client.ui

import android.content.res.ColorStateList
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.client.CleanerServerLauncher
import me.gm.cleaner.client.OrchestratedLayerStatus
import me.gm.cleaner.client.OrchestratedRuntimeStatus
import me.gm.cleaner.client.ServerState
import me.gm.cleaner.client.ServerStateMachine
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.srPackages

/**
 * 状态卡视图引用：Fragment 在 onCreateView 中组装，onDestroyView 时 detach。
 */
data class StatusCardViews(
    val statusDot: ImageView?,
    val statusTitle: TextView?,
    val statusSubtitle: TextView?,
    val btnToggleServer: TextView?,
    val btnToggleStatusDetails: ImageView?,
    val statusDetails: View?,
    val l1Indicator: ImageView?,
    val l1Text: TextView?,
    val l2Indicator: ImageView?,
    val l2Text: TextView?,
    val l3Indicator: ImageView?,
    val l3Text: TextView?,
    val l4Indicator: ImageView?,
    val l4Text: TextView?,
    val l5Indicator: ImageView?,
    val l5Text: TextView?,
    val statusCause: TextView?,
)

internal val ServerState.awaitingConnection: Boolean
    get() = this == ServerState.CHECKING || this == ServerState.RECONNECTING

internal suspend fun <T : Any> readStatusWithRetry(
    isCurrent: () -> Boolean,
    wait: suspend (Long) -> Unit = { delay(it) },
    sample: suspend () -> T?,
): T? {
    repeat(3) { index ->
        if (index > 0) wait(300L * index)
        if (!isCurrent()) return null
        val result = sample()
        if (!isCurrent()) return null
        if (result != null) return result
    }
    return null
}

/** 状态卡单层行（ViewState 的一部分，与展示顺序一致）。 */
data class StatusLayerRow(
    val name: String,
    val stateText: String,
    val summary: String,
    val colorRes: Int,
)

/** 状态卡整体 ViewState：Controller 对外吐出的数据，Fragment 只做 collect + 转发。 */
data class StatusCardViewState(
    val title: String,
    val subtitle: String,
    val rows: List<StatusLayerRow>,
    val cause: String?,
    val dotIconRes: Int,
    val dotColorRes: Int,
    val toggleLabel: String,
    val detailsAvailable: Boolean,
    val manuallyStopped: Boolean,
    val toggleEnabled: Boolean = true,
)

/**
 * 状态卡控制器：持有 [CleanerClient.getOrchestratedStatus] 数据源，承接生命周期守卫。
 *
 * 职责边界：
 * - 数据源：后台拉取 orchestratedStatus（IO 线程），回主线程后经守卫渲染；
 * - 守卫：[guard]（Fragment 传入 `{ isAdded }`）与 views 存活检查替代原
 *   `if (!isAdded) return` / `requireContext()`，未通过时直接丢弃；
 * - 文案/色值计算全部委托 [ServiceStatusFormatter]（纯函数），本类只做 View 绑定；
 * - 不持有 Fragment / Context；View 引用经 [attach]/[detach] 与视图生命周期对齐。
 *
 * 外部依赖（启动授权状态 / srPackages / 手动停止标记）以 lambda 注入，单测可替换。
 */
class StatusCardController(
    private val strings: StatusStrings,
    private val getOrchestratedStatus: () -> OrchestratedRuntimeStatus? = {
        CleanerClient.connection?.uiSnapshot?.sample(CleanerClient.PING_TIMEOUT_MS)
    },
    private val isRoot: () -> Boolean = { CleanerServerLauncher.rootDeniedAtLaunch.not() },
    private val configuredCount: () -> Int = { ConfiguredPolicyStoreProvider.instance.srPackages.size },
    private val isManuallyStopped: () -> Boolean = { ServerStateMachine.isSessionManuallyStopped },
    private val guard: () -> Boolean = { true },
    private val appVersionCode: () -> Long = { 0L },
    private val installedVersionCode: () -> Long = { 0L },
    private val connectionToken: () -> Any? = { CleanerClient.connection },
) {
    var orchestratedStatus: OrchestratedRuntimeStatus? = null
        private set

    var isExpanded: Boolean = false

    private var views: StatusCardViews? = null
    private var detailsAvailable = false
    private var refreshJob: Job? = null
    private var snapshotFailed = false
    private var snapshotOwner: Any? = null

    private fun clearSnapshot() {
        refreshJob?.cancel()
        refreshJob = null
        orchestratedStatus = null
        snapshotOwner = null
        snapshotFailed = false
    }

    fun attach(v: StatusCardViews) {
        views = v
        renderDetailsExpansion()
    }

    fun detach() {
        clearSnapshot()
        views = null
    }

    /** 展开/收起切换：详情不可用时忽略。 */
    fun toggleExpansion() {
        if (!detailsAvailable) return
        isExpanded = !isExpanded
        renderDetailsExpansion()
    }

    /**
     * 后台刷新 orchestratedStatus，回主线程后按给定输入渲染。
     * 调用方（Fragment collect 回调）只负责转发当前 serverState / xposed 状态。
     */
    fun refresh(
        scope: CoroutineScope,
        serverState: ServerState,
        xposedConnected: Boolean,
    ) {
        // 立即显示连接阶段。旧 Binder 的慢回包不得覆盖新的连接状态。
        if (serverState == ServerState.RUNNING) {
            val owner = connectionToken()
            if (snapshotOwner !== owner) clearSnapshot()
            snapshotOwner = owner
            snapshotFailed = false
        }
        render(serverState, xposedConnected)
        if (serverState != ServerState.RUNNING) return
        refreshJob?.cancel()
        val owner = snapshotOwner
        refreshJob = scope.launch {
            // 首帧的生命周期、配置与状态流会连续要求刷新，合并同一轮的请求。
            yield()
            val status = readStatusWithRetry(
                isCurrent = { connectionToken() === owner },
                sample = { withContext(Dispatchers.IO) { getOrchestratedStatus() } },
            )
            if (connectionToken() !== owner) return@launch
            orchestratedStatus = status
            snapshotFailed = status == null
            render(serverState, xposedConnected)
        }
    }

    /**
     * 组装 ViewState 并绑定到已 attach 的视图。
     * 守卫未通过（Fragment 不在位 / 视图已销毁）时返回 null 并丢弃。
     */
    fun render(serverState: ServerState, xposedConnected: Boolean): StatusCardViewState? {
        if (serverState != ServerState.RUNNING || snapshotOwner !== connectionToken()) clearSnapshot()
        if (!guard()) return null
        val v = views ?: return null
        val state = buildViewState(serverState, xposedConnected)
        bind(v, state)
        if (BuildConfig.DEBUG) {
            Log.d("MC/StatusCard", "phase=$serverState health=${orchestratedStatus?.health} enabled=${state.toggleEnabled}")
        }
        return state
    }

    /** 纯组装（不碰 View）：供单测与 render 复用。 */
    fun buildViewState(serverState: ServerState, xposedConnected: Boolean): StatusCardViewState {
        val s = strings
        val configured = configuredCount()
        if (isManuallyStopped()) {
            val (dotIcon, dotColor) =
                R.drawable.ic_baseline_error_24 to android.R.color.holo_orange_dark
            return StatusCardViewState(
                title = ServiceStatusFormatter.stoppedTitle(s),
                subtitle = ServiceStatusFormatter.stoppedSubtitle(s, configured),
                rows = emptyList(),
                cause = null,
                dotIconRes = dotIcon,
                dotColorRes = dotColor,
                toggleLabel = s.get(R.string.btn_start_service),
                detailsAvailable = false,
                manuallyStopped = true,
            )
        }

        val toggleLabel = ServiceStatusFormatter.toggleLabel(s, serverState)
        val failed = serverState == ServerState.RUNNING && snapshotFailed
        if (serverState.awaitingConnection || failed) {
            val (dotIcon, dotColor) = ServiceStatusFormatter.fallbackDotRes(serverState)
            return StatusCardViewState(
                title = if (failed) s.get(R.string.service_snapshot_failed)
                    else s.get(ServiceStatusFormatter.fallbackTitleRes(serverState)),
                subtitle = if (failed) s.get(R.string.service_snapshot_refresh)
                    else ServiceStatusFormatter.fallbackSubtitle(s, serverState, configured),
                rows = emptyList(),
                cause = null,
                dotIconRes = dotIcon,
                dotColorRes = dotColor,
                toggleLabel = toggleLabel,
                detailsAvailable = false,
                manuallyStopped = false,
                toggleEnabled = !serverState.awaitingConnection,
            )
        }
        val rootAvailable = isRoot()
        val orchestrated = orchestratedStatus.takeIf { serverState == ServerState.RUNNING }
        if (orchestrated == null) {
            val layerNames = layerNames()
            val fallbackRows = ServiceStatusFormatter.fallbackRows(s, serverState, rootAvailable, xposedConnected)
            val rows = layerNames.zip(fallbackRows) { name, row ->
                StatusLayerRow(
                    name = name,
                    stateText = ServiceStatusFormatter.stateLabel(s, row.state),
                    summary = row.summary,
                    colorRes = ServiceStatusFormatter.layerColorRes(row.state),
                )
            }
            val (dotIcon, dotColor) = ServiceStatusFormatter.fallbackDotRes(serverState)
            return StatusCardViewState(
                title = s.get(ServiceStatusFormatter.fallbackTitleRes(serverState)),
                subtitle = ServiceStatusFormatter.fallbackSubtitle(s, serverState, configured),
                rows = rows,
                cause = ServiceStatusFormatter.fallbackCause(s, serverState, rootAvailable, xposedConnected),
                dotIconRes = dotIcon,
                dotColorRes = dotColor,
                toggleLabel = toggleLabel,
                detailsAvailable = true,
                manuallyStopped = false,
            )
        }

        val layerNames = layerNames()
        val layers = listOf(
            orchestrated.vfs,
            orchestrated.mediaProviderJavaHook,
            orchestrated.fuseNativeHook,
            orchestrated.dataBus,
            orchestrated.controlPlane,
        )
        val summaries = listOf(
            ServiceStatusFormatter.vfsSummary(s, orchestrated.vfs, configured),
            ServiceStatusFormatter.hookSummary(s, orchestrated.mediaProviderJavaHook),
            ServiceStatusFormatter.nativeSummary(s, orchestrated.fuseNativeHook),
            ServiceStatusFormatter.dataBusSummary(s, orchestrated.dataBus),
            ServiceStatusFormatter.controlPlaneSummary(s, orchestrated.controlPlane),
        )
        val rows = layerNames.zip(layers.zip(summaries)) { name, (layer, summary) ->
            StatusLayerRow(
                name = name,
                stateText = ServiceStatusFormatter.stateLabel(s, layer.state),
                summary = summary,
                colorRes = ServiceStatusFormatter.layerColorRes(layer.state),
            )
        }
        val namedLayers: List<Pair<String, OrchestratedLayerStatus>> = layerNames.zip(layers)
        val (dotIcon, dotColor) = ServiceStatusFormatter.statusIconRes(orchestrated.health)
        // 版本过期优先于层状态问题：静默失效比可见降级更需要用户动作（重启手机）。
        val staleCause = ServiceStatusFormatter.staleCause(
            s,
            orchestrated.controlPlane.metrics,
            orchestrated.fuseNativeHook.metrics,
            appVersionCode(),
            installedVersionCode(),
            xposedConnected,
        )
        return StatusCardViewState(
            title = ServiceStatusFormatter.orchestratedTitle(s, orchestrated.health, configured),
            subtitle = ServiceStatusFormatter.topSummary(s, orchestrated, configured),
            rows = rows,
            cause = staleCause ?: ServiceStatusFormatter.firstProblem(s, namedLayers),
            dotIconRes = dotIcon,
            dotColorRes = dotColor,
            toggleLabel = toggleLabel,
            detailsAvailable = true,
            manuallyStopped = false,
        )
    }

    private fun layerNames(): List<String> = listOf(
        strings.get(R.string.runtime_layer_vfs),
        strings.get(R.string.runtime_layer_media_provider_hook),
        strings.get(R.string.runtime_layer_fuse_native),
        strings.get(R.string.runtime_layer_databus),
        strings.get(R.string.runtime_layer_control_plane),
    )

    private fun bind(v: StatusCardViews, state: StatusCardViewState) {
        v.statusTitle?.text = state.title
        v.statusSubtitle?.text = state.subtitle
        v.btnToggleServer?.text = state.toggleLabel
        v.btnToggleServer?.isEnabled = state.toggleEnabled

        detailsAvailable = state.detailsAvailable
        renderDetailsExpansion()

        val indicators = listOf(
            v.l1Indicator to v.l1Text,
            v.l2Indicator to v.l2Text,
            v.l3Indicator to v.l3Text,
            v.l4Indicator to v.l4Text,
            v.l5Indicator to v.l5Text,
        )
        if (state.manuallyStopped) {
            v.statusCause?.visibility = View.GONE
        } else {
            indicators.forEachIndexed { index, (indicator, text) ->
                val row = state.rows.getOrNull(index) ?: return@forEachIndexed
                val ctx = text?.context ?: indicator?.context ?: return@forEachIndexed
                indicator?.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, row.colorRes)
                )
                text?.text = ServiceStatusFormatter.rowText(row.name, row.stateText, row.summary)
                text?.setTextColor(ContextCompat.getColor(ctx, row.colorRes))
            }
            v.statusCause?.visibility = if (state.cause == null) View.GONE else View.VISIBLE
            v.statusCause?.text = state.cause
        }

        val dotCtx = v.statusDot?.context ?: v.statusTitle?.context ?: return
        v.statusDot?.setImageResource(state.dotIconRes)
        v.statusDot?.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(dotCtx, state.dotColorRes)
        )
    }

    private fun renderDetailsExpansion() {
        val v = views ?: return
        val showDetails = detailsAvailable && isExpanded
        v.statusDetails?.visibility = if (showDetails) View.VISIBLE else View.GONE
        v.btnToggleStatusDetails?.apply {
            visibility = if (detailsAvailable) View.VISIBLE else View.INVISIBLE
            isEnabled = detailsAvailable
            isClickable = detailsAvailable
            isFocusable = detailsAvailable
            rotationX = if (isExpanded) 180F else 0F
            contentDescription = context.getString(
                if (isExpanded) {
                    R.string.status_details_collapse
                } else {
                    R.string.status_details_expand
                },
            )
        }
    }
}
