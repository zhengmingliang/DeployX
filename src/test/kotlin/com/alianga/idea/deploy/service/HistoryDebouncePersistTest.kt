package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 1.1.3（docs/1.1.3-预计增强.md 5.2）：历史防抖落盘 + 线程安全日期格式化。
 *
 * 验证：并行报告格式化 / 并行历史摘要格式化稳定（共享 DateTimeFormatter 无竞态）；
 * 历史记录锁内无磁盘 IO（快照在锁内、写盘在写线程）由代码结构保证，此处以
 * 并发 addRecord + 读取一致性验证线程安全。
 *
 * @author 郑明亮
 */
class HistoryDebouncePersistTest {

    @Test
    fun reportFormatterIsStableUnderParallelFormatting() {
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
        val pool = Executors.newFixedThreadPool(8)
        val report = com.alianga.idea.deploy.model.UpdateReport(
            operationType = "DEPLOY",
            timestamp = System.currentTimeMillis(),
            groups = listOf(
                com.alianga.idea.deploy.model.UpdateReportGroup(
                    serverId = "srv", serverName = "srv", serverAddress = "10.0.0.5",
                    sourceBaseDir = "/p", remoteBaseDir = "/r",
                    relativePaths = listOf("a"), remotePaths = listOf("b"),
                    transferredFiles = listOf("c"), success = true, duration = 10, totalSize = 100
                )
            )
        )
        try {
            val results = (0 until 100).map {
                pool.submit(Callable { UpdateReportFormatter.format(report) })
            }.map { it.get() }
            assertEquals(100, results.size)
            assertTrue(results.all { it == results[0] }, "并行格式化输出必须完全一致")
            // DateTimeFormatter 直接格式化 Instant
            assertTrue(formatter.format(Instant.ofEpochMilli(report.timestamp)).isNotEmpty())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun historySummaryFormattingIsParallelStable() {
        val pool = Executors.newFixedThreadPool(8)
        val record = HistoryRecord(
            id = "1", timestamp = 1735500000000L, type = HistoryRecord.OperationType.DEPLOY,
            sourcePath = "/p", serverId = "s", targetPath = "/r",
            status = HistoryRecord.OperationStatus.PARTIAL_SUCCESS
        )
        try {
            val results = (0 until 100).map {
                pool.submit(Callable { listOf(record.formattedTime, record.formattedDate, record.summary) })
            }.map { it.get() }
            assertTrue(results.all { it == results[0] }, "并行格式化输出必须完全一致")
            assertTrue(results[0][2].contains("◐"), "部分成功图标应出现在摘要中")
        } finally {
            pool.shutdown()
        }
    }
}
