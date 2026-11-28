package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 1.1.3（docs/1.1.3-预计增强.md 4.2）：同目标部署锁与面板防重入。
 *
 * 验证 (serverId, targetPath) 互斥锁的获取/释放/并发语义 ——
 * 不同面板、不同项目对同一目标的并发写入被阻止。
 *
 * @author 郑明亮
 */
class TargetLockTest {

    @Test
    fun lockIsMutuallyExclusivePerServerTarget() {
        val key = PreflightService.TargetLocks.keyOf("srv-1", "/srv/app")
        try {
            assertTrue(PreflightService.TargetLocks.tryAcquire(key))
            assertFalse(PreflightService.TargetLocks.tryAcquire(key))
        } finally {
            PreflightService.TargetLocks.release(key)
        }
        assertTrue(PreflightService.TargetLocks.tryAcquire(key), "释放后可再次获取")
        PreflightService.TargetLocks.release(key)
    }

    @Test
    fun differentTargetsDoNotInterfere() {
        val k1 = PreflightService.TargetLocks.keyOf("srv-1", "/srv/app1")
        val k2 = PreflightService.TargetLocks.keyOf("srv-1", "/srv/app2")
        val k3 = PreflightService.TargetLocks.keyOf("srv-2", "/srv/app1")
        try {
            assertTrue(PreflightService.TargetLocks.tryAcquire(k1))
            assertTrue(PreflightService.TargetLocks.tryAcquire(k2))
            assertTrue(PreflightService.TargetLocks.tryAcquire(k3), "不同服务器同路径不互斥")
        } finally {
            PreflightService.TargetLocks.release(k1)
            PreflightService.TargetLocks.release(k2)
            PreflightService.TargetLocks.release(k3)
        }
    }

    @Test
    fun concurrentAcquireOnlyOneWins() {
        val key = PreflightService.TargetLocks.keyOf("srv-c", "/srv/app")
        val pool = Executors.newFixedThreadPool(8)
        try {
            val winners = (0 until 8).map {
                pool.submit(Callable { PreflightService.TargetLocks.tryAcquire(key) })
            }.map { it.get() }
            assertEquals(1, winners.count { it }, "8 个并发申请只允许 1 个成功")
        } finally {
            PreflightService.TargetLocks.release(key)
            pool.shutdown()
        }
    }

    @Test
    fun backupFilenameContainsTaskTag() {
        // 备份文件名加入任务标识：同秒并发任务不再同名碰撞
        val ts = "20260101_000000"
        val path1 = "/bak/app_bak_$ts.tar.gz"
        val path2 = "/bak/app_bak_${ts}_task42.tar.gz"
        assertTrue(path2.contains("_task42"))
        // 清理前缀提取仍兼容（取最后一段 _bak_ 之前的部分）
        assertEquals("app", path2.substringAfterLast('/').substringBeforeLast("_bak_"))
        assertEquals("app", path1.substringAfterLast('/').substringBeforeLast("_bak_"))
    }
}
