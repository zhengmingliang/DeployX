package com.alianga.idea.deploy.model

import com.google.gson.GsonBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.2）：统一终态历史 —— PARTIAL_SUCCESS 状态语义。
 *
 * 验证：新状态可经 Gson 序列化/反序列化（旧版本 JSON 不受影响）、
 * 过滤规则把部分成功归入「失败」类、旧 JSON 缺状态仍回退 SUCCESS。
 *
 * @author 郑明亮
 */
class PartialSuccessStatusTest {

    private val gson = GsonBuilder().create()

    @Test
    fun partialSuccessRoundTripsThroughGson() {
        val record = HistoryRecord(
            id = "1", type = HistoryRecord.OperationType.DEPLOY,
            sourcePath = "/p", serverId = "s", targetPath = "/r",
            status = HistoryRecord.OperationStatus.PARTIAL_SUCCESS
        )
        val json = gson.toJson(record)
        assert(json.contains("\"status\":\"partial_success\""))
        val back = gson.fromJson(json, HistoryRecord::class.java)
        assertEquals(HistoryRecord.OperationStatus.PARTIAL_SUCCESS, back.status)
        // 部分成功不算完整成功
        assertFalse(back.status == HistoryRecord.OperationStatus.SUCCESS)
        // 图标区别于成功/失败
        assertEquals("◐", back.summary.substringAfter("] ").substringBefore(" "))
    }

    @Test
    fun oldJsonWithoutStatusStillDefaultsToSuccess() {
        val back = gson.fromJson("""{"id":"1","type":"deploy"}""", HistoryRecord::class.java)
        assertEquals(HistoryRecord.OperationStatus.SUCCESS, back.status)
    }

    @Test
    fun historyFilterGroupsPartialUnderFailedKind() {
        val record = HistoryRecord(status = HistoryRecord.OperationStatus.PARTIAL_SUCCESS)
        // 部分成功归入「失败」过滤便于排查，不出现在「成功」里
        assertTrue(com.alianga.idea.deploy.ui.HistoryFilter.matches(record, com.alianga.idea.deploy.ui.HistoryFilter.Kind.FAILED))
        assertFalse(com.alianga.idea.deploy.ui.HistoryFilter.matches(record, com.alianga.idea.deploy.ui.HistoryFilter.Kind.SUCCESS))
        assertTrue(com.alianga.idea.deploy.ui.HistoryFilter.matches(record, com.alianga.idea.deploy.ui.HistoryFilter.Kind.ALL))
        // 部分成功不可回滚（未完整成功）
        assertFalse(com.alianga.idea.deploy.ui.HistoryFilter.rollbackable(record))
    }
}
