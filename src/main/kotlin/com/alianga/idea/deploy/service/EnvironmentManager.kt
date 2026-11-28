package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.config.ConfigManager
import com.alianga.idea.deploy.model.EnvironmentProfile
import com.alianga.idea.deploy.model.EnvironmentResolver
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service

/**
 * 1.1.3 3.4：环境管理服务 —— 环境的增删改查、继承解析（最终生效值预览）与生产确认门。
 *
 * @author 郑明亮
 */
@Service
class EnvironmentManager {

    companion object {
        fun getInstance(): EnvironmentManager =
            ApplicationManager.getApplication().getService(EnvironmentManager::class.java)
    }

    /** 全部环境（缓存于 ConfigManager，读取含损坏保护） */
    fun getEnvironments(): List<EnvironmentProfile> = ConfigManager.getInstance().loadEnvironments()

    /** 按 id 查找 */
    fun getEnvironment(id: String): EnvironmentProfile? =
        getEnvironments().firstOrNull { it.effectiveId == id }

    /** 保存（增/改） */
    fun saveEnvironment(environment: EnvironmentProfile): Boolean =
        ConfigManager.getInstance().saveEnvironments(
            getEnvironments().filter { it.effectiveId != environment.effectiveId } + environment
        )

    /** 删除（子环境的父引用悬空时按根环境解析，不抛错） */
    fun deleteEnvironment(id: String): Boolean =
        ConfigManager.getInstance().saveEnvironments(getEnvironments().filter { it.effectiveId != id })

    /** 环境内的目标服务器（继承合并后） */
    fun resolveServerIds(environmentId: String): List<String> {
        val env = getEnvironment(environmentId) ?: return emptyList()
        return EnvironmentResolver.resolve(env, getEnvironments()).serverIds
    }

    /** 最终生效值预览（变量合并 + 覆盖键 + 继承链） */
    fun resolveEffective(environmentId: String): EnvironmentResolver.Effective? {
        val env = getEnvironment(environmentId) ?: return null
        return EnvironmentResolver.resolve(env, getEnvironments())
    }

    /** 该环境是否为生产环境 */
    fun isProduction(environmentId: String): Boolean = getEnvironment(environmentId)?.production == true

    /**
     * 生产环境独立确认：用户输入环境名原文才放行（非生产环境恒 true）。
     */
    fun confirmDeploy(environmentId: String, userInput: String): Boolean {
        val env = getEnvironment(environmentId) ?: return true
        return EnvironmentResolver.productionConfirmed(env, userInput)
    }
}
