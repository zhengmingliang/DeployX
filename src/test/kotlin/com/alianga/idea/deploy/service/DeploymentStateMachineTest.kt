package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 9.1）：部署编排状态机。
 *
 * 验证：步骤顺序、计划推进、终态推导矩阵（单路径与批量共用同一规则），
 * 以及与历史 step_results map 的互转。
 *
 * @author 郑明亮
 */
class DeploymentStateMachineTest {

    private fun steps(vararg pairs: Pair<String, String>): Map<String, String> = pairs.toMap()

    @Test
    fun planStepsFollowCanonicalOrder() {
        val plan = DeploymentPlan(preCommand = true, backup = true, upload = true, unzip = true, postCommand = true)
        assertEquals(
            listOf(DeploymentStep.PREFLIGHT, DeploymentStep.PRE_COMMAND, DeploymentStep.BACKUP,
                DeploymentStep.UPLOAD, DeploymentStep.UNZIP, DeploymentStep.POST_COMMAND),
            plan.enabledSteps
        )

        val minimal = DeploymentPlan()
        assertEquals(listOf(DeploymentStep.PREFLIGHT, DeploymentStep.UPLOAD), minimal.enabledSteps)
    }

    @Test
    fun nextStepAdvancesThroughPlan() {
        val plan = DeploymentPlan(preCommand = true, backup = true, upload = true, unzip = true, postCommand = true)
        assertEquals(DeploymentStep.PREFLIGHT, DeploymentStateMachine.nextStep(plan, emptyList()))
        assertEquals(DeploymentStep.PRE_COMMAND, DeploymentStateMachine.nextStep(plan, listOf(DeploymentStep.PREFLIGHT)))
        assertEquals(DeploymentStep.UPLOAD, DeploymentStateMachine.nextStep(plan, listOf(DeploymentStep.PREFLIGHT, DeploymentStep.PRE_COMMAND, DeploymentStep.BACKUP)))
        assertNull(DeploymentStateMachine.nextStep(plan, listOf(DeploymentStep.PREFLIGHT, DeploymentStep.PRE_COMMAND, DeploymentStep.BACKUP, DeploymentStep.UPLOAD, DeploymentStep.UNZIP, DeploymentStep.POST_COMMAND)))
        // 计划未启用的步骤不影响推进
        val simple = DeploymentPlan(upload = true)
        assertEquals(DeploymentStep.UPLOAD, DeploymentStateMachine.nextStep(simple, listOf(DeploymentStep.PREFLIGHT, DeploymentStep.PRE_COMMAND)))
    }

    @Test
    fun orderValidationDetectsSkippedSteps() {
        val plan = DeploymentPlan(preCommand = true, backup = true, upload = true, unzip = true, postCommand = true)
        assertTrue(plan.validateOrder(listOf(DeploymentStep.PREFLIGHT, DeploymentStep.PRE_COMMAND, DeploymentStep.BACKUP)))
        // 跳过备份直接上传 → 顺序非法
        assertFalse(plan.validateOrder(listOf(DeploymentStep.PREFLIGHT, DeploymentStep.UPLOAD)))
    }

    @Test
    fun terminalStatusDerivationMatrix() {
        val sm = DeploymentStateMachine
        // 全部成功 → SUCCESS
        assertEquals(
            HistoryRecord.OperationStatus.SUCCESS,
            sm.deriveFromStepResultsMap(steps("pre" to "ok", "backup" to "ok", "upload" to "ok", "post" to "ok"))
        )
        // 备份失败（服务器未被覆盖）→ FAILED
        assertEquals(
            HistoryRecord.OperationStatus.FAILED,
            sm.deriveFromStepResultsMap(steps("pre" to "ok", "backup" to "fail"))
        )
        // 上传失败 → FAILED
        assertEquals(
            HistoryRecord.OperationStatus.FAILED,
            sm.deriveFromStepResultsMap(steps("pre" to "ok", "backup" to "ok", "upload" to "fail"))
        )
        // 上传成功但解压失败 → PARTIAL_SUCCESS（单路径与批量一致）
        assertEquals(
            HistoryRecord.OperationStatus.PARTIAL_SUCCESS,
            sm.deriveFromStepResultsMap(steps("pre" to "ok", "backup" to "ok", "upload" to "ok", "unzip" to "fail"))
        )
        // 上传成功但后置命令失败 → PARTIAL_SUCCESS
        assertEquals(
            HistoryRecord.OperationStatus.PARTIAL_SUCCESS,
            sm.deriveFromStepResultsMap(steps("pre" to "ok", "backup" to "ok", "upload" to "ok", "unzip" to "skip", "post" to "fail"))
        )
        // 空结果 → FAILED（防御）
        assertEquals(HistoryRecord.OperationStatus.FAILED, sm.deriveFromStepResultsMap(emptyMap()))
        // 仅解压/后置存在而上传缺失（中途取消）→ FAILED
        assertEquals(
            HistoryRecord.OperationStatus.FAILED,
            sm.deriveFromStepResultsMap(steps("pre" to "ok"))
        )
    }

    @Test
    fun typedResultsAndMapAgree() {
        val typed = listOf(
            StepResult.ok(DeploymentStep.PREFLIGHT),
            StepResult.fail(DeploymentStep.BACKUP, exitCode = 2, error = "disk full"),
            StepResult.skipped(DeploymentStep.POST_COMMAND)
        )
        val map = DeploymentStateMachine.toStepResultsMap(typed)
        assertEquals("ok", map["preflight"])
        assertEquals("fail", map["backup"])
        assertEquals("skip", map["post"])
        assertEquals(
            DeploymentStateMachine.deriveTerminalStatus(typed),
            DeploymentStateMachine.deriveFromStepResultsMap(map)
        )
    }

    @Test
    fun historyKeyRoundTrips() {
        DeploymentStep.entries.forEach { step ->
            assertEquals(step, DeploymentStep.fromHistoryKey(step.historyKey))
        }
        assertNull(DeploymentStep.fromHistoryKey("unknown"))
    }
}
