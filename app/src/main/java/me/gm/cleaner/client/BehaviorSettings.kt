package me.gm.cleaner.client

import android.app.Application
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.gm.cleaner.R
import me.gm.cleaner.core.config.BehaviorConfig
import me.gm.cleaner.core.config.ServicePreferences
import me.gm.cleaner.model.FileSystemRecordContract

/** 管理端唯一写入入口。配置提交与远端同步独立，慢 Binder 不能占用写入锁。 */
object BehaviorSettings {
    enum class Kind { HIDDEN, RECORDING, PROMPT }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val writes = Mutex()
    private val current = MutableStateFlow(BehaviorConfig())
    private val initialized = MutableStateFlow(false)
    val state = current.asStateFlow()
    val ready = initialized.asStateFlow()
    private lateinit var app: Application
    private var notifyRevision: String? = null
    private var reloadPreferences = false

    fun initialize(application: Application) {
        app = application
        retryLoad()
        scope.launch {
            val revisions = state.map { it.behaviorRevision }.distinctUntilChanged()
            combine(CleanerClient.connections, revisions, ready) { connection, revision, loaded ->
                if (loaded) connection to revision else null
            }.collectLatest { request ->
                val (connection, revision) = request ?: return@collectLatest
                if (connection == null) {
                    if (notifyRevision == revision) toast(R.string.behavior_pending)
                    return@collectLatest
                }
                // 首次启用时，服务必须先重读传统偏好，再确认模式对应的挂载与 Hook 代次。
                var reload = reloadPreferences
                val probe = BinderProbe {
                    if (reload) {
                        connection.remote.notifyPreferencesChanged()
                        reload = false
                    }
                    connection.remote.applyBehaviorSettings(revision)
                }
                var result = FileSystemRecordContract.SYNC_PENDING
                for (backoff in listOf(0L, 750L, 3000L)) {
                    delay(backoff)
                    if (CleanerClient.connection !== connection || current.value.behaviorRevision != revision) break
                    result = withContext(Dispatchers.IO) {
                        probe.sample(CleanerClient.PING_TIMEOUT_MS)
                    } ?: FileSystemRecordContract.SYNC_PENDING
                    if (result != FileSystemRecordContract.SYNC_PENDING) break
                }
                if (notifyRevision == revision && CleanerClient.connection === connection) {
                    toast(when (result) {
                        FileSystemRecordContract.HOOK_CONFIRMED -> R.string.behavior_synced
                        FileSystemRecordContract.PLATFORM_LIMITED -> R.string.behavior_limited
                        FileSystemRecordContract.SERVER_APPLIED -> R.string.behavior_partial
                        else -> R.string.behavior_pending
                    })
                    if (result != FileSystemRecordContract.SYNC_PENDING) {
                        notifyRevision = null
                        reloadPreferences = false
                    }
                }
            }
        }
    }

    fun retryLoad() {
        if (!initialized.value) commit({ it }, initializing = true)
    }

    private fun toast(message: Int) = Toast.makeText(app, message, Toast.LENGTH_LONG).show()

    private class UndoConflict : IllegalStateException()

