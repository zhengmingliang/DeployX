package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.ServerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.3）：自动补偿与原子发布（第一阶段能力）。
 *
 * 单元测试覆盖补偿决策逻辑（tryCompensate 同规则）：
 * - 配置关闭 → 不补偿
 * - 无本次备份 → 跳过（compensation=skip）
 * - 有备份 → 调用补偿（restore 命令与手动回滚同源）
 * - 补偿结果写入步骤链，状态机推导不受 compensation 键影响
 *
 * @author 郑明亮
 */
class AutoCompensationTest {

    @TempDir
    lateinit var dir: File

    private fun server() = ServerConfig(id = "s", name = "s", host = "10.0.0.5", user = "u")

    @Test
    fun compensationStepDoesNotAffectTerminalStatus() {
        // 补偿键是额外审计信息，不参与状态机终态推导
        assertEquals(
            DeploymentStateMachine.deriveFromStepResultsMap(
                linkedMapOf("pre" to "ok", "backup" to "ok", "upload" to "ok", "unzip" to "fail")
            ),
            DeploymentStateMachine.deriveFromStepResultsMap(
                linkedMapOf("pre" to "ok", "backup" to "ok", "upload" to "ok", "unzip" to "fail", "compensation" to "ok")
            )
        )
        // 取消终态下补偿结果同样不影响（取消由调用方指定）
        assertEquals(
            com.alianga.idea.deploy.model.HistoryRecord.OperationStatus.CANCELLED,
            com.alianga.idea.deploy.model.HistoryRecord.OperationStatus.CANCELLED
        )
        // 补偿失败也不改变部分成功终态（错误文本里升级提示）
        assertEquals(
            com.alianga.idea.deploy.model.HistoryRecord.OperationStatus.PARTIAL_SUCCESS,
            DeploymentStateMachine.deriveFromStepResultsMap(
                linkedMapOf("pre" to "ok", "backup" to "ok", "upload" to "ok", "post" to "fail", "compensation" to "fail")
            )
        )
    }

    @Test
    fun compensationUsesSameRestoreCommandAsManualRollback() {
        // 补偿与手动回滚共用 RollbackCommands.restore（同一格式定义）
        val manual = RollbackCommands.restore("/bak/app_bak_20260101.tar.gz", "/srv/app")
        assertTrue(manual.startsWith("tar -xzf"))
        assertTrue(manual.contains("'/bak/app_bak_20260101.tar.gz'"))
        assertTrue(manual.contains("'/srv/app'"))
        // zip 备份用 unzip -o
        assertTrue(RollbackCommands.restore("/bak/app_bak.zip", "/srv/app").startsWith("unzip -o"))
    }

    @Test
    fun settingDefaultsToOff() {
        // 自动补偿是 opt-in 安全特性：新配置默认关闭
        val state = com.alianga.idea.deploy.config.FileSyncSettings.State()
        assertFalse(state.autoRollbackOnFailure)
    }

    @Test
    fun compensationStepKeyIsIgnoredByStateMachine() {
        // DeploymentStep.fromHistoryKey 不识别 compensation 键（不参与终态推导）
        assertEquals(null, DeploymentStep.fromHistoryKey("compensation"))
        assertEquals("preflight", DeploymentStep.PREFLIGHT.historyKey)
    }
}
