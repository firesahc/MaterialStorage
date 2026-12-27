package me.gm.cleaner.client.ui

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import me.gm.cleaner.client.BehaviorSettings
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.BuildConfig
import me.gm.cleaner.R
import me.gm.cleaner.client.CleanerClient
import me.gm.cleaner.core.common.RuntimeFileUtils
import me.gm.cleaner.core.config.ConfiguredPolicyStoreProvider
import me.gm.cleaner.core.config.PolicyRuleIndex
import me.gm.cleaner.core.config.ServicePreferences
import me.gm.cleaner.core.config.policyRuleIndex
import me.gm.cleaner.dao.AppLabelCache
import me.gm.cleaner.model.FileSystemEvent
import me.gm.cleaner.model.FileSystemRecordContract
import me.gm.cleaner.server.IFileChangeObserver
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.io.path.Path
import kotlin.io.path.pathString

class FileSystemRecordViewModel(application: Application) :
    BaseServiceSettingsViewModel(application) {
    private val packageInfoCache = HashMap<String, PackageInfo?>()
    private var policyIndex: PolicyRuleIndex? = null

    /** 当前映射使用的只读策略索引；首次使用或失效时构建一次，之后按包名查表。 */
    private fun ensurePolicyIndex(): PolicyRuleIndex =
        policyIndex ?: ConfiguredPolicyStoreProvider.instance.policyRuleIndex()
            .also { policyIndex = it }

    private fun packageInfoFor(packageName: String): PackageInfo? {
        if (packageInfoCache.containsKey(packageName)) {
            return packageInfoCache[packageName]
        }
        val value = try {
            CleanerClient.service?.getPackageInfo(
                packageName, PackageManager.GET_PERMISSIONS
            )
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("CleanerTest", "mapEvent: getPackageInfo failed", e)
            null
        }
        packageInfoCache[packageName] = value
        return value
    }

    /** 只在单线程 dispatcher 上调用，避免对 PackageInfo 缓存加锁。 */
    private fun mapEvent(event: FileSystemEvent): FileSystemRecordModel {
        val pi = packageInfoFor(event.packageName)
        val readOnlyPaths = ensurePolicyIndex().readOnlyPaths(
            event.packageName,
            RuntimeFileUtils.extractUserIdFromPath(event.path),
        )
        return FileSystemRecordModel(
            event,
            pi,
            if (pi == null) null else AppLabelCache.getPackageLabel(pi),
            readOnlyPaths.contains(event.path) ||
                    readOnlyPaths.contains(Path(event.path).parent.pathString),
        )
    }

    private val _fileSystemRecordLiveData: MutableLiveData<FileSystemRecordState> =
        MutableLiveData<FileSystemRecordState>(FileSystemRecordState.Loading)
    val fileSystemRecordLiveData: LiveData<FileSystemRecordState>
        get() = _fileSystemRecordLiveData
    private val dispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    // 查询切换可能来自主线程或清理对话框的 IO 线程。游标和列表只在 dispatcher 上使用。
    private var queryScope: CoroutineScope? = null
    private var activeFilter: Filter? = null
    private var displayedFilter: Filter? = null
    private var history: RecordHistory<FileSystemEvent>? = null
    private lateinit var records: RecordListBuffer<FileSystemRecordModel>
    private var cleared = false

    @Synchronized
    private fun launchQueryTask(
        opening: Boolean = false,
        block: CoroutineScope.() -> Unit,
    ) {
        val scope = queryScope ?: return
        scope.launch {
            if (!opening && history == null) return@launch
            try {
                block()
            } catch (e: IOException) {
                // 已声明还有数据却收到空页，可能是 Binder 读取失败，等待用户重试。
                if (BuildConfig.DEBUG) Log.w("CleanerTest", "Record page unavailable", e)
                synchronized(this@FileSystemRecordViewModel) {
                    if (scope === queryScope) {
                        val reason = if (opening) R.string.record_query_failed else R.string.record_page_failed
                        publish(scope, FileSystemRecordState.Unavailable(reason))
                        cancelQuery()
                    }
                }
            }
        }
    }

    @Synchronized
    private fun publish(scope: CoroutineScope, state: FileSystemRecordState) {
        scope.ensureActive()
        _fileSystemRecordLiveData.postValue(state)
    }

    private fun CoroutineScope.loadMoreForRequestedSize(size: Int): List<FileSystemRecordModel> {
        return checkNotNull(history).read(this, size).map {
            ensureActive()
            mapEvent(it)
        }
    }

    private fun CoroutineScope.loadMoreInternal(size: Int): List<FileSystemRecordModel> {
        val fileSystemRecords = mutableListOf<FileSystemRecordModel>()
        var ultimatelyRequestedSize = size
        while (fileSystemRecords.size < ultimatelyRequestedSize) {
            val fileSystemRecord = loadMoreForRequestedSize(size)
            if (fileSystemRecord.isEmpty()) {
                break
            }
            fileSystemRecords += fileSystemRecord
            val packageName = fileSystemRecord[0].event.packageName
            if (fileSystemRecord.size == size &&
                fileSystemRecords.size < 10 * size &&
                fileSystemRecord.all { it.event.packageName == packageName }
            ) {
                ultimatelyRequestedSize += size
            }
        }
        return fileSystemRecords
    }

    fun loadMore() {
        launchQueryTask {
            if (checkNotNull(history).remaining == 0) return@launchQueryTask
            publish(this, FileSystemRecordState.LoadingMore(-1))
            records.appendHistory(loadMoreInternal(LOAD_SIZE))
            records.publishSnapshot()
        }
    }

    fun loadAll() {
        // 与 loadMore 串行使用同一游标，不取消已读但尚未映射完的页或待刷新的事件。
        launchQueryTask {
            val unloadedSize = checkNotNull(history).remaining
            if (unloadedSize == 0) return@launchQueryTask
            var loaded = 0
            while (loaded < unloadedSize) {
                val batchSize = minOf(LOAD_ALL_BATCH_SIZE, unloadedSize - loaded)
                val batch = loadMoreForRequestedSize(batchSize)
                if (batch.isEmpty()) {
                    break
                }
                records.appendHistory(batch)
                loaded += batch.size
                publish(this, FileSystemRecordState.LoadingMore(100 * loaded / unloadedSize))
            }
            records.publishSnapshot()
        }
    }

    @Synchronized
    private fun cancelQuery() {
        val scope = queryScope ?: return
        queryScope = null
        activeFilter = null
        displayedFilter = null
        scope.cancel()
        // 与查询任务使用同一队列，排在旧查询返回之后、新查询打开之前。
        dispatcher.executor.execute {
            history?.close()
            history = null
        }
    }

    @Synchronized
    fun setLoading() {
        if (cleared) return
        cancelQuery()
        _fileSystemRecordLiveData.postValue(FileSystemRecordState.Loading)
    }

    @Synchronized
    fun reload() {
        if (cleared) return
        cancelQuery()
        val scope = CoroutineScope(SupervisorJob(viewModelScope.coroutineContext[Job]) + dispatcher)
        queryScope = scope
        val filter = currentFilter()
        activeFilter = filter
        launchQueryTask(opening = true) {
            val t0 = SystemClock.elapsedRealtime()
            packageInfoCache.clear()
            policyIndex = null
            ensureActive()

            val service = filter?.connection?.remote
            if (filter == null || service == null || filter.connection !== CleanerClient.connection) {
                if (BuildConfig.DEBUG) Log.e("CleanerTest", "FileSystemRecord.reload: server not ready")
                publish(this, FileSystemRecordState.Unavailable(R.string.filesystem_record_service_unavailable))
                return@launchQueryTask
            }

            records = RecordListBuffer(scope) { publish(scope, FileSystemRecordState.Done(it, filter)) }
            if (!BehaviorSettings.ready.value) {
                publish(this, FileSystemRecordState.Unavailable(R.string.record_config_failed))
                return@launchQueryTask
            }
            val cursor = try {
                service.queryFilteredRecords(filter.hideSpecific, filter.text, filter.revision)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.e("CleanerTest", "FileSystemRecord.reload: query failed", e)
                publish(this, FileSystemRecordState.Unavailable(R.string.record_query_failed))
                return@launchQueryTask
            } ?: run {
                publish(this, FileSystemRecordState.Unavailable(R.string.record_query_failed))
                return@launchQueryTask
            }
            val t1 = SystemClock.elapsedRealtime()
            history = RecordHistory(cursor.count, cursor::load, cursor::close)
            ensureActive()
            // 一次快照建索引，之后每条记录只做内存查表。
            policyIndex = ConfiguredPolicyStoreProvider.instance.policyRuleIndex()
            records.appendHistory(loadMoreInternal(LOAD_SIZE))
            val t2 = SystemClock.elapsedRealtime()
            Log.i(
                "MC/Record",
                "reload: records=${records.historySize} query=${t1 - t0}ms" +
                    " map=${t2 - t1}ms total=${t2 - t0}ms",
            )
            records.publishSnapshot()
        }
    }

    private val _checkedFilterAppsFlow = combine(BehaviorSettings.state, BehaviorSettings.ready) { state, ready ->
        if (ready) state.displayRevision else null
    }.distinctUntilChanged()
    val checkedFilterApps: Set<String> get() = BehaviorSettings.state.value.hiddenRecordPackages

    class Filter internal constructor(
        internal val connection: CleanerClient.Connection,
        val hideSpecific: Boolean, val text: String, val revision: String,
    )

    private fun currentFilter() = CleanerClient.connection?.let {
        Filter(it, isHideAppSpecificStorage, if (isSearching) queryText else "",
            BehaviorSettings.state.value.displayRevision)
    }

    @Synchronized
    fun markDisplayed(filter: Filter) {
        if (activeFilter === filter) displayedFilter = filter
    }

    // 只接受完成列表提交的那次查询。防抖、服务重连、重载时拒绝沿用旧确认。
    @Synchronized
    fun confirmedFilter(): Filter? = displayedFilter?.takeIf { filter ->
        val now = currentFilter() ?: return null
        BehaviorSettings.ready.value && filter === activeFilter &&
            filter.connection === now.connection && filter.hideSpecific == now.hideSpecific &&
            filter.text == now.text && filter.revision == now.revision &&
            (_fileSystemRecordLiveData.value as? FileSystemRecordState.Done)?.filter === filter
    }

    private val _isHideAppSpecificStorageFlow: MutableStateFlow<Boolean> =
        MutableStateFlow(ServicePreferences.isHideAppSpecificStorage)
    var isHideAppSpecificStorage: Boolean
        get() = _isHideAppSpecificStorageFlow.value
        set(value) {
            ServicePreferences.isHideAppSpecificStorage = value
            _isHideAppSpecificStorageFlow.value = value
        }

    private var connectionJob: Job? = null

    fun startLoadingRecord() {
        if (connectionJob?.isActive == true) return
        connectionJob = viewModelScope.launch {
            CleanerClient.connections.collectLatest { connection ->
                cancelQuery()
                if (connection == null) {
                    publish(this, FileSystemRecordState.Unavailable(R.string.filesystem_record_service_unavailable))
                    return@collectLatest
                }
                val observer = FileChangeListener(this@FileSystemRecordViewModel, connection)
                try {
                    withContext(Dispatchers.IO) { connection.remote.registerFileChangeObserver(observer) }
                    combine(
                        _checkedFilterAppsFlow, _isHideAppSpecificStorageFlow,
                        _isSearchingFlow, _queryTextFlow,
                    ) { _, _, _, _ -> }.collectLatest {
                        cancelQuery()
                        delay(SEARCH_DEBOUNCE_MS)
                        setLoading()
                        reload()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("MC/Record", "Record observer unavailable", e)
                    publish(this, FileSystemRecordState.Unavailable(R.string.filesystem_record_service_unavailable))
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { connection.remote.unregisterFileChangeObserver(observer) }
                    }
                }
            }
        }
    }

    fun pruneVisible(confirmed: Filter, feedback: (Int) -> Unit) {
        viewModelScope.launch {
            if (confirmed !== confirmedFilter()) {
                feedback(R.string.prune_filter_changed)
                return@launch
            }
            setLoading()
            val message = try {
                withContext(Dispatchers.IO) {
                    if (CleanerClient.connection !== confirmed.connection) {
                        return@withContext R.string.prune_disconnected
                    }
                    confirmed.connection.remote.pruneFilteredRecords(
                        confirmed.hideSpecific, confirmed.text, confirmed.revision,
                    )
                    R.string.prune_completed
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                R.string.prune_result_unknown
            } finally {
                reload()
            }
            feedback(message)
        }
    }

    fun retryLoading() {
        connectionJob?.cancel()
        connectionJob = null
        BehaviorSettings.retryLoad()
        setLoading()
        startLoadingRecord()
    }

    init {
        when {
            !ServicePreferences.recordSharedStorage &&
                    !ServicePreferences.recordExternalAppSpecificStorage ->
                _fileSystemRecordLiveData.postValue(FileSystemRecordState.Disabled)

            application
                .createDeviceProtectedStorageContext()
                .getDatabasePath(FileSystemRecordContract.DATABASE_NAME)
                .length() > 1000000000 /* 1GB */ ->
                _fileSystemRecordLiveData.postValue(FileSystemRecordState.DbTooLarge)

            else -> startLoadingRecord()
        }
    }

    internal fun onFileEvent(event: FileSystemEvent, isAppSpecificStorage: Boolean) {
        launchQueryTask {
            if (isHideAppSpecificStorage && isAppSpecificStorage ||
                event.packageName in checkedFilterApps ||
                isSearching && !event.path.matchesRecordSearch(queryText)
            ) return@launchQueryTask
            records.onEvent(mapEvent(event))
        }
    }

    override fun onCleared() {
        connectionJob?.cancel()
        synchronized(this) {
            cleared = true
            cancelQuery()
        }
        dispatcher.close()
    }

    companion object {
        const val LOAD_SIZE: Int = 100
        private const val LOAD_ALL_BATCH_SIZE: Int = 500
        private const val SEARCH_DEBOUNCE_MS: Long = 300L
    }
}

sealed class FileSystemRecordState {
    data object Disabled : FileSystemRecordState()
    data object DbTooLarge : FileSystemRecordState()
    data object Loading : FileSystemRecordState()
    data class Unavailable(@androidx.annotation.StringRes val message: Int) : FileSystemRecordState()
    data class LoadingMore(val progress: Int) : FileSystemRecordState()
    data class Done(val list: List<FileSystemRecordModel>, val filter: FileSystemRecordViewModel.Filter) : FileSystemRecordState()
}

// https://stackoverflow.com/questions/12204740/messenger-to-remote-service-causing-memory-leak/12206516#12206516
private class FileChangeListener(
    viewModel: FileSystemRecordViewModel,
    private val connection: CleanerClient.Connection,
) : IFileChangeObserver.Stub() {
    private val viewModelRef: WeakReference<FileSystemRecordViewModel> = WeakReference(viewModel)

    override fun onEvent(
        timeMillis: Long, packageName: String, path: String, flags: Int,
        isAppSpecificStorage: Boolean
    ) {
        if (connection !== CleanerClient.connection) return
        viewModelRef.get()?.onFileEvent(
            FileSystemEvent(timeMillis, packageName, path, flags), isAppSpecificStorage
        )
    }
}

// SQLite lower() 默认只折叠 ASCII，% 和 _ 在路径搜索中均为普通字符。
internal fun String.matchesRecordSearch(query: String): Boolean {
    fun String.foldAscii() = map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
    return query.isEmpty() || foldAscii().contains(query.foldAscii())
}
