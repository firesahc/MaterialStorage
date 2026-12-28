package me.gm.cleaner.core.storage.redirect.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingPathTest {
    @Test fun ownDataRequiresTheExactPackageAndUserSegment() {
        val own = "/storage/emulated/999/Android/data/com.test"
        for (path in listOf(own, "$own/cache/a", own.lowercase())) {
            assertEquals(RecordingPath.OWN_DATA, RecordingPath.classify("com.test", 999, path))
            assertEquals(RecordingPath.INVALID, RecordingPath.classify("com.test", 0, path))
        }
        for (path in listOf("$own.beta", own.replace("data", "obb"), own.replace("data", "media"),
            own.replace("emulated", "other"), "/storage/emulated/999/Pictures/a")) {
            assertEquals(RecordingPath.SHARED, RecordingPath.classify("com.test", 999, path))
        }
        for (path in listOf("$own/../a", own.replace("999", "unknown"), own.replace("999", "999999999999"))) {
            assertEquals(RecordingPath.INVALID, RecordingPath.classify("com.test", 999, path))
        }
    }
}
