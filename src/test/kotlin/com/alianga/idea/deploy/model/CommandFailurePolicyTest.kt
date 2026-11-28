package com.alianga.idea.deploy.model

import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.1）：前后置命令失败语义。
 *
 * 验证旧配置 JSON（缺策略字段）反序列化后默认 FAIL，显式 WARN 正常解析，
 * 未知值不放宽安全语义，以及策略在请求/条目模型上的默认值。
 *
 * @author 郑明亮
 */
class CommandFailurePolicyTest {

    private val gson = NullSafeModels.builder().create()
    private val plainGson = GsonBuilder().create()

    @Test
    fun oldMappingJsonDefaultsToFail() {
        val json = """[{"name":"old","local_dir":"/p","server_id":"s","remote_dir":"/r","pre_command":"systemctl stop app"}]"""
        val list: List<MappingConfig> = gson.fromJson(json, object : TypeToken<List<MappingConfig>>() {}.type)
        assertEquals(CommandFailurePolicy.FAIL, list[0].preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.FAIL, list[0].postCommandFailurePolicy)
    }

    @Test
    fun explicitWarnParsesFromJson() {
        val json = """[{"name":"w","local_dir":"/p","server_id":"s","remote_dir":"/r",
            "pre_command_failure_policy":"WARN","post_command_failure_policy":"WARN"}]"""
        val list: List<MappingConfig> = gson.fromJson(json, object : TypeToken<List<MappingConfig>>() {}.type)
        assertEquals(CommandFailurePolicy.WARN, list[0].preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.WARN, list[0].postCommandFailurePolicy)
    }

    @Test
    fun unknownPolicyValueDoesNotRelaxToWarn() {
        // 未知/手改值必须回退 FAIL，不允许旧文件里的脏数据把安全语义放宽
        assertEquals(CommandFailurePolicy.FAIL, CommandFailurePolicy.parseOrDefault(null))
        assertEquals(CommandFailurePolicy.FAIL, CommandFailurePolicy.parseOrDefault(""))
        assertEquals(CommandFailurePolicy.FAIL, CommandFailurePolicy.parseOrDefault("warn_only"))
        assertEquals(CommandFailurePolicy.WARN, CommandFailurePolicy.parseOrDefault("warn"))
        assertEquals(CommandFailurePolicy.FAIL, CommandFailurePolicy.parseOrDefault("FAIL"))
    }

    @Test
    fun policyRoundTripsThroughGson() {
        val mapping = MappingConfig(
            name = "api", localDir = "/p/api", serverId = "s", remoteDir = "/srv/api",
            preCommand = "systemctl stop api", postCommand = "systemctl start api",
            preCommandFailurePolicy = CommandFailurePolicy.WARN,
            postCommandFailurePolicy = CommandFailurePolicy.FAIL
        )
        val json = plainGson.toJson(mapping)
        assert(json.contains("\"pre_command_failure_policy\":\"WARN\""))
        assert(json.contains("\"post_command_failure_policy\":\"FAIL\""))
        val back = plainGson.fromJson(json, MappingConfig::class.java)
        assertEquals(CommandFailurePolicy.WARN, back.preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.FAIL, back.postCommandFailurePolicy)
        assertNotSame(mapping, back)
    }

    @Test
    fun requestAndItemsDefaultToFail() {
        val request = DeployRequest(localPath = "/p", serverId = "s", remotePath = "/r")
        assertEquals(CommandFailurePolicy.FAIL, request.preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.FAIL, request.postCommandFailurePolicy)

        val uploadItem = UploadItem(localPath = "/p", isDirectory = false, serverId = "s", mappingId = "m",
            sourceBaseDir = "/p", remoteBaseDir = "/r", relativePath = "a.txt")
        assertEquals(CommandFailurePolicy.FAIL, uploadItem.preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.FAIL, uploadItem.postCommandFailurePolicy)

        val deployItem = DeployItem(localPath = "/p", isDirectory = false, serverId = "s", mappingId = "m",
            sourceBaseDir = "/p", remoteBaseDir = "/r", relativePath = "a.txt")
        assertEquals(CommandFailurePolicy.FAIL, deployItem.preCommandFailurePolicy)
        assertEquals(CommandFailurePolicy.FAIL, deployItem.postCommandFailurePolicy)
    }
}