    private fun commit(
        transform: (BehaviorConfig) -> BehaviorConfig,
        success: () -> Unit = {},
        initializing: Boolean = false,
        enableExternal: Boolean = false,
    ) {
        scope.launch {
            writes.withLock {
                val previous = current.value
                val next = try {
                    withContext(Dispatchers.IO) { ServicePreferences.behaviorStore.update(transform) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("BehaviorSettings", "Commit failed", e)
                    toast(when {
                        e is UndoConflict -> R.string.behavior_undo_changed
                        initializing -> R.string.record_config_failed
                        else -> R.string.behavior_write_failed
                    })
                    return@launch
                }
                val enabled = !enableExternal || enableExternalRecording()
                if (!enabled) toast(R.string.behavior_write_failed)
                if (!initializing && enabled && previous.behaviorRevision != next.behaviorRevision) {
                    notifyRevision = next.behaviorRevision
                }
                current.value = next
                initialized.value = true
                if (initializing) return@withLock
                (next.suppressedPromptPackages - previous.suppressedPromptPackages).forEach {
                    runCatching { NotificationService.cancelPrompt(app, it) }
                }
                success()
            }
        }
    }

    fun set(kind: Kind, packageName: String, enabled: Boolean, onSuccess: () -> Unit = {}) {
        val names = setOf(packageName)
        update(kind, if (enabled) emptySet() else names, if (enabled) names else emptySet(), onSuccess)
    }

    fun update(kind: Kind, before: Set<String>, after: Set<String>, onSuccess: () -> Unit = {}) {
        val added = after - before
        val removed = before - after
        commit({ config ->
            fun apply(names: Set<String>) = (names - removed) + added
            when (kind) {
                Kind.HIDDEN -> config.copy(hiddenRecordPackages = apply(config.hiddenRecordPackages))
                Kind.RECORDING -> config.copy(recordingExcludedPackages = apply(config.recordingExcludedPackages))
                Kind.PROMPT -> config.copy(suppressedPromptPackages = apply(config.suppressedPromptPackages))
            }
        }, onSuccess)
    }

    /** 模式与名单同一次写入，同时保留其他页面已提交的停录、提示和显示设置。 */
    fun saveExternalRecording(
        mode: String, packages: Set<String>?, enable: Boolean,
    ) = commit({ config ->
        config.copy(
            externalRecordingMode = mode,
            externalRecordingPackages = packages ?: config.externalRecordingPackages,
        )
    }, enableExternal = enable)

    // 首次启用必须等明确的范围落盘，不能让运行时先读到旧版的完整模式。
    private suspend fun enableExternalRecording(): Boolean {
        val key = app.getString(R.string.record_external_app_specific_storage_key)
        return withContext(Dispatchers.IO) {
            val prefs = ServicePreferences.preferences
            if (!ServicePreferences.recordSharedStorage) return@withContext false
            prefs.edit().putBoolean(key, true).commit().also {
                if (!it) prefs.edit().putBoolean(key, false).commit()
            }
        }.also { if (it) reloadPreferences = true }
    }

    fun undoHide(packageName: String, expected: BehaviorConfig) = commit({ config ->
        if (current.value !== expected || config != expected) throw UndoConflict()
        config.copy(hiddenRecordPackages = config.hiddenRecordPackages - packageName)
    })

    fun hideRecords(name: String, onSuccess: (Boolean) -> Unit) =
        changeRecordSettings(name, stop = false, hideHistory = true, onSuccess = onSuccess)

    fun stopRecording(name: String, hideHistory: Boolean, onSuccess: (Boolean) -> Unit) =
        changeRecordSettings(name, stop = true, hideHistory = hideHistory, onSuccess = onSuccess)

    private fun changeRecordSettings(
        name: String, stop: Boolean, hideHistory: Boolean, onSuccess: (Boolean) -> Unit,
    ) {
        // 以锁内实际读取的配置判断撤销资格，避免撤回其他页面已提交的隐藏。
        var newlyHidden = false
        commit({ config ->
            newlyHidden = hideHistory && name !in config.hiddenRecordPackages
            config.copy(
                recordingExcludedPackages = if (stop) config.recordingExcludedPackages + name
                    else config.recordingExcludedPackages,
                hiddenRecordPackages = if (newlyHidden) config.hiddenRecordPackages + name
                    else config.hiddenRecordPackages,
            )
        }, { onSuccess(newlyHidden) })
    }

    fun removePackages(packages: Set<String>) = commit({ config ->
        config.copy(
            hiddenRecordPackages = config.hiddenRecordPackages - packages,
            externalRecordingPackages = config.externalRecordingPackages - packages,
            recordingExcludedPackages = config.recordingExcludedPackages - packages,
            suppressedPromptPackages = config.suppressedPromptPackages - packages,
        )
    })

    fun acknowledgeMigration() = commit({ it.copy(migrationPending = false) })
}
