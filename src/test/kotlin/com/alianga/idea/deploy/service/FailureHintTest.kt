package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 4.4）：错误卡片「原因 / 修复动作」映射。
 *
 * 错误分类（TransferErrorKind）与八类原因/修复文案一一对应；
 * 分类不依赖 UI 语言（中英文同判定）。
 *
 * @author 郑明亮
 */
class FailureHintTest {

    @Test
    fun everyErrorKindHasCauseAndFixText() {
        TransferErrorKind.entries.forEach { kind ->
            val cause = DeployXBundleHolder.message("transfer.error." + kind.name.lowercase())
            val fix = DeployXBundleHolder.message("transfer.fix." + kind.name.lowercase())
            assertTrue(cause.isNotBlank(), "${kind.name} 缺少原因文案")
            assertTrue(fix.isNotBlank(), "${kind.name} 缺少修复文案")
            assertTrue(fix.length >= 6, "${kind.name} 修复文案过短")
        }
    }

    @Test
    fun causeTextsAreDistinctPerKind() {
        val causes = TransferErrorKind.entries.map {
            DeployXBundleHolder.message("transfer.error." + it.name.lowercase())
        }
        assertEquals(causes.size, causes.toSet().size, "各类原因文案不得重复")
    }

    @Test
    fun languageIndependentClassificationFeedsHints() {
        // 同一语义的中英文错误 → 同一类别 → 同一原因文案
        val hintEn = DeployXBundleHolder.message(
            "transfer.error." + TransferErrorKind.classify(errorText = "Auth fail").name.lowercase()
        )
        val hintZh = DeployXBundleHolder.message(
            "transfer.error." + TransferErrorKind.classify(errorText = "认证失败").name.lowercase()
        )
        assertEquals(hintEn, hintZh)
        // 不同类别文案不同
        assertNotEquals(
            DeployXBundleHolder.message("transfer.error.network"),
            DeployXBundleHolder.message("transfer.error.auth")
        )
    }
}

/** 测试用 Bundle 访问器（避免测试类直接依赖 DeployXBundle 内部） */
private object DeployXBundleHolder {
    fun message(key: String): String = try {
        com.alianga.idea.deploy.DeployXBundle.message(key)
    } catch (e: Exception) {
        ""
    }
}
