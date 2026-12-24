package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentJson
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/** The public release feed needs neither an assistant request nor the user's GitHub credentials. */
internal class ReleaseWatch {
    private val client = com.henry.dalapp.network.NetworkRoute.httpBuilder().followRedirects(false).callTimeout(30, TimeUnit.SECONDS).build()

    suspend fun check(task: ScheduledTask): TaskResult = runInterruptible(Dispatchers.IO) {
        val project = task.spec.instruction
        require(TaskSpec.validProject(project))
        val request = Request.Builder().url("https://api.github.com/repos/$project/releases/latest")
            .header("Accept", "application/vnd.github+json").build()
        try {
            com.henry.dalapp.network.NetworkRoute.newCall(client, request).execute().use { response ->
                if (!response.isSuccessful) return@use TaskResult.failure(when (response.code) {
                    404 -> "未找到公开仓库或正式版本。"
                    403, 429 -> "暂时无法查询版本，请稍后重试。"
                    else -> "版本查询失败（${response.code}）。"
                })
                val body = response.body.source()
                if (body.request(2 * 1024 * 1024L + 1)) return@use TaskResult.failure("版本信息过大，无法比较。")
                val tag = AgentJson.parseToJsonElement(body.readUtf8()).jsonObject["tag_name"] as? JsonPrimitive
                if (tag?.isString != true) return@use TaskResult.failure("未能识别版本号。")
                TaskResult.release(task.baseline, tag.content)
            }
        } catch (_: IOException) {
            TaskResult.failure("未能连接 GitHub，请检查网络。")
        } catch (_: IllegalArgumentException) {
            TaskResult.failure("未能识别版本信息。")
        }
    }
}
