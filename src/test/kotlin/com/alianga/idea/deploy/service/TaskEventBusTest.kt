package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections

/**
 * 1.1.3（docs/1.1.3-预计增强.md 4.1）：任务事件总线与聚合规则。
 *
 * 验收：多目标状态互不覆盖；总进度有明确聚合规则；取消/失败不显示 100%。
 *
 * @author 郑明亮
 */
class TaskEventBusTest {

    private fun event(server: String, stage: DeploymentStep, status: TaskEvent.StageStatus, bytes: Long = 0) =
        TaskEvent("t1", server, stage, status, bytesDone = bytes)

    @Test
    fun perServerStageStatesDoNotOverwriteEachOther() {
        TaskEventBus.clearAll()
        TaskEventBus.publish(event("srvA", DeploymentStep.UPLOAD, TaskEvent.StageStatus.RUNNING, bytes = 100))
        TaskEventBus.publish(event("srvB", DeploymentStep.PRE_COMMAND, TaskEvent.StageStatus.OK))
        TaskEventBus.publish(event("srvA", DeploymentStep.UPLOAD, TaskEvent.StageStatus.OK))

        val snapshot = TaskEventBus.snapshot()
        val task = snapshot["t1"]!!
        assertEquals(TaskEvent.StageStatus.OK, task["srvA"]!![DeploymentStep.UPLOAD]!!.status)
        assertEquals(TaskEvent.StageStatus.OK, task["srvB"]!![DeploymentStep.PRE_COMMAND]!!.status)
        // 互不覆盖：srvB 没有 UPLOAD 状态
        assertTrue(task["srvB"]!![DeploymentStep.UPLOAD] == null)
        TaskEventBus.clearAll()
    }

    @Test
    fun subscribeReceivesEventsAndUnsubscribeStops() {
        TaskEventBus.clearAll()
        val received = Collections.synchronizedList(mutableListOf<TaskEvent>())
        val unsub = TaskEventBus.subscribe { received.add(it) }
        TaskEventBus.publish(event("srvA", DeploymentStep.BACKUP, TaskEvent.StageStatus.RUNNING))
        assertEquals(1, received.size)
        unsub()
        TaskEventBus.publish(event("srvA", DeploymentStep.BACKUP, TaskEvent.StageStatus.OK))
        assertEquals(1, received.size, "取消订阅后不再接收")
        TaskEventBus.clearAll()
    }

    @Test
    fun aggregateProgressDoesNotReach100OnFailureOrCancellation() {
        // 4 阶段：pre OK, backup OK, upload OK, post FAIL → 3/4 = 75%
        val events = listOf(
            event("s", DeploymentStep.PRE_COMMAND, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.BACKUP, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.UPLOAD, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.POST_COMMAND, TaskEvent.StageStatus.FAIL)
        )
        assertEquals(75, TaskEventBus.aggregateProgress(events))

        // 取消：RUNNING 的上传不计入完成 → 2/4 = 50%
        val cancelled = listOf(
            event("s", DeploymentStep.PRE_COMMAND, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.BACKUP, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.UPLOAD, TaskEvent.StageStatus.CANCELLED),
            event("s", DeploymentStep.POST_COMMAND, TaskEvent.StageStatus.SKIPPED)
        )
        // SKIPPED 阶段不计入分母 → 2/3 = 66%
        assertEquals(66, TaskEventBus.aggregateProgress(cancelled))
    }

    @Test
    fun aggregateProgressAllOkIs100() {
        val events = listOf(
            event("s", DeploymentStep.PREFLIGHT, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.BACKUP, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.UPLOAD, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.UNZIP, TaskEvent.StageStatus.OK),
            event("s", DeploymentStep.POST_COMMAND, TaskEvent.StageStatus.OK)
        )
        assertEquals(100, TaskEventBus.aggregateProgress(events))
        assertEquals(0, TaskEventBus.aggregateProgress(emptyList()))
    }

    @Test
    fun clearTaskRemovesState() {
        TaskEventBus.clearAll()
        TaskEventBus.publish(event("srvA", DeploymentStep.UPLOAD, TaskEvent.StageStatus.RUNNING))
        TaskEventBus.publish(event("srvA", DeploymentStep.PRE_COMMAND, TaskEvent.StageStatus.OK))
        assertTrue(TaskEventBus.snapshot().containsKey("t1"))
        TaskEventBus.clearTask("t1")
        assertTrue(TaskEventBus.snapshot()["t1"] == null)
    }
}
