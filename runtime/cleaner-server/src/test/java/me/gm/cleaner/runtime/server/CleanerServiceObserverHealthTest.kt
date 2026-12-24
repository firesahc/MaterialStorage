package me.gm.cleaner.runtime.server

import org.junit.Assert.assertEquals
import org.junit.Test

class CleanerServiceObserverHealthTest {
    @Test
    fun `已确认恢复的优先级高于存储不可用和等待首次启动`() {
        val health = CleanerService.ObserverHealth()
        assertEquals(0, health.exception())
        health.waitingForStart = true
        assertEquals(3, health.exception())
        health.storageUnavailable = true
        assertEquals(6, health.exception())
        health.recoveryRequired = true
        assertEquals(2, health.exception())
        health.waitingForStart = false
        assertEquals(2, health.exception())
        health.storageUnavailable = false
        assertEquals(2, health.exception())
        health.recoveryRequired = false
        assertEquals(0, health.exception())
    }
}
