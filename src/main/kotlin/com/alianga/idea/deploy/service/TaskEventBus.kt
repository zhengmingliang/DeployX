package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord

/**
 * 1.1.3（docs/1.1.3-预计增强.md 4.1）：任务事件模型。
 *
 * 「总任务 — 服务器 — 阶段」三级进度视图的数据源：
 * 每个目标服务器在每一步（预检/前置/备份/上传/解压/后置）发布事件，
 * UI 订阅后按服务器渲染阶段状态；失败/取消保持实际进度（不显示 100%）。
 *
 * @author 郑明亮
 */
data class TaskEvent(
    val taskId: String,
    val serverId: String,
    /** 所属阶段（复用部署状态机步骤枚举） */
    val stage: DeploymentStep,
    val status: StageStatus,
    /** 上传类阶段的字节进度 */
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    /** 失败时的错误码（TransferErrorKind 名称） */
    val errorCode: String? = null,
    /** 该阶段耗时（终态事件携带） */
    val durationMs: Long = 0,
    val timestamp: Long = System.currentTimeMillis()
) {
    enum class StageStatus {
        /** 执行中 */
        RUNNING,
        /** 成功完成 */
        OK,
        /** 失败（终态） */
        FAIL,
        /** 未启用/跳过 */
        SKIPPED,
        /** 已取消（终态） */
        CANCELLED;

        val isTerminal: Boolean get() = this != RUNNING
    }

    companion object {
        /** 历史终态 → 阶段终态（供部署收尾时统一发布） */
        fun fromHistoryStatus(status: HistoryRecord.OperationStatus): StageStatus = when (status) {
            HistoryRecord.OperationStatus.SUCCESS -> StageStatus.OK
            HistoryRecord.OperationStatus.PARTIAL_SUCCESS -> StageStatus.FAIL
            HistoryRecord.OperationStatus.FAILED -> StageStatus.FAIL
            HistoryRecord.OperationStatus.CANCELLED -> StageStatus.CANCELLED
        }
    }
}

/**
 * 任务事件总线：多目标状态互不覆盖的注册表 + 订阅者分发。
 */
object TaskEventBus {

    private val lock = Any()
    /** taskId -> (serverId -> (stage -> 最新事件)) */
    private val states = LinkedHashMap<String, MutableMap<String, MutableMap<DeploymentStep, TaskEvent>>>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(TaskEvent) -> Unit>()

    /** 订阅事件；返回取消订阅函数 */
    fun subscribe(listener: (TaskEvent) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    /** 发布事件并更新注册表 */
    fun publish(event: TaskEvent) {
        synchronized(lock) {
            states.getOrPut(event.taskId) { LinkedHashMap() }
                .getOrPut(event.serverId) { LinkedHashMap() }[event.stage] = event
        }
        listeners.forEach { listener ->
            runCatching { listener(event) }.onFailure {
                com.intellij.openapi.diagnostic.Logger.getInstance(TaskEventBus::class.java)
                    .warn("TaskEvent listener failed", it)
            }
        }
    }

    /** 当前全部状态快照（taskId -> serverId -> stage -> event） */
    fun snapshot(): Map<String, Map<String, Map<DeploymentStep, TaskEvent>>> = synchronized(lock) {
        states.mapValues { (_, servers) ->
            servers.mapValues { (_, stages) -> stages.toMap() }
        }
    }

    /** 任务结束清理（防止长会话内存增长） */
    fun clearTask(taskId: String) {
        synchronized(lock) { states.remove(taskId) }
    }

    fun clearAll() {
        synchronized(lock) { states.clear() }
    }

    /**
     * 总进度聚合规则（纯函数，可测）：
     * - 分母 = 各服务器被标记过（RUNNING/终态/SKIPPED 除外）的阶段数之和
     * - 分子 = 终态为 OK 的阶段数；FAIL/CANCELLED 不计入分子（失败/取消不显示 100%）
     * - 无数据 → 0
     */
    fun aggregateProgress(events: Collection<TaskEvent>): Int {
        val byStage = events.groupBy { it.stage }
        val counted = byStage.filterValues { group -> group.any { it.status != TaskEvent.StageStatus.SKIPPED } }
        val total = counted.size
        if (total == 0) return 0
        val done = counted.count { (_, group) -> group.any { it.status == TaskEvent.StageStatus.OK } }
        return (done * 100) / total
    }
}
