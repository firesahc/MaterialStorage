package me.gm.cleaner.runtime.server

import me.gm.cleaner.core.common.RuntimeFileUtils.toUserId

/** 包名只在同一个 Android 用户内去重。只有主用户的新装可以触发全用户模板。 */
internal data class InstalledPackageKey(val name: String, val userId: Int) {
    companion object {
        @JvmStatic
        fun from(name: String?, uid: Int, userId: Int): InstalledPackageKey? {
            if (name.isNullOrBlank() || uid < 0 || uid.toUserId() != userId) return null
            return InstalledPackageKey(name, userId)
        }
    }
}

internal class PackageInstallIndex {
    private val installed = mutableSetOf<InstalledPackageKey>()

    @Synchronized
    fun add(key: InstalledPackageKey, replacing: Boolean): Boolean =
        installed.add(key) && key.userId == 0 && !replacing

    @Synchronized
    fun remove(key: InstalledPackageKey) {
        installed.remove(key)
    }
}
