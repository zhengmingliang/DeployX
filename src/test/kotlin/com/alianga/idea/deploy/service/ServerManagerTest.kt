package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.config.ConfigManager
import com.alianga.idea.deploy.model.ServerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ServerManagerTest {

    @TempDir
    lateinit var configDir: File

    @Test
    fun failedAddRollsBackMemoryAndDoesNotCreateConfig() {
        val manager = ServerManager(ConfigManager(configDir))
        val server = ServerConfig(
            id = "srv-add",
            name = "Add",
            host = "10.0.0.12",
            user = "deploy",
            password = "secret"
        )

        assertFalse(manager.addServer(server))
        assertNull(manager.getServer(server.id))
        assertFalse(File(configDir, "servers.json").exists())
    }

    @Test
    fun failedUpdateRestoresPreviousServerAndDoesNotNotify() {
        val manager = ServerManager(ConfigManager(configDir))
        val original = ServerConfig(id = "srv-update", name = "Original", host = "10.0.0.13", user = "deploy")
        assertTrue(manager.addServer(original))
        val serversFile = File(configDir, "servers.json")
        val originalContent = serversFile.readText()
        var changeNotifications = 0
        manager.addChangeListener { changeNotifications++ }

        val rejected = original.copy(name = "Rejected", password = "secret")
        assertFalse(manager.updateServer(original.id, rejected))
        assertEquals(original, manager.getServer(original.id))
        assertEquals(originalContent, serversFile.readText())
        assertEquals(0, changeNotifications)

        val renamed = original.copy(name = "Renamed")
        assertTrue(manager.updateServer(original.id, renamed))
        assertEquals(renamed, manager.getServer(original.id))
        assertEquals(1, changeNotifications)
    }
}
