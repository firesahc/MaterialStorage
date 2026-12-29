package me.gm.cleaner.runtime.server.vfs.mount

import java.io.File
import java.io.IOException

/** 只接受同一用户、同一设备的两条可见路径。重叠位置依父子 ID 判断，不能按行数判断。 */
internal enum class RecordingView {
    DIRECT, FUSE, SYSTEM_FUSE, UNKNOWN;

    companion object {
        private data class Node(val id: String, val parent: String, val device: String,
                                val root: String, val target: String, val type: String)

        fun read(pid: Int, user: Int): RecordingView = try {
            File("/proc/$pid/mountinfo").useLines { classify(it, user) }
        } catch (_: IOException) {
            UNKNOWN
        }

        fun classify(lines: Sequence<String>, user: Int, dataRedirected: Boolean = false): RecordingView {
            val suffix = "/$user/Android/data"
            val targets = listOf("/mnt/user/$user/emulated$suffix", "/storage/emulated$suffix")
            val nodes = mutableMapOf<String, Node>()
            for (line in lines) {
                val fields = line.split(' ', limit = 6)
                if (fields.size != 6) return UNKNOWN
                val target = fields[4]
                if (target != "/" && targets.none { it == target || it.startsWith("$target/") }) continue
                val type = fields[5].substringAfter(" - ", "").substringBefore(' ')
                if (type.isEmpty()) return UNKNOWN
                val node = Node(fields[0], fields[1], fields[2], fields[3], target, type)
                if (nodes.put(node.id, node) != null) return UNKNOWN
            }
            val root = nodes.values.singleOrNull { it.target == "/" && it.parent !in nodes } ?: return UNKNOWN
            val views = targets.map { path ->
                var current = root
                while (true) {
                    val children = nodes.values.filter { it.parent == current.id &&
                            (it.target == path || path.startsWith(it.target.trimEnd('/') + "/")) }
                    val next = children.minByOrNull { it.target.length } ?: break
                    if (children.count { it.target == next.target } != 1) return UNKNOWN
                    current = next
                }
                val resolved = current.root.trimEnd('/') + path.removePrefix(current.target)
                val kind = when {
                    current.type == "fuse" && resolved == suffix -> FUSE
                    current.type in setOf("ext4", "f2fs") && current.target == path &&
                            (resolved == suffix || resolved == "/media$suffix") -> DIRECT
                    else -> UNKNOWN
                }
                Triple(kind, current.device, resolved)
            }
            // 已由重定向复核证明上层路径被规则覆盖时，只能从原始源侧判断记录覆盖。
            if (!dataRedirected && views[0] != views[1]) return UNKNOWN
            if (views[0].first != FUSE) return views[0].first
            // 系统本来就没有直挂时，不应为“恢复直挂”反复重建整个命名空间。
            val source = nodes.values.filter { it.target == targets.first() }
            if (source.isEmpty()) return SYSTEM_FUSE
            val lower = source.singleOrNull { it.type in setOf("ext4", "f2fs") } ?: return UNKNOWN
            val upper = source.singleOrNull { it.type == "fuse" } ?: return UNKNOWN
            val volume = nodes.values.singleOrNull { it.target == "/mnt/user/$user/emulated" && it.type == "fuse" }
            return if (source.size == 2 && upper.parent == lower.id && upper.device == volume?.device &&
                (lower.root == suffix || lower.root == "/media$suffix")) FUSE else UNKNOWN
        }
    }
}
