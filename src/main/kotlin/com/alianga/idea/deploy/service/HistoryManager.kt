package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.config.ConfigManager
import com.alianga.idea.deploy.model.HistoryRecord
import com.alianga.idea.deploy.model.RollbackRecord
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 历史记录管理器
 *
 * 1.1.3（docs/1.1.3-预计增强.md 5.2）：内存锁内只做快照变更，磁盘落盘由
 * 单线程写队列**防抖异步**完成（连续变更合并为一次全量写），记录锁内不再有磁盘 IO。
 * IDE 异常退出前的待写数据处理：注册 JVM shutdown hook，退出时同步刷写脏快照。
 */
@Service
class HistoryManager : com.intellij.openapi.Disposable {

    companion object {
        private val LOG = Logger.getInstance(HistoryManager::class.java)
        private const val MAX_HISTORY_SIZE = 1000
        private const val MAX_ROLLBACK_SIZE = 200

        /** 1.1.3 5.2：落盘防抖间隔（毫秒）——连续写入合并为一次全量写 */
        private const val PERSIST_DEBOUNCE_MS = 1500L

        fun getInstance(): HistoryManager =
            ApplicationManager.getApplication().getService(HistoryManager::class.java)
    }

    private val records = mutableListOf<HistoryRecord>()
    private val rollbackRecords = mutableListOf<RollbackRecord>()

    /** 脏标记：有未落盘变更 */
    private val historyDirty = AtomicBoolean(false)
    private val rollbackDirty = AtomicBoolean(false)

