package me.gm.cleaner.client.ui

import android.app.Application
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.client.BehaviorSettings
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.ServicePreferences
import me.gm.cleaner.core.config.getUninstalledReadOnlyPackages
import me.gm.cleaner.core.config.getUninstalledSrPackages
import me.gm.cleaner.core.config.toPolicyRuleIndex
import me.gm.cleaner.util.PermissionUtils

abstract class AppListViewModelBase(application: Application) :
    BaseServiceSettingsViewModel(application) {

    protected val _appsFlow: MutableStateFlow<AppListState> =
        MutableStateFlow(AppListState.Loading)

    protected val _uninstalledPackagesLiveData: MutableLiveData<List<String>> =
        MutableLiveData<List<String>>(emptyList())
    val uninstalledPackagesLiveData: LiveData<List<String>>
        get() = _uninstalledPackagesLiveData

    val appsFlow: Flow<AppListState> = combine(
        _appsFlow, _isSearchingFlow, _queryTextFlow
    ) { state, isSearching, queryText ->
        when (state) {
            is AppListState.Loading -> return@combine AppListState.Loading
            is AppListState.Error -> return@combine state
            else -> {}
        }
        // 在单次转换内部处理异常，后续搜索、筛选和重试仍可继续发射。
        AppListLoadPlan.attempt {
            filteredState((state as AppListState.Done).list, isSearching, queryText)
        }.getOrElse { loadError("filter", it) }
    }.flowOn(Dispatchers.Default)

    private fun filteredState(
        list: List<AppListModel>, isSearching: Boolean, queryText: String
    ): AppListState.Done {
        var sequence = list.asSequence()
        if (ServicePreferences.isHideSystemApp) {
            sequence = sequence.filter {
                it.packageInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0
            }
        }
        if (ServicePreferences.isHideDisabledApp) {
            sequence = sequence.filter {
                it.packageInfo.applicationInfo.enabled
            }
        }
        if (ServicePreferences.isHideNoStoragePermissionApp) {
            sequence = sequence.filter {
                PermissionUtils.containsStoragePermissions(it.packageInfo)
            }
        }
        if (isSearching) {
            sequence = sequence.filter {
                it.label.contains(queryText, true) ||
                        it.packageInfo.packageName.contains(queryText, true) ||
                        (it.packageInfo.sharedUserId ?: "").contains(queryText, true)
            }
        }
        sequence = sequence.sortedWith(
            buildAppListComparator(
                ServicePreferences.sortBy,
                ServicePreferences.ruleCount,
                ServicePreferences.mountState
            )
        )
        return AppListState.Done(sequence.toList())
    }

    /** 主界面只显示已配置应用，预取它们的图标收益高；全部应用选择页应关闭。 */
    protected open val shouldPreloadIcons: Boolean = true

    private val request = AppListLoadRequest(viewModelScope) { loadAppsOnce() }

    protected suspend fun loadAppsCommon(): Boolean = request.await()

    private fun loadError(stage: String, error: Throwable): AppListState.Error {
        Log.e("MC/AppList", "stage=$stage failed: ${error.javaClass.simpleName}")
        if (BuildConfig.DEBUG) Log.e("CleanerTest", "Failed to load apps at $stage", error)
        return AppListState.Error(error.javaClass.simpleName)
    }

    private suspend fun loadAppsOnce(): Boolean {
        _appsFlow.value = AppListState.Loading
        _uninstalledPackagesLiveData.value = emptyList()
        val result = AppListLoadPlan.attempt {
            AppListLoader(context = getApplication()).load(preloadIcons = shouldPreloadIcons)
        }.getOrElse {
            currentCoroutineContext().ensureActive()
            _appsFlow.value = loadError("load", it)
            return false
        }
        currentCoroutineContext().ensureActive()
        _appsFlow.value = AppListState.Done(result.list)

        // 清理建议是可选信息，检查失败不能阻断列表，也不能将空快照误判为全量卸载。
        val uninstalled = AppListLoadPlan.attempt {
            AppListLoadPlan.uninstalledCandidates(result.isFullList, result.list.size) {
                val installed = result.list.mapTo(HashSet()) { it.packageInfo.packageName }
                val store = ConfiguredPolicyStoreProvider.instance
                if (!BehaviorSettings.ready.value) return@uninstalledCandidates emptyList()
                val behavior = BehaviorSettings.state.value
                (store.getUninstalledSrPackages(installed) +
                        store.getUninstalledReadOnlyPackages(installed) +
                        behavior.hiddenRecordPackages + behavior.recordingExcludedPackages +
                        behavior.suppressedPromptPackages - installed).distinct()
            }
        }.getOrElse {
            Log.w("MC/AppList", "Skipped uninstall check: ${it.javaClass.simpleName}")
            emptyList()
        }
        if (uninstalled.isNotEmpty()) {
            _uninstalledPackagesLiveData.value = uninstalled.toMutableList()
        }
        return result.isFullList
    }

    /** 策略快照或偏好变化后的统一刷新入口：先防抖，再决定增量/全量。 */
    fun onPolicyChanged() {
        schedulePolicyRefresh()
    }

    private fun schedulePolicyRefresh() {
        configChangeJob?.cancel()
        configChangeJob = viewModelScope.launch {
            delay(200)
            request.refreshPolicy(::applyCurrentPolicy)
        }
    }

    /** 仅在增量结果因旧列表失效而未发布时返回 false。 */
    private suspend fun applyCurrentPolicy(): Boolean {
        val value = _appsFlow.value
        if (value !is AppListState.Done) return true
        val next = AppListLoadPlan.attempt {
            val counts = ConfiguredPolicyStoreProvider.instance.snapshots.value.toPolicyRuleIndex()
            val currentNames = value.list.mapTo(HashSet()) { it.packageInfo.packageName }
            if (!currentNames.containsAll(counts.configuredPackages)) {
                loadAppsCommon()
                // 本地列表可能始终缺包，单次变更不得因此反复扫描。
                return true
            }
            val updated = AppListLoader(context = getApplication()).updateRuleCount(value.list, counts)
            AppListState.Done(updated)
        }.getOrElse { loadError("policy", it) }
        // 增量查询期间若发生整表刷新，旧结果不得覆盖新的加载或终态。
        currentCoroutineContext().ensureActive()
        return _appsFlow.compareAndSet(value, next)
    }

    private val prefsObserver = Observer<SharedPreferences> { schedulePolicyRefresh() }
    private var configChangeJob: Job? = null

    init {
        ServicePreferences.preferencesChangeLiveData.observeForever(prefsObserver)
        viewModelScope.launch {
            ConfiguredPolicyStoreProvider.instance.snapshots.drop(1).collect { schedulePolicyRefresh() }
        }
    }

    override fun onCleared() {
        ServicePreferences.preferencesChangeLiveData.removeObserver(prefsObserver)
        configChangeJob?.cancel()
        super.onCleared()
    }
}
