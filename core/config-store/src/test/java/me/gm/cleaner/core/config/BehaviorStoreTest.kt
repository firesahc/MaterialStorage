package me.gm.cleaner.core.config

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BehaviorStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val target get() = folder.root.resolve("behavior.json")
    private val legacy get() = folder.root.resolve("deny_list")
    private val store by lazy { BehaviorStore(folder.root) }

    @Test fun legacyMigrationDeduplicatesAndClearingSurvivesRestart() {
        legacy.writeText("a\r\nb\na\n\n")
        val old = setOf("a", "b")
        val expected = BehaviorConfig(old, old, old, migrationPending = true)
        assertEquals(expected, store.read())
        assertFalse(target.exists())
        assertEquals(expected, store.update { it })
        assertEquals("a\r\nb\na\n\n", legacy.readText())
        legacy.writeText("later")
        assertEquals(expected, BehaviorStore(folder.root).read())
        assertEquals(BehaviorConfig(), store.update { BehaviorConfig() })
        assertEquals(BehaviorConfig(), BehaviorStore(folder.root).read())
    }

    @Test fun missingAndBlankLegacyDoNotRequestAcknowledgement() {
        assertEquals(BehaviorConfig(), store.read())
        legacy.writeText("\n \r\n")
        assertEquals(BehaviorConfig(), store.update { it })
        legacy.writeText("late")
        assertEquals(BehaviorConfig(), store.read())
    }

    @Test fun malformedLegacyDoesNotCreateCommittedState() {
        for (bad in listOf("bad name".toByteArray(), byteArrayOf(0x80.toByte()))) {
            legacy.writeBytes(bad)
            assertTrue(runCatching { store.update { it } }.isFailure)
            assertFalse(target.exists())
            assertArrayEquals(bad, legacy.readBytes())
        }
    }

    @Test fun corruptOrUnknownSchemaNeverFallsBackToLegacyOrOverwritesEvidence() {
        legacy.writeText("legacy")
        store.update { it }
        val valid = target.readText()
        val malformed = listOf(
            "", "{", "{}",
            JSONObject(valid).put("schemaVersion", 2).toString(),
            JSONObject(valid).put("migrationPending", "true").toString(),
            JSONObject(valid).put("hiddenRecordPackages", org.json.JSONArray().put(1)).toString(),
        ).map { it.toByteArray() } + listOf(byteArrayOf(0x80.toByte()))
        for (bytes in malformed) {
            target.writeBytes(bytes)
            assertTrue(runCatching { store.read() }.isFailure)
            assertTrue(runCatching { store.update { BehaviorConfig() } }.isFailure)
            assertArrayEquals(bytes, target.readBytes())
        }
    }

    @Test fun revisionsAreOrderIndependentAndIsolatedByConsumer() {
        val base = BehaviorConfig(hiddenRecordPackages = setOf("b", "a"))
        val display = base.copy(hiddenRecordPackages = emptySet())
        val recording = base.copy(recordingExcludedPackages = setOf("x"))
        val prompts = base.copy(suppressedPromptPackages = setOf("x"))
        assertEquals(base.displayRevision, base.copy(hiddenRecordPackages = setOf("a", "b")).displayRevision)
        assertNotEquals(base.displayRevision, display.displayRevision)
        assertEquals(base.behaviorRevision, display.behaviorRevision)
        for (change in listOf(recording, prompts)) {
            assertEquals(base.displayRevision, change.displayRevision)
            assertNotEquals(base.behaviorRevision, change.behaviorRevision)
        }
        assertNotEquals(recording.behaviorRevision, prompts.behaviorRevision)
        val pending = base.copy(migrationPending = true)
        assertEquals(base.displayRevision, pending.displayRevision)
        assertEquals(base.behaviorRevision, pending.behaviorRevision)
    }

    @Test fun concurrentIncrementalEditsPreserveEveryPackage() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val names = (1..16).map { "pkg$it" }
        val shared = store
        try {
            val futures = names.map { name ->
                pool.submit {
                    start.await()
                    shared.update { it.copy(hiddenRecordPackages = it.hiddenRecordPackages + name) }
                }
            }
            start.countDown()
            futures.forEach { it.get(20, TimeUnit.SECONDS) }
            assertEquals(names.toSet(), BehaviorStore(folder.root).read().hiddenRecordPackages)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun invalidEditLeavesPreviouslyCommittedBytesIntact() {
        val committed = store.update { it.copy(suppressedPromptPackages = setOf("keep")) }
        val before = target.readBytes()
        val result = runCatching {
            store.update { it.copy(recordingExcludedPackages = setOf("bad\nname")) }
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(before, target.readBytes())
        assertEquals(committed, store.read())
    }

    @Test fun atomicReplacementFailurePropagatesAndCleansTemporaryFile() {
        val result = runCatching {
            store.update {
                check(target.mkdir())
                target.resolve("obstacle").writeText("keep")
                it.copy(hiddenRecordPackages = setOf("new"))
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("keep", target.resolve("obstacle").readText())
        assertTrue(folder.root.listFiles()!!.none { it.extension == "tmp" })
    }

    @Test fun modeAndSelectionRoundTripAndPartialFieldsAreRejected() {
        val legacy = store.update { it }
        val custom = store.update { it.copy(externalRecordingMode = "custom",
            externalRecordingPackages = setOf("a.b", "c.d")) }
        assertEquals(custom, BehaviorStore(folder.root).read())
        assertNotEquals(custom.behaviorRevision, legacy.behaviorRevision)
        assertNotEquals(custom.behaviorRevision, custom.copy(externalRecordingMode = "full").behaviorRevision)
        assertNotEquals(custom.behaviorRevision, custom.copy(externalRecordingPackages = emptySet()).behaviorRevision)
        assertEquals(custom.displayRevision, legacy.displayRevision)
        val good = target.readText()
        for (key in listOf("externalRecordingPackages", "externalRecordingMode")) {
            target.writeText(JSONObject(good).apply { remove(key) }.toString())
            assertTrue(runCatching { store.read() }.isFailure)
        }
        target.writeText(JSONObject(good).put("externalRecordingMode", "unknown").toString())
        assertTrue(runCatching { store.read() }.isFailure)
    }
}
