package me.gm.cleaner.client

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** App 只发布运行意图。常驻 starter 持有固定 inode 上的进程读锁并独占子进程。 */
internal class SupervisorFiles(dir: File) {
    val control = File(dir, "mc_supervisor")
    private val lock = File(dir, "mc_supervisor.lock")
    private val restart = File(dir, "mc_supervisor.restart")

    // 文件读写和进程锁探测共用一把短锁，禁止同进程的两个探测相互释放锁。
    private companion object { val guard = Any() }

    fun current(): String? = synchronized(guard) {
        if (!control.exists()) return null
        control.readText().also { check(it.matches(Regex("[0-9a-f]{32}"))) }
    }

    fun held(): Boolean = synchronized(guard) {
        RandomAccessFile(lock, "rw").use { file ->
            val probe = file.channel.tryLock() ?: return true
            probe.release()
            false
        }
    }

    fun createIfAbsent(valid: () -> Boolean): String? = synchronized(guard) {
        RandomAccessFile(lock, "rw").use { file ->
            val ownership = file.channel.tryLock() ?: return null
            try {
                if (!valid()) return null
                val token = UUID.randomUUID().toString().replace("-", "")
                publish(control, token)
                token
            } finally {
                ownership.release()
            }
        }
    }

    fun requestBinder() = synchronized(guard) {
        val token = current() ?: return@synchronized
        if (held()) {
            val request = File(control.parentFile, "mc_supervisor.rebind.$token")
            publish(request, "")
            request.delete()
        }
    }

    fun restartIfCurrent(token: String, pid: Int): Boolean = synchronized(guard) {
        if (pid <= 1 || token != current() || !held()) return false
        publish(restart, "$token:$pid")
        true
    }

    fun revoke() = synchronized(guard) {
        Files.deleteIfExists(control.toPath())
        Files.deleteIfExists(restart.toPath())
        // 锁文件永远不替换，旧实例退出之前无法创建新实例。
    }

    private fun publish(file: File, value: String) {
        val tmp = File.createTempFile("mc-", ".tmp", file.parentFile)
        try {
            tmp.writeText(value)
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}
