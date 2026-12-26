package me.gm.cleaner.client

import android.content.pm.PackageInfo
import android.util.Log

internal data class PackageIdentity(
    val name: String,
    val uid: Int,
    val sharedId: String?,
    val process: String?,
)

internal data class PackageAssociations(
    val uidPackages: List<String>,
    val processPackages: List<String>,
)

internal fun resolveAssociations(
    target: PackageIdentity,
    members: List<PackageIdentity>,
): PackageAssociations? {
    if (target !in members || members.any { it.uid != target.uid || it.name.isBlank() } ||
        members.distinctBy { it.name }.size != members.size
    ) return null

    // 缺少共享标识时保留原有单包语义。进程和 UID 两种作用范围分别计算。
    fun matching(key: (PackageIdentity) -> String?): List<String> {
        val value = key(target) ?: return listOf(target.name)
        return members.filter { key(it) == value }.map { it.name }.sorted()
    }
    return PackageAssociations(matching { it.sharedId }, matching { it.process })
}

internal fun PackageInfo.identity() = PackageIdentity(
    packageName, applicationInfo.uid, sharedUserId, applicationInfo.processName,
)

/** 旧服务不支持此事务、分段传输中断或目标已变更时，均不能确认写入范围。 */
internal fun queryAssociations(target: PackageInfo): PackageAssociations? {
    return try {
        val slice = CleanerClient.service?.getPackagesForUid(target.applicationInfo.uid)
            ?: return null
        if (!slice.isComplete) return null
        resolveAssociations(target.identity(), slice.list.map { it.identity() })
    } catch (e: Exception) {
        Log.w("MC/Policy", "Unable to confirm package associations", e)
        null
    }
}
