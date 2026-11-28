package com.alianga.idea.deploy.ui

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1.1.3（docs/1.1.3-预计增强.md 5.1）：UI 合并队列。
 *
 * 高频事件（rsync 每行输出、进度回调）不再逐次 invokeLater，
 * 而是先入队，按固定间隔合并为**一次** EDT 刷新：
 * - [UiBatchQueue]：日志按块追加（批量刷出全部待处理项）
 * - [LatestValueQueue]：进度只保留最新值（旧值直接丢弃，EDT 每个间隔至多一次更新）
 *
 * 高频事件不再等比例转化为 EDT 任务，长时间任务内存保持稳定。
 *
 * @author 郑明亮
 */

/** 通用合并队列：批量刷出所有入队项 */
class UiBatchQueue<T>(
    private val flushIntervalMs: Long = 80,
    private val onFlush: (List<T>) -> Unit
) {
    private val queue = ArrayList<T>()
    private val flushScheduled = AtomicBoolean(false)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "DeployX-ui-batch").apply { isDaemon = true }
    }

    /** 入队（任意线程安全）；首个入队项触发一次间隔后的合并刷新 */
    fun post(item: T) {
        synchronized(queue) { queue.add(item) }
        if (flushScheduled.compareAndSet(false, true)) {
            scheduler.schedule(::flush, flushIntervalMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        }
    }

    /** 立即刷出（flush 调度线程执行 → 转发到 EDT） */
    private fun flush() {
        val batch: List<T>
        synchronized(queue) {
            batch = ArrayList(queue)
            queue.clear()
            flushScheduled.set(false)
        }
        if (batch.isNotEmpty()) {
            javax.swing.SwingUtilities.invokeLater { onFlush(batch) }
        }
    }
}

/** 最新值队列：只保留最后一次入队的值（进度条语义），EDT 每个间隔至多刷新一次 */
class LatestValueQueue<T>(
    private val flushIntervalMs: Long = 80,
    private val onFlush: (T) -> Unit
) {
    private val lock = Any()
    private var latest: T? = null
    private var hasValue = false
    private val flushScheduled = AtomicBoolean(false)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "DeployX-ui-latest").apply { isDaemon = true }
    }

    fun post(item: T) {
        synchronized(lock) {
            latest = item
            hasValue = true
        }
        if (flushScheduled.compareAndSet(false, true)) {
            scheduler.schedule(::flush, flushIntervalMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        }
    }

    private fun flush() {
        val value: T?
        synchronized(lock) {
            value = if (hasValue) latest else null
            hasValue = false
            flushScheduled.set(false)
        }
        if (value != null) {
            javax.swing.SwingUtilities.invokeLater { onFlush(value as T) }
        }
    }
}
