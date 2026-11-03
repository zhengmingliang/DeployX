package com.alianga.idea.deploy.config

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class PasswordSecurityTest {

    @TempDir
    lateinit var configDir: File

    @Test
    fun savePasswordDoesNotCreateInsecurePasswordsDatFile() {
        val configManager = ConfigManager(configDir)
        val testServerId = "test-security-srv"
        val testPassword = "secret-pass-123"

        configManager.savePassword(testServerId, testPassword)

        assertEquals(testPassword, configManager.loadPassword(testServerId))
        assertFalse(
            File(configDir, ".passwords.dat").exists(),
            ".passwords.dat should never be created upon saving password"
        )

        configManager.removePassword(testServerId)
        assertNull(configManager.loadPassword(testServerId))
    }

    @Test
    fun unavailablePasswordSafeKeepsLegacyBackupAndLoadsPasswordIntoMemory() {
        val passwordsDat = File(configDir, ".passwords.dat")
        passwordsDat.writeText(encryptLegacyBackup(mapOf("164" to "secret-pass-123")))

        val configManager = ConfigManager(configDir)

        assertTrue(passwordsDat.exists(), "The only remaining password copy must not be deleted")
        assertEquals("secret-pass-123", configManager.loadPassword("164"))
    }

    @Test
    fun unreadableLegacyBackupIsNotDeleted() {
        val passwordsDat = File(configDir, ".passwords.dat")
        passwordsDat.writeText("not-a-valid-encrypted-backup")

        ConfigManager(configDir)

        assertTrue(passwordsDat.exists(), "An unreadable backup must be preserved for recovery")
    }

    /** 按旧版格式构造迁移输入，验证真实加密备份可以被读取。 */
    private fun encryptLegacyBackup(passwords: Map<String, String>): String {
        val userKey = (System.getProperty("user.home") + System.getProperty("user.name")).toByteArray()
        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest(userKey + "DeployX-Plugin-Secret-Key-2024".toByteArray())
        val cipher = Cipher.getInstance("AES")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(Gson().toJson(passwords).toByteArray()))
    }
}
