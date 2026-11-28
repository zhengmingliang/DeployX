package com.alianga.idea.deploy.model

import com.google.gson.annotations.SerializedName

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.4）：环境配置模型。
 *
 * 在服务器 `group/tags` 之上提供环境语义（dev/test/prod）：
 * - 变量继承：[parentEnvironmentId] 指向父环境，子环境 [variableOverrides] 覆盖父值
 * - 服务器集合：[serverIds] 为该环境的目标服务器（部署时可按环境筛选）
 * - 生产环境：[production] = true 时部署前要求独立确认（输入环境名）
 *
 * @author 郑明亮
 */
data class EnvironmentProfile(
    @SerializedName("id") val id: String = "",

    @SerializedName("name") val name: String = "",

    /** 父环境 id（继承其变量与服务器集合；空表示根环境） */
    @SerializedName("parent_id") val parentEnvironmentId: String = "",

    /** 环境变量（子环境覆盖父环境同名键） */
    @SerializedName("variables") val variableOverrides: Map<String, String> = emptyMap(),

    /** 该环境包含的服务器 id 集合 */
    @SerializedName("server_ids") val serverIds: List<String> = emptyList(),

    /** 生产环境：部署前需独立确认 */
    @SerializedName("production") val production: Boolean = false
) {
    companion object {
        fun generateId(): String =
            System.currentTimeMillis().toString(36) + "_" + (Math.random() * 100000).toInt().toString(36)
    }

    /** 有效 id（兼容旧数据） */
    val effectiveId: String get() = id.ifBlank { "legacy_${name.hashCode().toString(16)}" }
}

/**
 * 环境解析器：继承链变量合并、覆盖冲突检测、生产确认门。
 */
object EnvironmentResolver {

    /** 最终生效值解析结果 */
    data class Effective(
        /** 合并后的变量（子覆盖父） */
        val variables: Map<String, String>,
        /** 被子环境覆盖的父变量键（可视化冲突/覆盖结果） */
        val overriddenKeys: List<String>,
        /** 继承链上的所有环境（子 → 父，供展示） */
        val chain: List<EnvironmentProfile>,
        /** 合并后的服务器集合（子环境定义优先追加；父集合为基线） */
        val serverIds: List<String>
    )

    /**
     * 沿父链解析最终生效值。
     * 环形成环 / 父缺失时停止继承（用已解析部分），不抛异常。
     */
    fun resolve(environment: EnvironmentProfile, all: List<EnvironmentProfile>): Effective {
        val byId = all.associateBy { it.effectiveId }
        val chain = mutableListOf<EnvironmentProfile>()
        val servers = LinkedHashSet<String>()

        var current: EnvironmentProfile? = environment
        val visited = HashSet<String>()
        while (current != null && visited.add(current.effectiveId)) {
            chain.add(current)
            // 服务器：子环境集合优先（父集合作为基线补充）
            servers.addAll(current.serverIds)
            current = current.parentEnvironmentId.takeIf { it.isNotBlank() }?.let { byId[it] }
        }

        // 变量：父环境先应用、子环境后应用（子覆盖父），并记录被覆盖键
        val merged = LinkedHashMap<String, String>()
        val overridden = LinkedHashSet<String>()
        chain.reversed().forEach { profile ->
            profile.variableOverrides.forEach { (k, v) ->
                if (merged.containsKey(k) && merged[k] != v) overridden.add(k)
                merged[k] = v
            }
        }
        return Effective(merged, overridden.toList(), chain, servers.toList())
    }

    /**
     * 生产环境独立确认：用户必须输入环境名原文才放行。
     * 非生产环境恒返回 true。
     */
    fun productionConfirmed(environment: EnvironmentProfile, userInput: String): Boolean =
        !environment.production || userInput.trim() == environment.name.trim()
}
