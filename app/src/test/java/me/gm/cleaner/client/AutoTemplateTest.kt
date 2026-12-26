package me.gm.cleaner.client

import me.gm.cleaner.core.config.FileConfiguredPolicyStore
import me.gm.cleaner.core.config.PolicyStoreFailureKind
import me.gm.cleaner.core.config.replaceRedirectRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutoTemplateTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { FileConfiguredPolicyStore(folder.root) }
    private val members = listOf("test.app", "test.sibling")
    private val scope = PackageAssociations(members + "test.other", members)
    private val rules = listOf("/storage/emulated/0/A" to "/storage/emulated/0/B")
    private val updated = listOf("/storage/emulated/0/A" to "/storage/emulated/0/C")

    private fun applyTemplate(): AppliedTemplate {
        val result = store.addTemplate(store.readRedirect().revision, members, rules)
        assertTrue(result.toString(), result.success && result.changed)
        return AppliedTemplate(result.revision, scope)
    }

    @Test fun onlyPrimaryUserInstallationsAreEligible() {
        val installation = TemplateInstallation("test.app", 10001, 100, 100)
        assertTrue(installation.eligible)
        assertFalse(installation.copy(uid = 99910001).eligible)
        assertFalse(installation.copy(uid = -1).eligible)
        assertFalse(installation.copy(installedAt = 0).eligible)
    }

    @Test fun existingSiblingRulesPreventEntireTemplateWrite() {
        val result = store.addTemplate(store.readRedirect().revision, listOf(members.last()), updated)
        assertTrue(result.changed)
        val before = store.readRedirect()
        assertFalse(store.addTemplate(before.revision, members, rules).changed)
        assertEquals(before, store.readRedirect())
    }

    @Test fun rejectIncompleteOrChangedScopeAndMissingRevision() {
        val applied = applyTemplate()
        assertNull(applied.update(store, null))
        assertNull(applied.update(store, scope.copy(uidPackages = members)))
        assertNull(applied.update(store, scope.copy(processPackages = members.take(1))))
        assertNull(applied.copy(revision = "").update(store, scope))
        assertNull(applied.update(store, scope, emptyList()))
        assertEquals(applied.revision, store.readRedirect().revision)
    }

    @Test fun staleNotificationAndOnlineRefreshDoNotOverwriteManualEdit() {
        val applied = applyTemplate()
        val edit = store.updateRedirect(applied.revision) { it.replaceRedirectRules(updated, members) }
        assertTrue(edit.changed)
        assertEquals(PolicyStoreFailureKind.REVISION_CONFLICT, applied.update(store, scope)?.failureKind)
        assertEquals(PolicyStoreFailureKind.REVISION_CONFLICT, applied.update(store, scope, rules)?.failureKind)
        assertEquals(edit.revision, store.readRedirect().revision)
    }

    @Test fun refreshedTemplateRequiresFreshUndoRevision() {
        val original = applyTemplate()
        val refresh = original.update(store, scope, updated)!!
        assertTrue(refresh.changed)
        assertFalse(original.update(store, scope)!!.success)
        assertTrue(original.copy(revision = refresh.revision).update(store, scope)!!.changed)
        assertTrue(store.readRedirect().envelope.redirectPolicies.isEmpty())
    }
}
