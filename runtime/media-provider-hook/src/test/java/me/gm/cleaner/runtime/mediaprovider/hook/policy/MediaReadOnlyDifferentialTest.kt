package me.gm.cleaner.runtime.mediaprovider.hook.policy

import me.gm.cleaner.core.storage.redirect.domain.MountPlanDeriver
import me.gm.cleaner.core.storage.redirect.domain.RedirectRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaReadOnlyDifferentialTest {
    private val owner = "/storage/emulated/0"
    private val work = "/storage/emulated/10"
    private val pkg = "test.app"
    private val rules = setOf("$owner/Pictures/", "/mnt/user/0/primary/docs", "/other/a.jpg")
    private val snapshot = ReadOnlyPolicyCache.ReadOnlyHolder(mapOf(pkg to rules), 7L)

    @Test
    fun `原有 FUSE 路径转换和零代放行语义保持不变`() {
        val oldUserPattern = Regex("(?i)(^/[^/]+/[^/]+/)([0-9]+)(/.*)?")
        for (path in listOf(
            "$owner/Pictures", "$work/Pictures/a.jpg", "$work/Pictures//album/",
            "$work/Pictures2/a.jpg", "$owner/pictures", "$work", "/mnt/user/999/primary/docs/a",
            "/other/a.jpg", "/other/a.jpg2", "/data/media/10/Pictures/a.jpg", "",
        )) {
            val match = oldUserPattern.matchEntire(path)
            val previous = if (match == null) path else match.groupValues[1] + "0" + match.groupValues[3]
            val expected = ReadOnlyPathMatcher.matchesAny(rules, previous)
            assertEquals(path, expected, snapshot.isReadOnly(pkg, path))
            assertFalse(snapshot.isReadOnly("unconfigured", path))
            assertFalse(snapshot.copy(generation = 0L).isReadOnly(pkg, path))
        }
    }

    @Test
    fun `多用户媒体路径先按实际用户解释再统一按零用户匹配`() {
        val mappings = MountPlanDeriver.compile(listOf(RedirectRule("$work/Pictures", "$work/Public")))
        val file = "$work/Pictures/a.jpg"
        assertFalse(snapshot.isReadOnly(pkg, file, mappings))
        val agreed = snapshot.copy(data = mapOf(pkg to rules + "$owner/Public"))
        assertTrue(agreed.isReadOnly(pkg, file, mappings))
        assertFalse(agreed.isReadOnly(pkg, "$work/PicturesBackup/a.jpg", mappings))
    }

    @Test
    fun `多个别名不通过任一命中扩大原始路径的只读范围`() {
        val mappings = MountPlanDeriver.compile(listOf(
            RedirectRule("/backing", "/left"),
            RedirectRule("/backing", "/right"),
        ))
        fun matches(vararg paths: String) = snapshot.copy(data = mapOf(pkg to paths.toSet()))
            .isReadOnly(pkg, "/backing/file", mappings)
        assertFalse(matches("/left", "/right"))
        assertFalse(matches("/backing", "/left"))
        assertTrue(matches("/backing", "/left", "/right"))
    }

    @Test
    fun `顺序解释过滤被 PRESERVE 覆盖的反向候选`() {
        val mappings = MountPlanDeriver.compile(listOf(
            RedirectRule("$work/Pictures", "$work/Public"),
            RedirectRule("$work/Public", "$work/Public"),
        ))
        assertTrue(snapshot.isReadOnly(pkg, "$work/Pictures/a.jpg", mappings))
    }

    @Test
    fun `媒体路径不能再次当作重定向输入或依赖不完整的别名闭包`() {
        val file = "$work/Pictures/a.jpg"
        val nonTerminal = listOf(RedirectRule("$work/Backing", "$work/Pictures"))
        assertFalse(snapshot.isReadOnly(pkg, file, MountPlanDeriver.compile(nonTerminal)))
        val aliases = List(256) { RedirectRule("$work/Pictures", "$work/Alias$it") }
        val allProtected = snapshot.copy(data = mapOf(pkg to setOf(owner)))
        assertFalse(allProtected.isReadOnly(pkg, file, MountPlanDeriver.compile(aliases)))
    }
}
