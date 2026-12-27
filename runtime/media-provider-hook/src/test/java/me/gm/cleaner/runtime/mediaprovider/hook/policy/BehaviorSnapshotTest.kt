package me.gm.cleaner.runtime.mediaprovider.hook.policy

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BehaviorSnapshotTest {
    private fun parse(text: String, prior: PreferencesHolder = PreferencesHolder()) =
        PolicyPreferencesParser.parse(JSONObject(text), prior)

    @Test fun legacyMissingAndExplicitEmptyHaveDistinctMeanings() {
        val legacy = parse(JSONObject().put(HookPolicyCache.LEGACY_PACKAGE_LIST, listOf("a")).toString())
        val retained = parse("{}", legacy)
        assertEquals(setOf("a"), retained.behavior.recordingExcludedPackages)
        assertEquals(setOf("a"), retained.behavior.suppressedPromptPackages)
        val cleared = parse(
            """{"behaviorRevision":"next","recordingExcludedPackages":[],"suppressedPromptPackages":[]}""",
            retained,
        )
        assertEquals("next", cleared.behavior.behaviorRevision)
        assertTrue(cleared.behavior.recordingExcludedPackages.isEmpty())
        assertTrue(cleared.behavior.suppressedPromptPackages.isEmpty())
        assertEquals(setOf("a"), legacy.behavior.recordingExcludedPackages)
    }

    @Test fun malformedSnapshotsCannotPartiallyApply() {
        val prior = parse("""{"recordingExcludedPackages":["a"],"suppressedPromptPackages":[]}""")
        for (payload in listOf(
            """{"recordingExcludedPackages":[]}""",
            """{"behaviorRevision":"next"}""",
            """{"recordingExcludedPackages":[],"suppressedPromptPackages":null}""",
            """{"recordingExcludedPackages":[],"suppressedPromptPackages":[1]}""",
            """{"recordingExcludedPackages":[" "],"suppressedPromptPackages":[]}""",
        )) {
            assertThrows(Exception::class.java) { parse(payload, prior) }
        }
        assertEquals(setOf("a"), prior.behavior.recordingExcludedPackages)
        assertTrue(prior.behavior.suppressedPromptPackages.isEmpty())
    }

    @Test fun existingSessionSurvivesSilentModeAndUnrelatedUpdates() {
        val rules = HookPolicyCache.compileRedirectRules(JSONObject("""
            {"storageRedirectRules":{"a":{"0":[{"source":"/dst","target":"/src"}]}}}
        """)).getValue("a")
        val refreshed = parse("""{
            "behaviorRevision":"new","recordExternalAppSpecificStorage":true,
            "recordingExcludedPackages":["other"],"suppressedPromptPackages":["a"]
        }""")
        val policy = refreshed.queryPolicy("a", rules)!!
        assertFalse(policy.prompt)
        assertTrue(policy.retainsSession("/src/file", "/dst/file"))
        assertFalse(policy.retainsSession("/src/file", "/previous/file"))
        val stopped = PreferencesHolder(refreshed.behavior.copy(recordingExcludedPackages = setOf("a")))
        assertNull(stopped.queryPolicy("a", rules))
    }

    @Test fun recordingAndPromptingAreIndependentEvenWithAggressivePreference() {
        val current = parse("""{
            "recordSharedStorage":true,"recordExternalAppSpecificStorage":true,
            "aggressivelyPromptForReadingMediaFiles":true,
            "recordingExcludedPackages":["a","both"],"suppressedPromptPackages":["b","both"]
        }""")
        assertFalse(current.recordEvent(null, 1))
        assertFalse(current.recordEvent(" ", 1))
        assertFalse(current.recordEvent("b", -1))
        assertFalse(current.recordEvent("a", 1))
        assertTrue(current.recordEvent("b", 1))
        assertNull(current.queryPolicy("a", emptyMap()))
        assertNull(current.queryPolicy("both", emptyMap()))
        val silent = current.queryPolicy("b", emptyMap())!!
        assertTrue(silent.record)
        assertFalse(silent.prompt)
        assertFalse(silent.aggressive)
        val normal = current.queryPolicy("other", emptyMap())!!
        assertTrue(normal.record && normal.prompt && !normal.aggressive)
        val direct = PreferencesHolder(current.behavior.copy(recordExternalAppSpecificStorage = false))
        assertTrue(direct.queryPolicy("a", emptyMap())!!.aggressive)
        assertNull(direct.queryPolicy("b", emptyMap()))
        val untrusted = PreferencesHolder(current.behavior.copy(behaviorTrusted = false))
        assertNull(untrusted.queryPolicy("other", emptyMap()))
        assertFalse(untrusted.recordEvent("other", 1))
    }
}
