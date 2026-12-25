package me.gm.cleaner.runtime.mediaprovider.hook.policy

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotAcceptanceTest {

    @Test
    fun `重定向编译结果按包和用户隔离且不跨快照复用`() {
        val first = HookPolicyCache.compileRedirectRules(JSONObject("""
            {"storageRedirectRules":{
                "a":{"0":[{"source":"/old","target":"/x"}],
                     "10":[{"source":"/work","target":"/x"}]},
                "b":{"0":[{"source":"/other","target":"/x"}]}
            }}
        """))
        val second = HookPolicyCache.compileRedirectRules(JSONObject("""
            {"storageRedirectRules":{"a":{"0":[{"source":"/new","target":"/x"}]}}}
        """))
        assertEquals("/new/f", second.getValue("a").getValue(0).resolveMountedPath("/x/f"))
        assertFalse(second.getValue("a").containsKey(10))
        assertFalse(second.containsKey("b"))
        assertThrows(JSONException::class.java) {
            HookPolicyCache.compileRedirectRules(JSONObject("""
                {"storageRedirectRules":{"a":{"0":[{"source":"/bad","target":"/x"},42]}}}
            """))
        }
        assertEquals("/old/f", first.getValue("a").getValue(0).resolveMountedPath("/x/f"))
        assertEquals("/work/f", first.getValue("a").getValue(10).resolveMountedPath("/x/f"))
        assertEquals("/other/f", first.getValue("b").getValue(0).resolveMountedPath("/x/f"))
        assertEquals("/new/f", second.getValue("a").getValue(0).resolveMountedPath("/x/f"))
    }

    @Test
    fun `首次加载接受快照`() {
        assertTrue(shouldAcceptSnapshot("epoch1", 1L, "", 0L))
        assertTrue(shouldAcceptSnapshot("", 1L, "", 0L))
        assertTrue(shouldAcceptSnapshot("epoch1", 0L, "", 0L))
    }

    @Test
    fun `epoch变化接受快照`() {
        assertTrue(shouldAcceptSnapshot("epochB", 1L, "epochA", 5L))
    }

    @Test
    fun `新epoch非空且当前为空时接受快照`() {
        assertTrue(shouldAcceptSnapshot("epoch1", 1L, "", 5L))
    }

    @Test
    fun `同epoch要求代数严格递增`() {
        assertTrue(shouldAcceptSnapshot("epoch1", 6L, "epoch1", 5L))
    }

    @Test
    fun `同epoch同代数拒绝快照`() {
        assertFalse(shouldAcceptSnapshot("epoch1", 5L, "epoch1", 5L))
    }

    @Test
    fun `同epoch旧代数拒绝快照`() {
        assertFalse(shouldAcceptSnapshot("epoch1", 4L, "epoch1", 5L))
    }

    @Test
    fun `新epoch为空时按代数比较`() {
        assertTrue(shouldAcceptSnapshot("", 6L, "epoch1", 5L))
        assertFalse(shouldAcceptSnapshot("", 5L, "epoch1", 5L))
        assertFalse(shouldAcceptSnapshot("", 4L, "epoch1", 5L))
    }
}
