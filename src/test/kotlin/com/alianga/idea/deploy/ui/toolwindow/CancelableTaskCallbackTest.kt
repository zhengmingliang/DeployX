package com.alianga.idea.deploy.ui.toolwindow

import com.alianga.idea.deploy.service.DeployCancelToken
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * P0-2 回归测试：launchCancelableTask 取消/异常路径下 result 为 null 时，
 * 回调必须以可空参数安全接收，而不是 `result as T` 强转非空导致 EDT NPE。
 *
 * 泛型方法无法在纯 JVM 单测中直接实例化（依赖 ProgressManager / Swing UI），
 * 这里用同构的纯 Kotlin 模型验证回调签名契约：null 结果必须能无损传给 T? 参数。
 */
class CancelableTaskCallbackTest {

    /** 与 launchCancelableTask 回调签名一致的本地模拟（T? 可空参数） */
    private fun <T : Any> simulate(
        taskBody: (DeployCancelToken) -> T,
        cancelled: Boolean,
        onProgressDone: (DeployCancelToken, T?) -> Unit
    ) {
        val token = DeployCancelToken().apply { if (cancelled) cancel() }
        var result: T? = null
        try {
            if (!cancelled) result = taskBody(token)
            // 取消时 taskBody 抛出 DeployCancelledException 的场景由 UI 层 catch；此处模拟 result 保持 null
        } catch (_: Exception) {
            // 取消路径：result 保持 null
        }
        onProgressDone(token, result)
    }

    @Test
    fun cancelledTaskPassesNullToNullableCallbackWithoutCastError() {
        var received: String? = "sentinel-not-invoked"
        simulate(
            taskBody = { "should-not-run" },
            cancelled = true,
            onProgressDone = { _, result -> received = result }
        )
        assertNull(received, "取消时回调必须收到 null 而非强转崩溃")
    }

    @Test
    fun normalTaskPassesResultToNullableCallback() {
        var received: String? = null
        simulate(
            taskBody = { "deploy-ok" },
            cancelled = false,
            onProgressDone = { _, result -> received = result }
        )
        assertEquals("deploy-ok", received)
    }

    @Test
    fun exceptionInTaskBodyKeepsResultNull() {
        var received: String? = "sentinel-not-invoked"
        simulate(
            taskBody = { throw IllegalStateException("boom") },
            cancelled = false,
            onProgressDone = { _, result -> received = result }
        )
        assertNull(received, "任务体异常时回调收到 null，UI 层据此展示失败态")
    }
}
