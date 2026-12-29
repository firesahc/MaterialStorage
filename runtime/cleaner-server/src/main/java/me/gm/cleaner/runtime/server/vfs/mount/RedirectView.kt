package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.core.storage.redirect.domain.OrderedRedirectInterpreter.isCanonicalAbsolutePath
import java.io.File
import java.io.IOException

/** 只判断指定进程命名空间里的最终映射。进程身份、策略代次由调用者前后复核。 */
internal enum class RedirectView {
    MATCH, MISMATCH, UNKNOWN;

    companion object {
        fun read(
            pid: Int, user: Int, rules: List<Pair<String, String>>,
            retiredTargets: Set<String> = emptySet()
        ): RedirectView = try {
            File("/proc/$pid/mountinfo").useLines { classify(it, user, rules, retiredTargets) }
        } catch (_: IOException) {
            UNKNOWN
        } catch (_: SecurityException) {
            UNKNOWN
        }

        fun classify(
            lines: Sequence<String>, user: Int, rules: List<Pair<String, String>>,
            retiredTargets: Set<String> = emptySet()
        ): RedirectView {
            if (user < 0) return UNKNOWN
            val targets = rules.mapTo(retiredTargets.toMutableSet()) { it.second }
            if (targets.isEmpty()) return MATCH
            if (targets.any { !storagePath(it) } || rules.any { !storagePath(it.first) }) return UNKNOWN
            val table = MountTable.parse(lines) ?: return UNKNOWN
            var result = MATCH
            for (path in targets) {
                // Native 逐条从固定源树递归绑定。后挂的父目录遮住早先子挂载，
                // 后挂的同名目标覆盖旧目标。源树不受 /storage 上其他规则影响。
                val rule = rules.lastOrNull { path.under(it.second) }
                val source = rule?.let { it.first + path.removePrefix(it.second) } ?: path
                val expected = table.source(user, source) ?: return UNKNOWN
                val actual = table.resolve(path) ?: return UNKNOWN
                if (!actual.target.startsWith("/storage/")) return UNKNOWN
                // PRESERVE 和自绑定可能完全不改变来源。撤销时仍要排除多出的显式挂载，
                // 但不能把递归绑定带来的系统子挂载（如 Android/data）当成残留。
                val active = rule?.second == path
                if (expected.origin != actual.origin ||
                    (active && !actual.exact) ||
                    (!active && actual.exact && !expected.exact)) result = MISMATCH
            }
            return result
        }

        private fun storagePath(path: String) =
            path.startsWith("/storage/") && isCanonicalAbsolutePath(path)
    }
}

private fun String.under(parent: String): Boolean =
    this == parent || startsWith(parent.trimEnd('/') + "/")

private class MountTable private constructor(private val root: Node, private val children: Map<Int, List<Node>>) {
    private data class Node(
        val id: Int, val parent: Int, val device: String, val root: String, val target: String,
        val type: String
    )

    data class Origin(val device: String, val type: String, val root: String)
    data class View(val target: String, val origin: Origin, val exact: Boolean)

    fun source(user: Int, path: String): View? {
        val suffix = path.removePrefix("/storage")
        val modern = "/mnt/user/$user"
        val legacy = "/mnt/runtime/write"
        val direct = resolve(modern + suffix) ?: return null
        if (direct.target.startsWith("$modern/") && direct.origin.type != "sdcardfs") return direct
        val old = resolve(legacy + suffix) ?: return null
        return old.takeIf { it.target.startsWith("$legacy/") && it.origin.type == "sdcardfs" }
    }

    /** 按可达父挂载 ID 逐层进入最近的挂载点。绝不能对整张表直接取最长匹配路径。 */
    fun resolve(path: String): View? {
        var current = root
        while (true) {
            val candidates = children[current.id].orEmpty().filter { path.under(it.target) }
            val next = candidates.minByOrNull { it.target.length } ?: break
            if (candidates.count { it.target == next.target } != 1) return null
            current = next
        }
        val resolved = current.root.trimEnd('/') + path.removePrefix(current.target.trimEnd('/'))
        return View(current.target, Origin(current.device, current.type, resolved.ifEmpty { "/" }),
            current.target == path)
    }

    companion object {
        private val device = Regex("[0-9]+:[0-9]+")
        private val escape = Regex("""\\(040|011|012|134)""")
        private fun decode(path: String): String = escape.replace(path) {
            it.groupValues[1].toInt(8).toChar().toString()
        }

        fun parse(lines: Sequence<String>): MountTable? {
            val nodes = mutableMapOf<Int, Node>()
            for (line in lines) {
                val fields = line.split(' ', limit = 6)
                if (fields.size != 6) return null
                val raw = fields[4]
                if (raw != "/" && !raw.under("/mnt") && !raw.under("/storage")) continue
                val id = fields[0].toIntOrNull() ?: return null
                val parent = fields[1].toIntOrNull() ?: return null
                val target = decode(raw)
                val root = decode(fields[3])
                val fs = fields[5].substringAfter(" - ", "").split(' ', limit = 3)
                if (id <= 0 || parent < 0 || fs.size != 3 || fs.any { it.isEmpty() } ||
                    !device.matches(fields[2]) || !root.startsWith('/') || !target.startsWith('/')) return null
                val node = Node(id, parent, fields[2], root, target, fs.first())
                if (nodes.put(id, node) != null) return null
            }
            val root = nodes.values.singleOrNull { it.target == "/" && it.parent !in nodes } ?: return null
            val children = nodes.values.groupBy { it.parent }
            val stack = ArrayDeque<Node>()
            stack.add(root)
            var count = 0
            while (stack.isNotEmpty()) {
                val parent = stack.removeLast()
                count++
                for (child in children[parent.id].orEmpty()) {
                    if (!child.target.under(parent.target)) return null
                    stack.add(child)
                }
            }
            return if (count == nodes.size) MountTable(root, children) else null
        }
    }
}
