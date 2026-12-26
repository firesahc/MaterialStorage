package me.gm.cleaner.client

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import me.gm.cleaner.BuildConfig
import java.io.File

enum class BootTargetState { NONE, RUNNING, STOPPED }
enum class BootTargetSource { BOOT, MANUAL, NOTIFICATION, RECOVERY }

internal data class BootDecision(
    val bootId: String? = null,
    val target: BootTargetState = BootTargetState.NONE,
    val source: BootTargetSource? = null,
)

/** 一个应用进程不可能跨系统重启。只缓存本进程成功读取的 ID，磁盘旧值不能当作当前 ID。 */
internal class BootSession(private val readId: () -> String?) {
    private var verified: String? = null
    private var explicitDecision = false

    fun currentId(): String? = verified ?: readId()?.takeIf { it.isNotBlank() && it != "unknown" }
        ?.also { verified = it }

    /** 未能确认代次时不写回、不恢复磁盘上的旧运行目标，手动停止始终有效。 */
    fun reconcile(saved: BootDecision): BootDecision {
        val id = currentId() ?: return saved
        return when {
            saved.bootId == id -> saved
            explicitDecision -> saved.copy(bootId = id)
            saved.target == BootTargetState.STOPPED &&
                (saved.bootId.isNullOrBlank() || saved.bootId == "unknown") -> saved.copy(bootId = id)
            else -> BootDecision(id)
        }
    }

    fun effective(saved: BootDecision): BootDecision =
        if (verified == null && !explicitDecision && saved.target != BootTargetState.STOPPED) {
            BootDecision()
        } else saved

    fun explicit(target: BootTargetState, source: BootTargetSource): BootDecision {
        explicitDecision = true
        return BootDecision(currentId(), target, source.takeUnless { target == BootTargetState.NONE })
    }
}

object ServiceBootStateStore {
    private const val TAG = "MC/BootState"
    private const val PREF_NAME = "service_boot_state"
    private const val KEY_BOOT_ID = "boot_id"
    private const val KEY_TARGET_STATE = "target_state"
    private const val KEY_SOURCE = "source"
    private const val BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id"
    private val session = BootSession {
        runCatching {
            File(BOOT_ID_PATH).readText(Charsets.UTF_8).trim()
        }.onFailure {
            Log.w(TAG, "Failed to read $BOOT_ID_PATH", it)
        }.getOrNull()
    }

    private lateinit var preferences: SharedPreferences

    @Synchronized
    fun init(context: Context) {
        preferences = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        currentLocked()
    }

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (!::preferences.isInitialized) init(context) else currentLocked()
    }

    val currentBootId: String
        get() = synchronized(this) { session.currentId() ?: "unknown" }

    val targetState: BootTargetState
        get() = synchronized(this) { currentLocked().target }

    val source: BootTargetSource?
        get() = synchronized(this) { currentLocked().source }

    @Synchronized
    fun resetIfBootChanged() {
        currentLocked()
    }

    @Synchronized
    internal fun claimEarlyBoot(): Boolean {
        val current = currentLocked()
        val id = current.bootId ?: return false
        if (!canClaimEarlyBoot(id, current.target)) return false
        writeLocked(BootDecision(id, BootTargetState.RUNNING, BootTargetSource.BOOT))
        return true
    }

    @Synchronized
    fun initializeForBoot(startOnBoot: Boolean): BootTargetState {
        val current = currentLocked()
        if (current.target != BootTargetState.NONE || current.bootId == null) return current.target
        val target = if (startOnBoot) BootTargetState.RUNNING else BootTargetState.STOPPED
        writeLocked(BootDecision(current.bootId, target, BootTargetSource.BOOT))
        return target
    }

    @Synchronized
    fun setTarget(state: BootTargetState, source: BootTargetSource) {
        writeLocked(session.explicit(state, source))
    }

    fun shouldRun(): Boolean = targetState == BootTargetState.RUNNING
    fun isStopped(): Boolean = targetState == BootTargetState.STOPPED

    private fun currentLocked(): BootDecision {
        val saved = BootDecision(
            preferences.getString(KEY_BOOT_ID, null),
            preferences.getString(KEY_TARGET_STATE, null)?.let {
                runCatching { BootTargetState.valueOf(it) }.getOrNull()
            } ?: BootTargetState.NONE,
            preferences.getString(KEY_SOURCE, null)?.let {
                runCatching { BootTargetSource.valueOf(it) }.getOrNull()
            },
        )
        val resolved = session.reconcile(saved)
        if (resolved != saved) writeLocked(resolved)
        return session.effective(resolved)
    }

    private fun writeLocked(decision: BootDecision) {
        preferences.edit {
            putString(KEY_BOOT_ID, decision.bootId)
            putString(KEY_TARGET_STATE, decision.target.takeUnless { it == BootTargetState.NONE }?.name)
            putString(KEY_SOURCE, decision.source?.name)
        }
        if (BuildConfig.DEBUG) Log.i(TAG, "setTarget: $decision")
    }
}

internal fun canClaimEarlyBoot(bootId: String, target: BootTargetState): Boolean =
    bootId.isNotBlank() && bootId != "unknown" && target == BootTargetState.NONE
