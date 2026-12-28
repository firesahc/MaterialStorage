package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.runtime.server.process.ProcessKey

/** 由 Mounter 持锁访问。每个进程只有一个挂载视图，等价包共享该视图。 */
internal class MountDirectories {
    private class View {
        var preparationFailed = false
        val packages = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
    }

    private val views = mutableMapOf<ProcessKey, View>()

    // 准备或挂载中途失败时，旧来源和可能已使用的新来源都不能由租约回收。
    fun protect(key: ProcessKey, paths: List<String>) {
        val view = views.getOrPut(key) { View() }
        for (path in paths) {
            var dir = path
            while (dir.isNotEmpty() && dir != "/storage" && dir != "/storage/emulated") {
                if (!view.paths.add(dir)) break
                dir = dir.substringBeforeLast('/', "")
            }
        }
    }

    fun prepared(key: ProcessKey, success: Boolean) {
        views.getValue(key).preparationFailed = !success
    }

    fun failures(): Set<ProcessKey> = views.filterValues { it.preparationFailed }.keys

    fun observe(key: ProcessKey, pkg: String, paths: List<String>) {
        protect(key, paths)
        views.getValue(key).packages.add(pkg)
    }

    fun replace(key: ProcessKey, pkg: String, paths: List<String>) {
        forget(key)
        observe(key, pkg, paths)
    }

    fun forget(key: ProcessKey) { views.remove(key) }
    fun clear() = views.clear()
    fun paths(): Set<String> = views.values.flatMapTo(mutableSetOf()) { it.paths }
    fun packages(): Set<String> = views.values.flatMapTo(mutableSetOf()) { it.packages }
}
