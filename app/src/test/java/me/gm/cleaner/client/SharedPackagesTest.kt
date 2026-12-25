package me.gm.cleaner.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedPackagesTest {
    private val target = PackageIdentity("com.target", 10001, "group", "common")

    @Test
    fun uidAndProcessScopesAreIndependentAndStableAcrossMemberOrder() {
        val members = listOf(
            target,
            target.copy(name = "com.alpha", process = "private"),
            target.copy(name = "com.beta", sharedId = null),
            target.copy(name = "com.gamma", sharedId = "other", process = "private"),
        )
        val expected = PackageAssociations(
            uidPackages = listOf("com.alpha", target.name),
            processPackages = listOf("com.beta", target.name),
        )
        assertEquals(expected, resolveAssociations(target, members))
        assertEquals(expected, resolveAssociations(target, members.reversed()))
    }

    @Test
    fun absentIdentifiersDoNotGroupUnrelatedPackages() {
        val single = target.copy(sharedId = null, process = null)
        assertEquals(
            PackageAssociations(listOf(single.name), listOf(single.name)),
            resolveAssociations(single, listOf(single, single.copy(name = "com.other"))),
        )
    }

    @Test
    fun emptyMembershipOrMissingTargetCannotAuthorizeWrites() {
        assertNull(resolveAssociations(target, emptyList()))
        assertNull(resolveAssociations(target, listOf(target.copy(name = "com.other"))))
    }

    @Test
    fun changedTargetIdentityRequiresFreshPackageInfo() {
        assertNull(resolveAssociations(target, listOf(target.copy(process = "changed"))))
        assertNull(resolveAssociations(target, listOf(target.copy(sharedId = "changed"))))
    }

    @Test
    fun duplicateOrBlankNamesInvalidateTheWholeResult() {
        assertNull(resolveAssociations(target, listOf(target, target)))
        assertNull(resolveAssociations(target, listOf(target, target.copy(process = "other"))))
        assertNull(resolveAssociations(target, listOf(target, target.copy(name = " "))))
    }

    @Test
    fun sameAppIdInAnotherAndroidUserInvalidatesTheWholeResult() {
        val otherUser = target.copy(name = "com.other", uid = target.uid + 100000)
        assertNull(resolveAssociations(target, listOf(target, otherUser)))
    }
}
