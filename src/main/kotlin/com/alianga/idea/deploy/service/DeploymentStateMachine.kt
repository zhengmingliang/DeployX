package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord

/**
 * 1.1.3（docs/1.1.3-预计增强.md 9.1）：部署编排状态机。
 *
 * 部署步骤、顺序规则与终态推导的**唯一事实来源**：
 * - 单路径部署与批量部署对同一计划产生一致状态（消除双实现漂移）
 * - 终态不再由各退出路径手写，而是由步骤结果按统一规则推导
 *   （上传/备份/前置失败 → FAILED；上传已生效但解压/后置失败 → PARTIAL_SUCCESS）
 * - 与历史记录的 `step_results`（key=pre/backup/upload/unzip/post）互转
 *
 * @author 郑明亮
 */

/** 部署步骤（按固定执行顺序） */
enum class DeploymentStep {
    /** 预检（零写操作） */
    PREFLIGHT,
    /** 上传前命令 */
    PRE_COMMAND,
    /** 备份 */
    BACKUP,
    /** 上传（传输） */
    UPLOAD,
    /** 解压 */
    UNZIP,
    /** 上传后命令 */
    POST_COMMAND;

    /** 历史 step_results 的 key（HistoryRecord.stepResults / RollbackCommands 均使用） */
    val historyKey: String
        get() = when (this) {
            PREFLIGHT -> "preflight"
            PRE_COMMAND -> "pre"
            BACKUP -> "backup"
            UPLOAD -> "upload"
            UNZIP -> "unzip"
            POST_COMMAND -> "post"
        }

    companion object {
        /** 从历史 step_results key 还原（旧记录的 preflight 缺省视为已执行） */
        fun fromHistoryKey(key: String): DeploymentStep? =
            entries.firstOrNull { it.historyKey == key }
    }
}

/** 单个步骤的执行结果 */
data class StepResult(
    val step: DeploymentStep,
    val status: Status,
    val exitCode: Int? = null,
    val error: String? = null,
    /** 该步骤耗时（毫秒，含在分组总时长内） */
    val durationMs: Long = 0
) {
    enum class Status { OK, FAIL, SKIPPED }

    companion object {
        fun ok(step: DeploymentStep, durationMs: Long = 0) = StepResult(step, Status.OK, durationMs = durationMs)
        fun fail(step: DeploymentStep, exitCode: Int? = null, error: String? = null, durationMs: Long = 0) =
            StepResult(step, Status.FAIL, exitCode, error, durationMs)
        fun skipped(step: DeploymentStep) = StepResult(step, Status.SKIPPED)
    }
}

/** 部署计划：该目标启用哪些步骤（由映射/请求配置派生） */
data class DeploymentPlan(
    val preCommand: Boolean = false,
    val backup: Boolean = false,
    val upload: Boolean = true,
    val unzip: Boolean = false,
    val postCommand: Boolean = false
) {
    /** 按固定顺序排列的启用步骤 */
    val enabledSteps: List<DeploymentStep> = buildList {
        add(DeploymentStep.PREFLIGHT)
        if (preCommand) add(DeploymentStep.PRE_COMMAND)
        if (backup) add(DeploymentStep.BACKUP)
        if (upload) add(DeploymentStep.UPLOAD)
        if (unzip) add(DeploymentStep.UNZIP)
        if (postCommand) add(DeploymentStep.POST_COMMAND)
    }

    /**
     * 校验已执行步骤是否符合计划顺序（前置于备份/上传，解压/后置只能在上传之后）。
     * 仅取 enabledSteps 内的步骤比对。
     */
    fun validateOrder(executed: List<DeploymentStep>): Boolean {
        val executedEnabled = executed.filter { it in enabledSteps }
        return executedEnabled == enabledSteps.take(executedEnabled.size)
    }
}

/**
 * 状态机规则（纯函数）。
 */
object DeploymentStateMachine {

    /** 固定步骤顺序 */
    val CANONICAL_ORDER: List<DeploymentStep> = DeploymentStep.entries.toList()

    /**
     * 给定计划与当前已完成的步骤，返回下一个应执行的步骤；计划执行完毕返回 null。
     * 调用方在跳步（如备份失败后不再上传）时以 FAIL 结果结束，不由本方法处理。
     */
    fun nextStep(plan: DeploymentPlan, completed: List<DeploymentStep>): DeploymentStep? {
        val done = completed.filter { it in plan.enabledSteps }.toSet()
        return plan.enabledSteps.firstOrNull { it !in done }
    }

    /**
     * 由历史 `step_results` map（key=pre/backup/upload/unzip/post，value=ok/fail/skip）
     * 推导终态：
     * - UNZIP/POST 失败（上传必然已 OK，文件已生效）→ PARTIAL_SUCCESS
     * - 其余存在 FAIL（前置/备份/上传，此时服务器未被新版本覆盖）→ FAILED
     * - 无 FAIL 且上传 OK → SUCCESS
     * - 空结果（什么都没执行）→ FAILED（防御）
     */
    fun deriveFromStepResultsMap(steps: Map<String, String>): HistoryRecord.OperationStatus {
        val results = steps.mapNotNull { (key, value) ->
            val step = DeploymentStep.fromHistoryKey(key) ?: return@mapNotNull null
            val status = when (value.lowercase()) {
                "ok" -> StepResult.Status.OK
                "fail" -> StepResult.Status.FAIL
                "skip" -> StepResult.Status.SKIPPED
                else -> null
            } ?: return@mapNotNull null
            StepResult(step, status)
        }
        return deriveTerminalStatus(results)
    }

    /** 同 [deriveFromStepResultsMap]，输入为类型化步骤结果 */
    fun deriveTerminalStatus(results: List<StepResult>): HistoryRecord.OperationStatus {
        if (results.isEmpty()) return HistoryRecord.OperationStatus.FAILED
        val failed = results.filter { it.status == StepResult.Status.FAIL }
        val uploadOk = results.firstOrNull { it.step == DeploymentStep.UPLOAD }?.status == StepResult.Status.OK
        val failedAfterUpload = failed.any {
            CANONICAL_ORDER.indexOf(it.step) > CANONICAL_ORDER.indexOf(DeploymentStep.UPLOAD)
        }
        return when {
            // 解压/后置失败：文件已上传生效 → 部分成功
            failedAfterUpload -> HistoryRecord.OperationStatus.PARTIAL_SUCCESS
            // 无解压/后置失败且上传成功 → 完整成功
            uploadOk -> HistoryRecord.OperationStatus.SUCCESS
            // 上传未生效（前置/备份/上传失败或中途取消）→ 整体失败
            else -> HistoryRecord.OperationStatus.FAILED
        }
    }

    /** 类型化结果 → 历史 step_results map（key=pre/backup/...，value=ok/fail/skip，沿用历史约定） */
    fun toStepResultsMap(results: List<StepResult>): Map<String, String> =
        results.associate {
            it.step.historyKey to when (it.status) {
                StepResult.Status.OK -> "ok"
                StepResult.Status.FAIL -> "fail"
                StepResult.Status.SKIPPED -> "skip"
            }
        }
}
