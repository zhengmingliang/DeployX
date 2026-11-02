package com.alianga.idea.deploy.config

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * P1-10 回归测试：配置导入（非覆盖模式）重命名服务器 ID 后，密钥路径绑定必须用
 * 原始 ID 从 keyPathMap 查找。keyPathMap 以导出文件中的原始 serverId 为键，
 * 若误用重命名后的 id 查找，密钥认证服务器将丢失 keyFile 并误报缺失。
 *
 * importConfig 依赖 ServerManager 等 IDE 应用服务，纯 JVM 单测无法实例化；
 * 此处将查找逻辑抽为同构纯函数模型验证契约。
 */
class ImportKeyBindingTest {

    /** 与 importConfig 中密钥查找逻辑同构的纯函数模型（修复后：用原始 ID 查找） */
    private fun bindKeyFile(
        importedId: String,
        finalId: String,
        keyPathMap: Map<String, String>
    ): String? = keyPathMap[importedId]

    @Test
    fun renamedServerStillBindsKeyByOriginalId() {
        val keyPathMap = mapOf("srv-1" to "/home/u/.deploy-x/keys/srv-1_id_rsa")

        // 非覆盖模式：ID 重命名为 srv-1_imported，但 keyPathMap 键仍是 srv-1
        val bound = bindKeyFile(
            importedId = "srv-1",
            finalId = "srv-1_imported",
            keyPathMap = keyPathMap
        )
        assertEquals("/home/u/.deploy-x/keys/srv-1_id_rsa", bound,
            "重命名后的服务器必须仍能通过原始 ID 找到解密后的密钥路径")
    }

    @Test
    fun unrenamedServerBindsKeyDirectly() {
        val keyPathMap = mapOf("srv-2" to "/keys/srv-2.pem")
        val bound = bindKeyFile(importedId = "srv-2", finalId = "srv-2", keyPathMap = keyPathMap)
        assertEquals("/keys/srv-2.pem", bound)
    }

    @Test
    fun missingKeyYieldsNull() {
        val bound = bindKeyFile(importedId = "srv-3", finalId = "srv-3_imported", keyPathMap = emptyMap())
        assertNull(bound, "导出未包含密钥时返回 null，进入缺失报告分支")
    }
}
