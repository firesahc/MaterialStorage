package me.gm.cleaner.runtime.server.vfs.mount

import me.gm.cleaner.runtime.server.vfs.mount.RedirectView.MATCH
import me.gm.cleaner.runtime.server.vfs.mount.RedirectView.MISMATCH
import me.gm.cleaner.runtime.server.vfs.mount.RedirectView.UNKNOWN
import org.junit.Assert.assertEquals
import org.junit.Test

class RedirectViewTest {
    private val home = "/storage/emulated/0"
    private val base = listOf(
        "1 99 0:1 / / rw - rootfs rootfs rw",
        "2 1 0:20 /user/0 /storage rw - tmpfs tmpfs rw",
        "3 1 0:34 / /mnt/user/0/emulated rw - fuse /dev/fuse rw",
        "4 2 0:34 / /storage/emulated rw - fuse /dev/fuse rw",
    )
    private val a = "$home/A" to "$home/T"
    private val b = "$home/B" to "$home/T"
    private val bind = "5 4 0:34 /0/A $home/T rw master:70 - fuse /dev/fuse rw"

    private fun view(
        vararg lines: String, rules: List<Pair<String, String>> = listOf(a),
        retired: Set<String> = emptySet()
    ) = RedirectView.classify((base + lines).asSequence(), 0, rules, retired)

    @Test fun visibleTargetNeedsCorrectRootAndDevice() {
        assertEquals(MATCH, view(bind))
        assertEquals(MISMATCH, view())
        assertEquals(MISMATCH, view(bind, rules = listOf(b)))
        assertEquals(MISMATCH, view(bind.replace("0:34", "0:99")))
        assertEquals(MISMATCH, view(bind.replace("/0/A", "/999/A")))
        assertEquals(MISMATCH, view(bind.replace("$home/T", "$home/TT")))
    }

    @Test fun retiredTargetsMustReturnToBaseline() {
        val retired = setOf(a.second)
        assertEquals(MISMATCH, view(bind, rules = emptyList(), retired = retired))
        assertEquals(MATCH, view(rules = emptyList(), retired = retired))
        assertEquals(MATCH, view(bind, rules = listOf(a), retired = retired))
        val direct = "254:46 /media/0/Android/data"
        val fs = "rw - f2fs /dev/block/dm-46 rw"
        assertEquals(MATCH, view(
            "6 3 $direct /mnt/user/0/emulated/0/Android/data $fs",
            "7 4 $direct $home/Android/data $fs",
            rules = emptyList(), retired = setOf("$home/Android/data")
        ))
    }

    @Test fun lastVisibleBindWinsEvenWhenTableIsUnordered() {
        val top = "6 5 0:34 /0/B $home/T rw - fuse /dev/fuse rw"
        assertEquals(MATCH, view(top, bind, rules = listOf(a, a, b)))
        assertEquals(MISMATCH, view(top, bind, rules = listOf(b, a)))
        assertEquals(MATCH, view(top, bind, "7 6 0:34 /0/A $home/T rw - fuse /dev/fuse rw",
            rules = listOf(a, b, a)))
    }

    @Test fun laterParentHidesEarlierChildAndRetiredChildrenFollowParent() {
        val root = "6 4 0:34 /0/box $home rw - fuse /dev/fuse rw"
        val parent = "$home/box" to home
        assertEquals(MATCH, view(bind, root, rules = listOf(a, parent)))
        assertEquals(MATCH, view(root, rules = listOf(parent), retired = setOf(a.second)))
        assertEquals(MISMATCH, view(bind, root, rules = listOf(parent, a)))
        assertEquals(MATCH, view(bind.replace("5 4", "5 6"), root, rules = listOf(parent, a)))
        assertEquals(MISMATCH, view(root, rules = emptyList(), retired = setOf(home)))
    }

    @Test fun preserveMustActuallyOverrideParent() {
        val preserve = "$home/T/keep" to "$home/T/keep"
        val rules = listOf(a, preserve)
        assertEquals(MISMATCH, view(bind, rules = rules))
        assertEquals(MATCH, view(bind, "6 5 0:34 /0/T/keep $home/T/keep rw - fuse /dev/fuse rw",
            rules = rules))
        assertEquals(MISMATCH, view(rules = listOf(preserve)))
        assertEquals(MATCH, view("6 4 0:34 /0/T/keep $home/T/keep rw - fuse /dev/fuse rw",
            rules = listOf(preserve)))
    }

    @Test fun sourceRemainsInNativeSourceTree() {
        val alias = "$home/B" to "$home/A"
        assertEquals(MATCH, view(bind, "6 4 0:34 /0/B $home/A rw - fuse /dev/fuse rw",
            rules = listOf(a, alias)))
    }

    @Test fun retiredSelfBindNeedsMoreThanAnEqualOrigin() {
        val retired = setOf(a.second)
        val self = bind.replace("/0/A ", "/0/T ")
        assertEquals(MISMATCH, view(self, rules = emptyList(), retired = retired))
        val root = "6 4 0:34 /0/box $home rw - fuse /dev/fuse rw"
        val rules = listOf("$home/box" to home)
        val extra = "7 6 0:34 /0/box/T $home/T rw - fuse /dev/fuse rw"
        assertEquals(MISMATCH, view(root, extra, rules = rules, retired = retired))
        val system = "8 3 0:34 /0/box/T /mnt/user/0/emulated/0/box/T rw - fuse /dev/fuse rw"
        assertEquals(MATCH, view(root, extra, system, rules = rules, retired = retired))
    }

    @Test fun crossVolumeAndEscapedFields() {
        val path = "/storage/1234-ABCD/我的 A\\B"
        val rule = path to "$home/空 格"
        val volume = "6 1 0:77 / /mnt/user/0/1234-ABCD rw - fuse /dev/fuse rw"
        val target = """7 4 0:77 /我的\040A\134B $home/空\040格 rw - fuse /dev/fuse rw"""
        assertEquals(MATCH, view(volume, target, rules = listOf(rule)))
        assertEquals(UNKNOWN, view(target, rules = listOf(rule)))
        assertEquals(MISMATCH, view(volume, target.replace("0:77", "0:34"), rules = listOf(rule)))
    }

    @Test fun secondaryUserAndLegacySource() {
        val clone = (base + bind).map { it.replace("/0/", "/999/") }
        val rules = listOf("/storage/emulated/999/A" to "/storage/emulated/999/T")
        assertEquals(MATCH, RedirectView.classify(clone.asSequence(), 999, rules))
        assertEquals(UNKNOWN, RedirectView.classify(clone.asSequence(), 0, rules))
        val legacy = (base + bind).map {
            it.replace("/mnt/user/0", "/mnt/runtime/write").replace("fuse /dev/fuse", "sdcardfs /data/media")
        }
        assertEquals(MATCH, RedirectView.classify(legacy.asSequence(), 0, listOf(a)))
    }

    @Test fun invalidOrAmbiguousEvidenceStaysUnknown() {
        assertEquals(UNKNOWN, RedirectView.read(-1, 0, listOf(a)))
        assertEquals(UNKNOWN, view(bind, "broken"))
        assertEquals(UNKNOWN, view(bind, bind))
        assertEquals(UNKNOWN, view(bind.replace("5 4", "5 9")))
        assertEquals(UNKNOWN, view(bind.replace("5 4", "5 5")))
        assertEquals(UNKNOWN, view(bind, bind.replace("5 4", "6 4")))
        assertEquals(UNKNOWN, view(bind, rules = listOf("/storage/../A" to a.second)))
        assertEquals(UNKNOWN, RedirectView.classify(emptySequence(), 0, listOf(a)))
    }
}
