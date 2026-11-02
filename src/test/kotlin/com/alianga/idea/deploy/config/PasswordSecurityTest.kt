package com.alianga.idea.deploy.config

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class PasswordSecurityTest {

    @Test
    fun savePasswordDoesNotCreateInsecurePasswordsDatFile() {
        val configManager = ConfigManager()
        val testServerId = "test-security-srv-" + System.currentTimeMillis()
        val testPassword = "secret-pass-123"

        configManager.savePassword(testServerId, testPassword)

        // 内存缓存应该能立即查到密码
        assertEquals(testPassword, configManager.loadPassword(testServerId))

        // 验证不再向磁盘写入 .passwords.dat 弱加密文件
        val passwordsDat = File(System.getProperty("user.home"), ".deploy-x/.passwords.dat")
        assertFalse(passwordsDat.exists(), ".passwords.dat should never be created upon saving password")

        // 清理
        configManager.removePassword(testServerId)
        assertNull(configManager.loadPassword(testServerId))
    }
}
