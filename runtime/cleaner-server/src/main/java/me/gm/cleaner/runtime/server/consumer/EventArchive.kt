package me.gm.cleaner.runtime.server.consumer

import android.util.Log
import me.gm.cleaner.core.storage.redirect.databus.DataBus
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/** 两个消费者共用同一审计目录、原子写和保留期，文件正文始终为原始事件。 */
internal object EventArchive {
    private const val TAG = "EventArchive"
    /** consumed/ 目录归档保留时长：24 小时 */
    private const val CONSUMED_TTL_MS = 24 * 60 * 60 * 1000L

    /** consumed/ 目录最大文件数上限，超过时触发清理最旧文件 */
    private const val CONSUMED_MAX_FILES = 10000

    /**
     * 清理 consumed/ 目录中超过 TTL 的归档事件文件，避免 tmpfs 空间占满。
     * 阈值双重控制：过期时间（CONSUMED_TTL_MS）+ 最大文件数（CONSUMED_MAX_FILES）。
     */
    fun cleanupConsumed() {
        val consumedDir = File(DataBus.BUS_ROOT, "events/consumed")
        if (!Files.isDirectory(consumedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return

        val files = consumedDir.listFiles()
            ?.filter {
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        it.name.endsWith(".json")
            }
            ?.sortedBy { it.name }  // 按文件名排序（内含时间戳）
            ?: return

        if (files.isEmpty()) return

        val now = System.currentTimeMillis()
        val thresholdTime = now - CONSUMED_TTL_MS

        var deleted = 0
        // 第一遍：删除超过 TTL 的文件
        for (file in files) {
            if (file.lastModified() < thresholdTime && file.delete()) {
                deleted++
            }
        }
        // 第二遍：如果仍超过最大文件数，从最旧的开始删除
        val remaining = files.size - deleted
        if (remaining > CONSUMED_MAX_FILES) {
            val excess = remaining - CONSUMED_MAX_FILES
            val sorted = files.filter { it.exists() }.sortedBy { it.name }
            for (i in 0 until minOf(excess, sorted.size)) {
                if (sorted[i].delete()) deleted++
            }
        }

        if (deleted > 0) {
            Log.d(TAG, "cleanupConsumed: deleted $deleted files, remaining=${files.size - deleted}")
        }
    }

    /**
     * 归档已消费事件到 consumed/ 目录。
     * 使用时间戳+随机数命名文件（不含事件序列号），避免浪费 DataBus 全局序列号计数器。
     * @return true 归档成功；false 基础设施故障，调用方须保留游标重试。
     */
    fun archiveEvent(content: String, outcome: NoticeOutcome? = null): Boolean {
        if (!DataBus.ensureInitialized()) return false
        val consumedDir = File(DataBus.BUS_ROOT, "events/consumed")
        if (!Files.isDirectory(consumedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return false

        val now = System.currentTimeMillis()
        val suffix = outcome?.let { "-notice-${it.name}" }.orEmpty()
        val filename = "$now-${java.util.UUID.randomUUID()}$suffix.json"
        val tmpFile = try {
            Files.createTempFile(consumedDir.toPath(), "$filename-", ".tmp").toFile()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create consumed archive temp file", e)
            return false
        }
        val targetFile = File(consumedDir, filename)

        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(targetFile)) {
                Log.e(TAG, "Failed to rename consumed archive: $filename")
                tmpFile.delete()
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to archive consumed event", e)
            tmpFile.delete()
            return false
        }
        return true
    }
}