    /** 单线程写队列：磁盘 IO 全部在此执行，不占用记录锁 / EDT */
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DeployX-history-persist").apply { isDaemon = true }
    }

    /** 防抖调度器：延迟落盘 */
    private val debounceScheduler = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "DeployX-history-debounce").apply { isDaemon = true }
    }

    /** JVM 退出前同步刷写脏快照（IDE 崩溃 / 异常退出时的兜底） */
    private val shutdownHook = Thread {
        try {
            flushHistoryBlocking()
            flushRollbackBlocking()
        } catch (e: Throwable) {
            LOG.warn("Failed to flush history on shutdown", e)
        }
    }

    /** 历史变更版本号：每次加载 / 新增 / 删除 / 清空递增，界面据此判断是否需要重新加载 */
    @Volatile
    var version: Long = 0L
        private set

    init {
        loadFromConfig()
        Runtime.getRuntime().addShutdownHook(shutdownHook)
    }

    /** 服务销毁（IDE 正常关闭）：取消 shutdown hook 并同步刷写剩余脏数据 */
    override fun dispose() {
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        runCatching {
            flushHistoryBlocking()
            flushRollbackBlocking()
        }
        debounceScheduler.shutdownNow()
        persistExecutor.shutdown()
    }

    /**
     * 从配置文件加载历史记录
     */
    private fun loadFromConfig() {
        synchronized(records) {
            records.clear()
            records.addAll(ConfigManager.getInstance().loadHistory())
            version++
        }
        synchronized(rollbackRecords) {
            rollbackRecords.clear()
            rollbackRecords.addAll(ConfigManager.getInstance().loadRollbackHistory())
        }
        LOG.info("Loaded ${records.size} history records, ${rollbackRecords.size} rollback records")
    }

    /**
     * 获取所有历史记录（按时间倒序）
     */
    fun getRecords(): List<HistoryRecord> = synchronized(records) { records.sortedByDescending { it.timestamp } }

    /**
     * 添加历史记录（线程安全，支持并行部署并发调用；落盘防抖异步）
     */
    fun addRecord(record: HistoryRecord) {
        synchronized(records) {
            records.add(0, record) // 插入到最前面
            version++

            // 限制历史记录数量
            if (records.size > MAX_HISTORY_SIZE) {
                records.subList(MAX_HISTORY_SIZE, records.size).clear()
            }
        }
        schedulePersist()
        LOG.info("Added history record: ${record.type} - ${record.sourcePath}")
    }

    /**
     * 删除历史记录
     */
    fun deleteRecord(id: String) {
        synchronized(records) {
            records.removeAll { it.id == id }
            version++
        }
        schedulePersist()
        LOG.info("Deleted history record: $id")
    }

    /**
     * 清空历史记录
     */
    fun clearHistory() {
        synchronized(records) {
            records.clear()
            version++
        }
        schedulePersist()
        LOG.info("Cleared all history records")
    }

    /** 1.1.3 5.2：标记脏并调度防抖落盘（连续变更合并为一次全量写） */
    private fun schedulePersist() {
        historyDirty.set(true)
        debounceScheduler.schedule({
            runCatching { persistExecutor.execute { flushHistoryIfDirty() } }
                .onFailure { LOG.warn("Failed to schedule history persist", it) }
        }, PERSIST_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    /** 写线程内：脏则取最新快照落盘（快照在记录锁内获取，写盘在锁外） */
    private fun flushHistoryIfDirty() {
        if (!historyDirty.getAndSet(false)) return
        val snapshot = synchronized(records) { records.toList() }
        ConfigManager.getInstance().saveHistory(snapshot)
    }

    /** 阻塞刷写（dispose / shutdown hook 用） */
    private fun flushHistoryBlocking() {
        val snapshot = synchronized(records) { records.toList() }
        if (snapshot.isNotEmpty() || historyDirty.get()) {
            historyDirty.set(false)
            ConfigManager.getInstance().saveHistory(snapshot)
        }
    }

    // ========== 回滚记录管理 ==========

    /**
     * 获取所有回滚记录（按时间倒序）
     */
    fun getRollbackRecords(): List<RollbackRecord> = synchronized(rollbackRecords) {
        rollbackRecords.sortedByDescending { it.timestamp }
    }

    /**
     * 获取指定部署记录的回滚历史
     */
    fun getRollbackRecordsForDeploy(deployId: String): List<RollbackRecord> = synchronized(rollbackRecords) {
        rollbackRecords.filter { it.sourceDeployId == deployId }.sortedByDescending { it.timestamp }
    }

    /**
     * 添加回滚记录
     */
    fun addRollbackRecord(record: RollbackRecord) {
        synchronized(rollbackRecords) {
            rollbackRecords.add(0, record)

            // 限制回滚记录数量
            if (rollbackRecords.size > MAX_ROLLBACK_SIZE) {
                rollbackRecords.subList(MAX_ROLLBACK_SIZE, rollbackRecords.size).clear()
            }
        }
        scheduleRollbackPersist()
        LOG.info("Added rollback record: ${record.id} - ${record.remoteTargetPath}")
    }

    /**
     * 删除回滚记录
     */
    fun deleteRollbackRecord(id: String) {
        synchronized(rollbackRecords) {
            rollbackRecords.removeAll { it.id == id }
        }
        scheduleRollbackPersist()
        LOG.info("Deleted rollback record: $id")
    }

    /**
     * 清空回滚记录
     */
    fun clearRollbackHistory() {
        synchronized(rollbackRecords) {
            rollbackRecords.clear()
        }
        scheduleRollbackPersist()
        LOG.info("Cleared all rollback records")
    }

    /** 1.1.3 5.2：回滚记录防抖落盘 */
    private fun scheduleRollbackPersist() {
        rollbackDirty.set(true)
        debounceScheduler.schedule({
            runCatching { persistExecutor.execute { flushRollbackIfDirty() } }
                .onFailure { LOG.warn("Failed to schedule rollback persist", it) }
        }, PERSIST_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    private fun flushRollbackIfDirty() {
        if (!rollbackDirty.getAndSet(false)) return
        val snapshot = synchronized(rollbackRecords) { rollbackRecords.toList() }
        ConfigManager.getInstance().saveRollbackHistory(snapshot)
    }

    private fun flushRollbackBlocking() {
        val snapshot = synchronized(rollbackRecords) { rollbackRecords.toList() }
        if (snapshot.isNotEmpty() || rollbackDirty.get()) {
            rollbackDirty.set(false)
            ConfigManager.getInstance().saveRollbackHistory(snapshot)
        }
    }
}
