package me.gm.cleaner.runtime.server.hookbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeRecordingConfirmationTest {
    @Test fun redirectRefreshAloneDoesNotConfirmNativeRecording() {
        val status = JSONObject().put("lastApplySuccess", true)
            .put("appliedPublisherEpoch", "current").put("mountPointsGeneration", 2L)
        assertFalse(nativeRecordingConfirmed(status, "current", 4L))
        status.put("mountPointsGeneration", 4L)
        assertTrue(nativeRecordingConfirmed(status, "current", 4L))
        assertFalse(nativeRecordingConfirmed(status, "previous", 4L))
        assertFalse(nativeRecordingConfirmed(status.put("lastApplySuccess", false), "current", 4L))
    }
}
