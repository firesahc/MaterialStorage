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

    @Test fun sharedDirectoryOrUnknownMountsPreventRelease() {
        val shared = setOf(lease.path)
        assertFalse(mayReleaseLeaseDirectory(lease.path, shared, emptySet()))
        assertFalse(mayReleaseLeaseDirectory(lease.path, emptySet(), shared))
        assertFalse(mayReleaseLeaseDirectory(lease.path, emptySet(), null))
        assertTrue(mayReleaseLeaseDirectory(lease.path, emptySet(), emptySet()))
    }
}
