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
        val policy = refreshed.queryPolicy("a", rules, 12345)!!
        assertFalse(policy.prompt)
        assertTrue(policy.retainsSession("/src/file", "/dst/file"))
        assertFalse(policy.retainsSession("/src/file", "/previous/file"))
        val stopped = PreferencesHolder(refreshed.behavior.copy(recordingExcludedPackages = setOf("a")))
        assertNull(stopped.queryPolicy("a", rules, 12345))
    }

    @Test fun recordingAndPromptingAreIndependentEvenWithAggressivePreference() {
        val current = parse("""{
            "recordSharedStorage":true,"recordExternalAppSpecificStorage":true,
            "aggressivelyPromptForReadingMediaFiles":true,
            "recordingExcludedPackages":["a","both"],"suppressedPromptPackages":["b","both"]
        }""")
        assertFalse(current.recordEvent(null, 1, "/storage/emulated/0/Pictures/file"))
        assertFalse(current.recordEvent(" ", 1, "/storage/emulated/0/Pictures/file"))
        assertFalse(current.recordEvent("b", -1, "/storage/emulated/0/Pictures/file"))
        assertFalse(current.recordEvent("a", 1, "/storage/emulated/0/Pictures/file"))
        assertTrue(current.recordEvent("b", 1, "/storage/emulated/0/Pictures/file"))
        assertNull(current.queryPolicy("a", emptyMap(), 12345))
        assertNull(current.queryPolicy("both", emptyMap(), 12345))
        val silent = current.queryPolicy("b", emptyMap(), 12345)!!
        assertTrue(silent.record)
        assertFalse(silent.prompt)
        assertFalse(silent.aggressive)
        val normal = current.queryPolicy("other", emptyMap(), 12345)!!
        assertTrue(normal.record && normal.prompt && !normal.aggressive)
        val direct = PreferencesHolder(current.behavior.copy(recordExternalAppSpecificStorage = false))
        assertTrue(direct.queryPolicy("a", emptyMap(), 12345)!!.aggressive)
        assertNull(direct.queryPolicy("b", emptyMap(), 12345))
        val untrusted = PreferencesHolder(current.behavior.copy(behaviorTrusted = false))
        assertNull(untrusted.queryPolicy("other", emptyMap(), 12345))
        assertFalse(untrusted.recordEvent("other", 1, "/storage/emulated/0/Pictures/file"))
    }

    @Test fun recordingScopeSeparatesSharedEventsAndTheActualQueryUser() {
        val scoped = PolicyPreferencesParser.parse(JSONObject("""{
            "recordSharedStorage":true,"recordExternalAppSpecificStorage":true,
            "externalRecordingMode":"balanced","externalRecordingPackages":[],
            "aggressivelyPromptForReadingMediaFiles":true
        }"""), PreferencesHolder(), mapOf("a" to setOf(999)))
        val uid = 99912345
        val data = "/storage/emulated/999/Android/data/a/cache/f"
        assertTrue(scoped.recordEvent("a", uid, data))
        assertFalse(scoped.recordEvent("a", 12345, data))
        assertFalse(scoped.recordEvent("a", 12345, data.replace("999", "0")))
        assertTrue(scoped.recordEvent("a", 12345, "/storage/emulated/0/Pictures/f"))
        assertNull(scoped.queryPolicy("a", emptyMap(), 12345))
        assertNull(scoped.queryPolicy("a", emptyMap(), -1))
        val rules = HookPolicyCache.compileRedirectRules(JSONObject("""
            {"storageRedirectRules":{"a":{"999":[{"source":"/dst","target":"/storage/emulated/999"}]}}}
        """)).getValue("a")
        val selected = scoped.queryPolicy("a", rules, uid)!!
        assertTrue(selected.record)
        assertNull(selected.mountedPath("/storage/emulated/0/path"))
        assertEquals("/dst/path", selected.mountedPath("/storage/emulated/999/path"))
    }

    @Test fun customModeNeverFallsBackToFullWhenSelectionIsMissingOrEmpty() {
        for (invalid in listOf(
            """{"externalRecordingMode":"custom"}""",
            """{"externalRecordingPackages":[]}""",
            """{"externalRecordingMode":"other","externalRecordingPackages":[]}""",
        )) assertThrows(Exception::class.java) { parse(invalid) }
        val empty = parse("""{
            "recordSharedStorage":true,"recordExternalAppSpecificStorage":true,
            "externalRecordingMode":"custom","externalRecordingPackages":[]
        }""")
        val own = "/storage/emulated/0/Android/data/a/file"
        assertFalse(empty.recordEvent("a", 12345, own))
        assertTrue(empty.recordEvent("a", 12345, "/storage/emulated/0/Pictures/moved"))
        val selected = PreferencesHolder(empty.behavior.copy(externalRecordingPackages = setOf("a")))
        assertTrue(selected.recordEvent("a", 12345, own))
        assertFalse(PreferencesHolder(selected.behavior.copy(recordingExcludedPackages = setOf("a")))
            .recordEvent("a", 12345, own))
    }
}
