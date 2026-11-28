package com.alianga.idea.deploy.ui

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.service.DeploymentStep
import com.alianga.idea.deploy.service.TaskEvent
import com.alianga.idea.deploy.service.TaskEventBus
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.JPanel
import javax.swing.JLabel

/**
 * 1.1.3（docs/1.1.3-预计增强.md 4.1）：三级进度视图的「服务器 — 阶段」渲染。
 *
 * 每台服务器一行，显示 预检/前置/备份/上传/解压/后置 各阶段状态：
 * ○未开始 ◐执行中 ✓成功 ✗失败 ⊘已取消 –未启用。上传执行中附实时字节量。
 * 失败/取消保持实际进度（聚合进度不为 100%）；多服务器状态互不覆盖。
 *
 * @author 郑明亮
 */
class TaskProgressPanel : JPanel(BorderLayout()) {

    private val rowsPanel = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }

    private val stateLock = Any()
    private val headerLabel = JLabel(DeployXBundle.message("task.progress.header", 0))

    /** serverId -> stage -> 最新事件（只增不改，重建行时整体重绘） */
    private val stateByServer = LinkedHashMap<String, MutableMap<DeploymentStep, TaskEvent>>()

    /** 事件合并刷新（事件可能高频：上传字节进度） */
    private val refreshQueue = UiBatchQueue<Unit>(flushIntervalMs = 120) { rebuild() }

    private var unsubscribe: (() -> Unit)? = null

    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 4)
        headerLabel.font = headerLabel.font.deriveFont(java.awt.Font.BOLD)
        add(headerLabel, BorderLayout.NORTH)
        add(rowsPanel, BorderLayout.CENTER)
        isVisible = false
    }

    /** 开始监听（面板启动任务时调用；重复调用安全） */
    fun attach() {
        detach()
        unsubscribe = TaskEventBus.subscribe { event ->
            synchronized(stateLock) {
                stateByServer.getOrPut(event.serverId, { java.util.EnumMap(DeploymentStep::class.java) })[event.stage] = event
            }
            refreshQueue.post(Unit)
        }
    }

    fun detach() {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    /** 清空（新任务开始/结束重置） */
    fun reset() {
        synchronized(stateLock) { stateByServer.clear() }
        refreshQueue.post(Unit)
    }

    private fun rebuild() {
        javax.swing.SwingUtilities.invokeLater {
            rowsPanel.removeAll()
            val events = synchronized(stateLock) { stateByServer.mapValues { it.value.toMap() } }
            isVisible = events.isNotEmpty()
            headerLabel.isVisible = events.isNotEmpty()
            if (events.isNotEmpty()) {
                headerLabel.text = DeployXBundle.message(
                    "task.progress.header", TaskEventBus.aggregateProgress(events.values.flatMap { it.values })
                )
            }
            events.forEach { (serverId, stages) ->
                rowsPanel.add(buildServerRow(serverId, stages))
            }
            rowsPanel.revalidate()
            rowsPanel.repaint()
        }
    }

    private fun buildServerRow(serverId: String, stages: Map<DeploymentStep, TaskEvent>): JPanel {
        val row = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply { isOpaque = false }
        row.add(JLabel(ServerDisplay.title(serverId, serverId)).apply {
            font = font.deriveFont(java.awt.Font.BOLD)
        })
        DeploymentStep.entries.forEach { stage ->
            val event = stages[stage]
            val (symbol, color) = render(event)
            // 上传执行中附字节量
            val text = if (event?.status == TaskEvent.StageStatus.RUNNING && event.bytesDone > 0) {
                "$symbol ${formatBytes(event.bytesDone)}"
            } else symbol
            row.add(JLabel(stageLabel(stage) + text).apply { foreground = color })
        }
        return row
    }

    private fun stageLabel(stage: DeploymentStep): String =
        DeployXBundle.message("task.progress.stage." + stage.historyKey) + " "

    private fun render(event: TaskEvent?): Pair<String, Color> = when (event?.status) {
        TaskEvent.StageStatus.RUNNING -> "◐" to DeployXColors.warning
        TaskEvent.StageStatus.OK -> "✓" to DeployXColors.success
        TaskEvent.StageStatus.FAIL -> "✗" to DeployXColors.error
        TaskEvent.StageStatus.CANCELLED -> "⊘" to DeployXColors.warning
        TaskEvent.StageStatus.SKIPPED -> "–" to DeployXColors.border
        null -> "○" to DeployXColors.border
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
    }
}
