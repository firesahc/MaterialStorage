package me.gm.cleaner.core.storage.redirect.domain

/** 只对主卷自身 Android/data 改变记录范围。其他包、obb、media 沿用共享记录判断。 */
enum class RecordingPath {
    SHARED, OWN_DATA, INVALID;

    companion object {
        private const val DATA = "/Android/data/"
        private const val EMULATED = "/storage/emulated"

        fun classify(packageName: String, userId: Int, path: String, parent: String = EMULATED): RecordingPath {
            if (!under(path, parent)) return SHARED
            if (path.regionMatches(parent.length, DATA, 0, DATA.length, ignoreCase = true)) return INVALID
            val end = path.indexOf('/', parent.length + 1)
            if (end < 0) return SHARED
            if (path.contains("//") || path.contains("/../") || path.contains("/./") ||
                path.endsWith("/..") || path.endsWith("/.") || path.contains('\u0000')
            ) return INVALID
            if (!path.regionMatches(end, DATA, 0, DATA.length, ignoreCase = true)) return SHARED
            val start = end + DATA.length
            val after = start + packageName.length
            if (!path.regionMatches(start, packageName, 0, packageName.length, ignoreCase = true) ||
                (after != path.length && path[after] != '/')
            ) return SHARED
            return if (matchesUser(path, userId, parent)) OWN_DATA else INVALID
        }

        private fun under(path: String, parent: String): Boolean =
            path.startsWith(parent, ignoreCase = true) && path.getOrNull(parent.length) == '/'

        /** 无显式用户的卷沿用调用方身份。主卷用户段损坏或与调用方不符时拒绝。 */
        fun matchesUser(path: String, userId: Int, parent: String = EMULATED): Boolean {
            if (userId < 0) return false
            if (!under(path, parent)) return true
            val start = parent.length + 1
            val end = path.indexOf('/', start).let { if (it < 0) path.length else it }
            return path.substring(start, end) == userId.toString()
        }
    }
}
