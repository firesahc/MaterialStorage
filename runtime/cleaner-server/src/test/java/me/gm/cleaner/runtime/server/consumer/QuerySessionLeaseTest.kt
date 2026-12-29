package me.gm.cleaner.runtime.server.consumer

import me.gm.cleaner.core.storage.redirect.domain.RuntimeBehaviorPolicy
import org.junit.Assert.*
import org.junit.Test

class QuerySessionLeaseTest {
    private val lease = QueryLease.parse("""{
        "packageName":"a","uid":12345,"originalPath":"/src","mountedPath":"/dst",
        "expiresAt":100,"behaviorRevision":"version"
    }""")

    @Test fun currentUidOwnershipAndRecordingPolicyRequired() {
        val policy = RuntimeBehaviorPolicy(
            recordExternalAppSpecificStorage = true,
            behaviorRevision = "version",
            suppressedPromptPackages = setOf("a"),
        )
        val owners = listOf("a", "other")
        assertTrue(lease.allowed(policy, owners))
        assertFalse(lease.allowed(policy, listOf("other")))
        assertFalse(lease.allowed(policy.copy(recordingExcludedPackages = setOf("a")), owners))
        assertTrue(lease.allowed(policy.copy(behaviorRevision = "changed"), owners))
        assertFalse(lease.allowed(policy.copy(behaviorTrusted = false), owners))
        assertFalse(lease.allowed(policy.copy(recordExternalAppSpecificStorage = false), owners))
    }

    @Test fun onlyExpiryPackageStopOrChangedMappingRetiresTrustedLease() {
        val current = RuntimeBehaviorPolicy(
            recordExternalAppSpecificStorage = true,
            behaviorRevision = "new",
            suppressedPromptPackages = setOf("a"),
            recordingExcludedPackages = setOf("other"),
        )
        assertFalse(lease.retired(current, 99, "/dst"))
        assertFalse(lease.retired(current.copy(behaviorTrusted = false), 100, "/different"))
        assertTrue(lease.retired(current, 100, "/dst"))
        assertTrue(lease.retired(current, 99, "/different"))
        assertTrue(lease.retired(current.copy(recordingExcludedPackages = setOf("a")), 99, "/dst"))
    }

    private val directory = LeaseDirectoryId(dev = 2, inode = 3, changed = 100, changedNanos = 4)

    private fun mayRelease(
        path: String = lease.path,
        active: Set<String> = emptySet(),
        mounts: Set<String>? = emptySet(),
        pending: Boolean = false,
        owned: LeaseDirectoryId? = directory,
        current: LeaseDirectoryId? = directory,
    ) = mayReleaseLeaseDirectory(path, active, mounts, pending, owned) { current }

    @Test fun sharedDirectoryOrUnknownMountsPreventRelease() {
        val shared = setOf(lease.path)
        assertFalse(mayRelease(active = shared))
        assertFalse(mayRelease(mounts = shared))
        assertFalse(mayRelease("/Photos", active = setOf("/photos")))
        assertFalse(mayRelease("/Photos", mounts = setOf("/photos")))
        assertFalse(mayRelease(mounts = null))
        assertTrue(mayRelease())
    }

    @Test fun pendingBatchAndUnpreparedDescendantsProtectTheEmptyParent() {
        assertFalse(mayRelease(pending = true))
        assertFalse(mayRelease("/Photos", active = setOf("/photos/new")))
        assertFalse(mayRelease("/Photos", mounts = setOf("/photos/new/child")))
        assertTrue(mayRelease("/Photos", setOf("/Photos2"), setOf("/Photos-other")))
        assertTrue(mayRelease("/Photos/leaf", mounts = setOf("/Photos")))
    }

    @Test fun onlySelfCreatedDirectoriesWithMatchingIdentityAreEligible() {
        assertFalse(mayRelease(owned = null, current = null))
        assertFalse(mayRelease(owned = null))
        assertFalse(mayRelease(current = null))
        assertFalse(mayRelease(current = directory.copy(dev = 5)))
        assertFalse(mayRelease(current = directory.copy(inode = 6)))
        assertFalse(mayRelease(current = directory.copy(changedNanos = 7)))
        val legacy = directory.copy(changedNanos = null)
        assertTrue(mayRelease(owned = legacy, current = legacy))
        assertFalse(mayRelease(owned = legacy, current = legacy.copy(changed = 101)))
    }

    @Test fun modifiedUtf8CannotAddressEveryDirectoryName() {
        assertFalse(mayRelease("/Photos/📷"))
        assertTrue(mayRelease("/Photos/照片"))
    }

    @Test fun balancedLeasesRetireWhenTheLastRuleForTheirOwnUserDisappears() {
        val policy = RuntimeBehaviorPolicy(
            recordExternalAppSpecificStorage = true, externalRecordingMode = "balanced",
            redirectUsers = mapOf("a" to setOf(999)),
        )
        val clone = lease.copy(uid = 99912345)
        assertFalse(lease.allowed(policy, listOf("a")))
        assertTrue(lease.retired(policy, 99, "/dst"))
        assertTrue(clone.allowed(policy, listOf("a")))
        assertFalse(clone.retired(policy, 99, "/dst"))
        assertTrue(clone.retired(policy.copy(redirectUsers = emptyMap()), 99, "/dst"))
    }
}
