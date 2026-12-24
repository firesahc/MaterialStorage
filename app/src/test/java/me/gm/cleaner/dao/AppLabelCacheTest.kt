package me.gm.cleaner.dao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

class AppLabelCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private var language = "zh-CN"
    private var available = true
    private val files = mutableMapOf<String, String>()
    private val warnings = mutableListOf<String>()
    private var reads = 0
    private var writes = 0
    private var readError: Exception? = null
    private var writeError: Exception? = null

    private fun newCache() = LabelCache(
        language = { language },
        available = { available },
        read = { tag ->
            reads++
            readError?.let { throw it }
            files[tag]
        },
        write = { tag, json ->
            writes++
            writeError?.let { throw it }
            files[tag] = json
        },
        warn = { stage, reason -> warnings.add("$stage/$reason") }
    )

    @Test
    fun failedKeysetReadKeepsRealNamesWithoutPerPackageRetries() {
        readError = AEADBadTagException()
        val cache = newCache()
        cache.access {
            repeat(1000) { i -> getOrLoad("pkg$i", 1) { "应用$i" } }
        }
        repeat(1000) { i ->
            assertEquals("应用$i", cache.access { getOrLoad("pkg$i", 1) { error("重复查询") } })
        }
        language = "en-US"
        assertNull(cache.access { lookup("pkg0") })
        assertEquals("App", cache.access { getOrLoad("pkg0", 1) { "App" } })
        assertEquals(1, reads)
        assertEquals(0, writes)
        assertEquals(listOf("READ/MEMORY_ONLY/AEADBadTagException"), warnings)
    }

    @Test
    fun writeFailureKeepsUpdatedNameAndLeavesExistingDataAlone() {
        for (failure in listOf(AEADBadTagException(), IOException())) {
            val old = """{"pkg":[1,"旧名称"]}"""
            files[language] = old
            writeError = failure
            val cache = newCache()
            cache.access { getOrLoad("pkg", 2) { "新名称" } }
            cache.access { getOrLoad("other", 1) { "其他" } }
            assertEquals("新名称", cache.access { lookup("pkg", 2) })
            assertEquals(old, files[language])
        }
        assertEquals(2, writes)
        assertEquals(2, warnings.size)
    }

    @Test
    fun missingKeyDisablesStorageOnlyForCurrentSession() {
        available = false
        val cache = newCache()
        cache.access { getOrLoad("pkg", 1) { "应用" } }
        assertEquals(0, reads)
        assertEquals(0, writes)
        available = true
        newCache().access { getOrLoad("pkg", 1) { "应用" } }
        assertEquals(1, reads)
        assertEquals(1, writes)
    }

    @Test
    fun unreadableCacheIsNotOverwritten() {
        readError = IOException()
        newCache().access { getOrLoad("pkg", 1) { "应用" } }
        assertEquals(0, writes)
    }

    @Test
    fun legacyEntriesStayValidAndMalformedItemsAreRebuiltIndividually() {
        files[language] = """{"a":[1700000000000,"甲"],"b":["无效","乙"],"c":[1,null]}"""
        val cache = newCache()
        cache.access {
            assertEquals("甲", getOrLoad("a", 1700000000000) { error("旧缓存有效") })
            assertNull(lookup("b"))
            assertNull(lookup("c"))
            getOrLoad("b", 2) { "乙" }
            getOrLoad("c", 1) { "丙" }
        }
        newCache().access {
            assertEquals("甲", lookup("a"))
            assertEquals("乙", lookup("b"))
            assertEquals("丙", lookup("c"))
            assertNull(lookup("c", 2))
        }
        assertEquals(1, writes)
    }

    @Test
    fun brokenJsonCanBeRebuiltAndPartialUpdatesPreserveUnseenEntries() {
        files[language] = "{"
        val cache = newCache()
        cache.access {
            getOrLoad("a", 1) { "甲" }
            getOrLoad("b", 1) { "乙" }
        }
        cache.access { getOrLoad("a", 2) { "甲2" } }
        assertEquals("乙", newCache().access { lookup("b") })
        cache.access { retain(setOf("a")) }
        assertNull(newCache().access { lookup("b") })
        assertEquals(listOf("REBUILD/INVALID_JSON"), warnings)
    }

    @Test
    fun languageChangeDuringRefreshDiscardsMixedBatch() {
        val cache = newCache()
        cache.access {
            getOrLoad("a", 1) { "甲" }
            language = "en-US"
            getOrLoad("b", 1) { "B" }
        }
        assertTrue(files.isEmpty())
        assertNull(cache.access { lookup("a") })
        cache.access { getOrLoad("a", 1) { "A" } }
        language = "zh-CN"
        assertNull(cache.access { lookup("a") })
        assertEquals(setOf("en-US"), files.keys)
    }

    @Test
    fun cancellationAndResolverErrorsPropagate() {
        readError = CancellationException()
        val cache = newCache()
        assertThrows(CancellationException::class.java) { cache.access { lookup("a") } }
        readError = null
        assertThrows(IllegalStateException::class.java) {
            cache.access { getOrLoad("a", 1) { error("解析异常") } }
        }
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun concurrentRefreshAndLookupShareOneFailureAndOneInMemoryResult() {
        val cache = newCache()
        writeError = IOException()
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val tasks = (1..20).map { i ->
                pool.submit {
                    start.await()
                    cache.access {
                        getOrLoad("a", 1) { "甲" }
                        getOrLoad("pkg$i", 1) { "应用$i" }
                    }
                    assertEquals("甲", cache.access { lookup("a") })
                }
            }
            start.countDown()
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, reads)
            assertEquals(1, writes)
            for (i in 1..20) assertEquals("应用$i", cache.access { lookup("pkg$i") })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun interruptedReplacementPreservesOldFileAndNextAttemptSucceeds() {
        val target = folder.root.resolve("label/zh-CN")
        replaceLabelFile(target) { it.writeText("旧内容") }
        assertThrows(IOException::class.java) {
            replaceLabelFile(target) {
                assertEquals(target.name, it.name)
                it.writeText("不完整")
                throw IOException()
            }
        }
        assertEquals("旧内容", target.readText())
        assertFalse(target.resolveSibling(".staging/zh-CN").exists())
        replaceLabelFile(target) { it.writeText("新内容") }
        assertEquals("新内容", target.readText())
    }
}
