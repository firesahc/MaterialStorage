package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.storage.redirect.domain.RecordingPath
import me.gm.cleaner.core.storage.redirect.domain.RedirectPolicySnapshot

/** Only the package's own emulated data directory is eligible, never a rule-supplied path. */
internal fun ownerRepairPath(
    pkg: String, user: Int, installedPackage: String?, uid: Int, policy: RedirectPolicySnapshot,
): String? {
    if (uid <= 0 || uid.toUserId() != user || installedPackage != pkg || pkg.isBlank() ||
        '/' in pkg || pkg == "." || pkg == "..") return null
    val plan = VfsRuntimePolicy.getMountPlan(pkg, user, policy) ?: return null
    if (plan.sources.any { !RecordingPath.matchesUser(it, user) } ||
        plan.targets.any { !RecordingPath.matchesUser(it, user) }) return null
    return "/storage/emulated/$user/Android/data/$pkg"
}
