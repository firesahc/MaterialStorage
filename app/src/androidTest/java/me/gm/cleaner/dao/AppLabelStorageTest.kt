package me.gm.cleaner.dao

import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppLabelStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testId = "label-test-${UUID.randomUUID()}"
    private val directory = context.cacheDir.resolve(testId)
    private val target = directory.resolve("label/zh-CN")
    private val keysetName = "$testId-keyset"
    private val masterKey = MasterKey.Builder(context, testId)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    @After
    fun tearDown() {
        directory.deleteRecursively()
        context.deleteSharedPreferences(keysetName)
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry(testId)
        }
    }

    private fun encrypted(file: File) =
        EncryptedFile(context, file, masterKey, keysetPrefName = keysetName)

    private fun write(file: File, value: String) =
        encrypted(file).openFileOutput().use { it.write(value.toByteArray()) }

    private fun readTarget() =
        encrypted(target).openFileInput().use { it.readBytes().decodeToString() }

    @Test
    fun firstWrite_preservesFileNameForAuthenticatedDecryption() {
        assertFalse(target.parentFile!!.exists())
        replaceLabelFile(target) { staged ->
            assertNotEquals(target.canonicalFile, staged.canonicalFile)
            assertEquals(target.name, staged.name)
            write(staged, "首次写入")
            assertFalse(target.exists())
        }
        assertEquals("首次写入", readTarget())
    }

    @Test
    fun replacement_keepsLegacyFileReadableUntilCommit() {
        assertTrue(target.parentFile!!.mkdirs())
        write(target, "旧标签")
        replaceLabelFile(target) { staged ->
            write(staged, "新标签")
            assertEquals("旧标签", readTarget())
        }
        assertEquals("新标签", readTarget())
    }

    @Test
    fun failedWrite_preservesLegacyCiphertextAndRemovesStagedFile() {
        assertTrue(target.parentFile!!.mkdirs())
        write(target, "旧标签")
        val original = target.readBytes()
        lateinit var staged: File
        try {
            replaceLabelFile(target) {
                staged = it
                encrypted(it).openFileOutput().use { output ->
                    output.write(42)
                    throw IOException("模拟写入中断")
                }
            }
            fail("写入失败应传递给缓存层")
        } catch (e: IOException) {
            assertEquals("模拟写入中断", e.message)
        }
        assertFalse(staged.exists())
        assertArrayEquals(original, target.readBytes())
        assertEquals("旧标签", readTarget())
    }
}
