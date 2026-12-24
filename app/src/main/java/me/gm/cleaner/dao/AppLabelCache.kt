package me.gm.cleaner.dao

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import me.gm.cleaner.core.config.SecurityHelper
import me.gm.cleaner.core.config.SecurityHelper.read
import me.gm.cleaner.core.config.SecurityHelper.write
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.concurrent.CancellationException

object AppLabelCache {
    private lateinit var pm: PackageManager
    private lateinit var cache: LabelCache

    fun init(context: Context) {
        pm = context.packageManager
        val directory = context.filesDir.resolve("label")
        cache = LabelCache(
            language = { Locale.getDefault().toLanguageTag() },
            available = { SecurityHelper.isInitSuccess() },
            read = { tag ->
                val file = directory.resolve(tag)
                if (Files.notExists(file.toPath())) null
                else SecurityHelper.encryptedFile(file).read().toString("UTF-8")
            },
            write = { tag, json ->
                replaceLabelFile(directory.resolve(tag)) { staged ->
                    SecurityHelper.encryptedFile(staged).write(json.toByteArray())
                }
            },
            warn = { stage, reason ->
                Log.w("MC/AppList", "label_cache stage=$stage reason=$reason")
            }
        )
    }

    fun getPackageLabelFromPackageManager(applicationInfo: ApplicationInfo): String =
        pm.getApplicationLabel(applicationInfo).toString()

    fun getPackageLabelFromCache(packageInfo: PackageInfo, updateCacheIfStale: Boolean): String? =
        cache.access {
            if (updateCacheIfStale) resolve(packageInfo)
            else lookup(packageInfo.packageName, packageInfo.lastUpdateTime)
        }

    fun getPackageLabel(packageInfo: PackageInfo): String =
        getPackageLabelFromCache(packageInfo, true)!!

    fun getLabelIfCached(packageName: String): String? = cache.access { lookup(packageName) }

    private fun LabelCache.Entries.resolve(info: PackageInfo): String =
        getOrLoad(info.packageName, info.lastUpdateTime) {
            getPackageLabelFromPackageManager(info.applicationInfo)
        }

    fun updatePackageLabelCacheInBulk(
        installedPackages: List<PackageInfo>, removeUninstalled: Boolean
    ) {
        if (installedPackages.isEmpty()) return
        cache.access {
            if (removeUninstalled) retain(installedPackages.mapTo(HashSet()) { it.packageName })
            installedPackages.forEach { resolve(it) }
        }
    }
}

/** 单次 access 持有同一语言的缓存和同一把锁，批量更新只提交一次。 */
internal class LabelCache(
    private val language: () -> String,
    private val available: () -> Boolean,
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
    private val warn: (String, String) -> Unit
) {
    private var activeTag: String? = null
    private var entries: Entries? = null
    private var memoryOnly = false

    @Synchronized
    fun <T> access(block: Entries.() -> T): T {
        val tag = language()
        val current = entries?.takeIf { activeTag == tag } ?: Entries(load(tag)).also {
            activeTag = tag
            entries = it
        }
        val result = current.block()
        if (language() != tag) {
            // 批量解析时语言发生变化，不能将混合语言的结果写回任一分区。
            entries = null
        } else if (current.dirty && !memoryOnly) {
            persist("WRITE") { write(tag, current.json.toString()) }
            current.dirty = false
        }
        return result
    }

    private fun load(tag: String): JSONObject {
        val raw = persist("READ") { read(tag) } ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (e: JSONException) {
            warn("REBUILD", "INVALID_JSON")
            JSONObject()
        }
    }

    // 仅隔离持久化边界。名称解析和规则生成错误不得被误判为缓存故障。
    private fun <T> persist(stage: String, operation: () -> T): T? {
        if (memoryOnly) return null
        val reason = if (!available()) {
            "KEY_UNAVAILABLE"
        } else {
            try {
                return operation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
        }
        memoryOnly = true
        warn(stage, "MEMORY_ONLY/$reason")
        return null
    }

    class Entries(val json: JSONObject) {
        var dirty = false

        fun lookup(name: String, updated: Long? = null): String? {
            val entry = json.optJSONArray(name) ?: return null
            if (entry.length() != 2) return null
            val timestamp = when (val value = entry.opt(0)) {
                is Long -> value
                is Int -> value.toLong()
                else -> return null
            }
            if (updated != null && timestamp != updated) return null
            return entry.opt(1) as? String
        }

        fun getOrLoad(name: String, updated: Long, resolve: () -> String): String {
            lookup(name, updated)?.let { return it }
            val label = resolve()
            json.put(name, JSONArray().put(updated).put(label))
            dirty = true
            return label
        }

        fun retain(installed: Set<String>) {
            val keys = json.keys()
            while (keys.hasNext()) {
                if (keys.next() !in installed) {
                    keys.remove()
                    dirty = true
                }
            }
        }
    }
}

/** EncryptedFile 使用文件名作为认证数据，暂存文件必须与正式文件同名。 */
internal fun replaceLabelFile(file: File, write: (File) -> Unit) {
    val staging = file.toPath().resolveSibling(".staging").resolve(file.name)
    Files.createDirectories(staging.parent)
    Files.deleteIfExists(staging)
    try {
        write(staging.toFile())
        Files.move(staging, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staging)
    }
}
