package me.gm.cleaner.runtime.server.process

import me.gm.cleaner.runtime.server.process.PackageInfoMapper.Mapping
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageInfoMapperTest {
    @Test
    fun 普通应用只按UID建表无需查询组件() {
        for (uid in listOf(10000, 10123, 1010000)) {
            for (redirected in listOf(true, false)) {
                assertEquals(Mapping.UID, PackageInfoMapper.mappingFor(uid, null, redirected))
                assertEquals(Mapping.UID, PackageInfoMapper.mappingFor(uid, "", redirected))
            }
        }
    }

    @Test
    fun 共享UID按当前配置决定是否需要进程名() {
        for (uid in listOf(10123, 1010123)) {
            for (redirected in listOf(false, true, false)) {
                val expected = if (redirected) Mapping.SHARED_PROCESS else Mapping.SKIP
                assertEquals(expected, PackageInfoMapper.mappingFor(uid, "shared", redirected))
            }
        }
    }

    @Test
    fun 系统应用即使没有配置也必须保留进程名反查() {
        for (uid in listOf(1000, 9999, 1001000, 1009999)) {
            for (redirected in listOf(true, false)) {
                for (shared in listOf(null, "shared")) {
                    assertEquals(
                        Mapping.SYSTEM_PROCESS,
                        PackageInfoMapper.mappingFor(uid, shared, redirected)
                    )
                }
            }
        }
    }

    @Test
    fun 未解析UID不能按系统进程名称反查() {
        for (uid in listOf(-1, Int.MIN_VALUE)) {
            assertEquals(Mapping.SKIP, PackageInfoMapper.mappingFor(uid, null, true))
            assertEquals(null, PackageInfoMapper.getPackageName(uid, "com.android.nfc"))
            assertEquals(null, PackageInfoMapper.getSrPackageName(uid, "com.android.nfc"))
        }
        assertEquals(Mapping.SYSTEM_PROCESS, PackageInfoMapper.mappingFor(99901027, null, false))
    }
}
