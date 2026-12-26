package me.gm.cleaner.client

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.util.Log
import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId
import me.gm.cleaner.core.config.ConfiguredPolicyStore
import me.gm.cleaner.core.config.PolicyStoreResult
import me.gm.cleaner.core.config.removeRedirectRules
import me.gm.cleaner.core.config.replaceRedirectRules

internal data class TemplateInstallation(
    val name: String, val uid: Int, val installedAt: Long, val updatedAt: Long,
) {
    val eligible: Boolean
        get() = name.isNotBlank() && uid >= 0 && uid.toUserId() == 0 && installedAt > 0
}

private fun PackageInfo.installation(): TemplateInstallation? {
    val app = applicationInfo ?: return null
    if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0) return null
    return TemplateInstallation(packageName, app.uid, firstInstallTime, lastUpdateTime)
        .takeIf { it.eligible }
}

internal fun templateAssociations(event: PackageInfo): PackageAssociations? {
    return try {
        val expected = event.installation() ?: return null
        val slice = CleanerClient.service?.getPackagesForUid(expected.uid) ?: return null
        if (!slice.isComplete) return null
        val members = slice.list
        val current = members.singleOrNull { it.packageName == expected.name } ?: return null
        if (current.installation() != expected) return null
        resolveAssociations(event.identity(), members.map { it.identity() })
    } catch (e: Exception) {
        Log.w("MC/Policy", "Unable to confirm template installation", e)
        null
    }
}

/** 仅在整个进程范围都没有既有规则时自动新增，撤销才可以安全地删除这次新增。 */
internal fun ConfiguredPolicyStore.addTemplate(
    expected: String, packages: List<String>, rules: List<Pair<String, String>>,
): PolicyStoreResult = updateRedirect(expected) { current ->
    if (packages.isEmpty() || rules.isEmpty() ||
        current.redirectPolicies.any { it.scope.packageName in packages }
    ) current else current.replaceRedirectRules(rules, packages)
}

internal data class AppliedTemplate(val revision: String, val scope: PackageAssociations) {
    fun update(
        store: ConfiguredPolicyStore, current: PackageAssociations?,
        replacement: List<Pair<String, String>>? = null,
    ): PolicyStoreResult? {
        if (revision.isBlank() || scope != current || scope.processPackages.isEmpty() ||
            scope.uidPackages.isEmpty() || replacement?.isEmpty() == true
        ) return null
        return store.updateRedirect(revision) {
            if (replacement == null) it.removeRedirectRules(scope.processPackages)
            else it.replaceRedirectRules(replacement, scope.processPackages)
        }
    }
}
