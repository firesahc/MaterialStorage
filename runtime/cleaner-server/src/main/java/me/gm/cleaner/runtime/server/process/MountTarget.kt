package me.gm.cleaner.runtime.server.process

import android.app.ActivityManager.RunningAppProcessInfo
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.runtime.server.MountReconciliation.View
import me.gm.cleaner.runtime.server.RecordingMountChanges
import me.gm.cleaner.runtime.server.VfsRuntimePolicy
import me.gm.cleaner.runtime.server.vfs.mount.ProcessMountSelectionPolicy.Selection
import me.gm.cleaner.runtime.server.vfs.mount.RecordingView
import me.gm.cleaner.runtime.server.vfs.mount.RedirectView
import me.gm.cleaner.runtime.server.vfs.mount.selectProcessPlan
import java.io.File
import java.io.IOException

/** 每次采样只读取一次 mountinfo，记录覆盖和重定向均以该次命名空间为证。 */
internal class MountTarget(
    val info: RunningAppProcessInfo,
    val key: ProcessKey,
    private val change: RecordingMountChanges.Change,
    private val recording: Boolean,
    val redirect: Boolean,
) {
    fun inspect(): View {
        val result = inspectMounts()
        return when (val current = ProcessSample.read(key.pid, key.uid)) {
            ProcessSample.Unavailable -> View.UNKNOWN
            ProcessSample.Excluded -> View.STALE
            is ProcessSample.Live -> if (current.key == key) result else View.STALE
        }
    }

    private fun inspectMounts(): View {
        val user = key.uid.toUserId()
        val packages = info.pkgList
        val selected = selectProcessPlan(packages, user, change.policy, recording)
        if (selected is Selection.Conflict) return View.CONFLICT
        if (selected !is Selection.Selected) return View.UNKNOWN
        val plan = VfsRuntimePolicy.getMountPlan(selected.packageName, user, change.policy)
        val rules = plan?.let { it.sources.zip(it.targets) }.orEmpty()
        val old = change.previousTargets(packages, user)
        val lines = try {
            File("/proc/${key.pid}/mountinfo").readLines()
        } catch (_: IOException) {
            return View.UNKNOWN
        } catch (_: SecurityException) {
            return View.UNKNOWN
        }
        val mapping = RedirectView.classify(lines.asSequence(), user, rules, old)
        if (mapping == RedirectView.UNKNOWN) return View.UNKNOWN
        if (!recording) return if (mapping == RedirectView.MATCH) View.MATCH else View.MISMATCH
        val data = "/storage/emulated/$user/Android/data"
        val covered = rules.any { (_, target) -> data == target || data.startsWith("$target/") }
        val actual = RecordingView.classify(lines.asSequence(), user, covered && mapping == RedirectView.MATCH)
        // 撤销根目录覆盖前，旧目标可能遮住 data。仅明确的规则差异允许交由 Native 再核对源。
        if (mapping == RedirectView.MISMATCH && redirect) return View.MISMATCH
        if (actual == RecordingView.UNKNOWN) return View.UNKNOWN
        val expected = if (change.needsRecording(packages, user)) RecordingView.FUSE else RecordingView.DIRECT
        return if (mapping == RedirectView.MATCH &&
            (actual == expected || actual == RecordingView.SYSTEM_FUSE)) View.MATCH else View.MISMATCH
    }
}
