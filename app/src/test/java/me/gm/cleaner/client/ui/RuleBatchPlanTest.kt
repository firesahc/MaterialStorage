package me.gm.cleaner.client.ui

import me.gm.cleaner.core.config.FileConfiguredPolicyStore
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.getPackageReadOnly
import me.gm.cleaner.core.config.getPackageSrZipped
import me.gm.cleaner.core.config.replaceReadOnlyRules
import me.gm.cleaner.core.config.replaceRedirectRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuleBatchPlanTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { FileConfiguredPolicyStore(folder.root) }
    private val original = listOf("/a" to "/b", "/a" to "/b", "/c" to "/c")

    @Test fun previewMatchesCommitIncludingRepeatedRulesAndExplicitClears() {
        store.updateRedirect(store.readRedirect().revision) {
            it.replaceRedirectRules(original, listOf("replace", "clear", "keep", "other"))
        }
        val rules = mapOf("new" to original, "replace" to original.reversed(),
            "clear" to emptyList(), "keep" to original)
        val preview = RuleBatchPlan.mounts(store.readSnapshot(), rules)
        assertEquals(3, preview.changedCount)
        assertEquals(mapOf("new" to RuleChange.ADD, "replace" to RuleChange.REPLACE,
            "clear" to RuleChange.CLEAR, "keep" to RuleChange.KEEP), preview.changes)
        assertEquals(original, store.getPackageSrZipped("clear"))
        assertTrue(preview.commit(store).success)
        rules.forEach { (pkg, entries) -> assertEquals(entries, store.getPackageSrZipped(pkg)) }
        assertEquals(original, store.getPackageSrZipped("other"))
    }

    @Test fun stalePreviewCannotOverwriteNewRulesOrApplyDerivedReadOnlyPaths() {
        val before = store.readSnapshot()
        val mounts = RuleBatchPlan.mounts(before, mapOf("a" to original))
        val readOnly = RuleBatchPlan.readOnly(before, mapOf("a" to listOf("/b")))
        store.updateRedirect(before.redirect.revision) {
            it.replaceRedirectRules(listOf("/x" to "/b"), listOf("a"))
        }
        for (plan in listOf(mounts, readOnly)) {
            assertEquals(PolicyStoreFailureKind.REVISION_CONFLICT, plan.commit(store).failureKind)
        }
        assertTrue(store.getPackageReadOnly("a").isEmpty())
        assertEquals(listOf("/x" to "/b"), store.getPackageSrZipped("a"))
    }

    @Test fun readOnlyUsesFinalFilteredPathsAndRequiresMatchingRevision() {
        store.updateReadOnly(store.readReadOnly().revision) {
            it.replaceReadOnlyRules(listOf("/a"), listOf("first", "second"))
        }
        val plan = RuleBatchPlan.readOnly(store.readSnapshot(), mapOf(
            "first" to listOf("/a//"), "second" to emptyList()))
        assertEquals(RuleChange.KEEP, plan.changes["first"])
        assertEquals(RuleChange.CLEAR, plan.changes["second"])
        store.updateReadOnly(store.readReadOnly().revision) {
            it.replaceReadOnlyRules(listOf("/new"), listOf("second"))
        }
        assertEquals(PolicyStoreFailureKind.REVISION_CONFLICT, plan.commit(store).failureKind)
        assertEquals(listOf("/new"), store.getPackageReadOnly("second"))
    }

    @Test fun invalidImportDoesNotProducePartialPreview() {
        val parsed = parseMountImport("""{"a":[["/a","/b"]],"b":[]}""")
        assertEquals(listOf("/a" to "/b"), parsed["a"])
        assertEquals(emptyList<Pair<String, String>>(), parsed["b"])
        assertThrows(IllegalArgumentException::class.java) {
            parseMountImport("""{"a":[["/a","/b"],["/x"]]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuleBatchPlan.mounts(store.readSnapshot(), mapOf("a" to listOf("relative" to "/ok")))
        }
    }
}
