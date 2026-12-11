package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

private val IMG_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

@Serializable
enum class ImageGenProvider(val labelZh: String, val defaultBaseUrl: String, val defaultModel: String) {
    NONE("未启用", "", ""),
    OPENAI("OpenAI 生图", "https://api.openai.com/v1", "gpt-image-1"),
    GEMINI("Gemini 原生生图", "https://generativelanguage.googleapis.com", "gemini-2.5-flash-image-preview"),
}

@Serializable
data class ImageGenConfig(
    val provider: ImageGenProvider = ImageGenProvider.NONE,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val size: String = "1024x1024",
)

data class GeneratedImageResult(
    val attachment: MessageAttachment,
    val revisedPrompt: String = "",
)

class ImageGenClient(
    private val outputDir: File,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
) {

    suspend fun generate(config: ImageGenConfig, prompt: String, sizeOverride: String? = null): GeneratedImageResult =
        withContext(Dispatchers.IO) {
            if (!outputDir.exists()) outputDir.mkdirs()
            val cleanedPrompt = prompt.trim()
            require(cleanedPrompt.isNotEmpty()) { "prompt must not be empty" }
            when (config.provider) {
                ImageGenProvider.NONE -> throw IllegalStateException("未配置画图服务（请先在扩展能力中配置 OpenAI 或 Gemini 生图）")
                ImageGenProvider.OPENAI -> generateOpenAi(config, cleanedPrompt, sizeOverride ?: config.size)
                ImageGenProvider.GEMINI -> generateGemini(config, cleanedPrompt)
            }
        }

    private fun generateOpenAi(config: ImageGenConfig, prompt: String, size: String): GeneratedImageResult {
        val base = config.baseUrl.trim().ifEmpty { ImageGenProvider.OPENAI.defaultBaseUrl }.trimEnd('/')
        val url = if (base.endsWith("/images/generations")) base else "$base/images/generations"
        val model = config.model.trim().ifEmpty { ImageGenProvider.OPENAI.defaultModel }

        val body = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("prompt", JsonPrimitive(prompt))
            put("n", JsonPrimitive(1))
            if (size.isNotBlank()) put("size", JsonPrimitive(size))
        }.toString()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(IMG_JSON_MEDIA))
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) throw IOException("生图 HTTP ${resp.code}: ${raw.take(280)}")
            val obj = AgentJson.parseToJsonElement(raw).jsonObject
            val item = obj["data"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: throw IOException("生图响应缺少 data 字段")
            val revised = item["revised_prompt"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val b64 = item["b64_json"]?.jsonPrimitive?.contentOrNull
            val bytes = if (!b64.isNullOrBlank()) {
                Base64.getDecoder().decode(b64)
            } else {
                val imgUrl = item["url"]?.jsonPrimitive?.contentOrNull
                    ?: throw IOException("生图响应缺少 b64_json 或 url")
                downloadBytes(imgUrl)
            }
            val file = saveImageBytes(bytes, "png")
            return GeneratedImageResult(
                attachment = MessageAttachment(
                    name = file.name,
                    mimeType = "image/png",
                    localPath = file.absolutePath,
                    kind = AttachmentKind.IMAGE,
                    sizeBytes = file.length(),
                ),
                revisedPrompt = revised,
            )
        }
    }

    private fun generateGemini(config: ImageGenConfig, prompt: String): GeneratedImageResult {
        val base = config.baseUrl.trim().ifEmpty { ImageGenProvider.GEMINI.defaultBaseUrl }.trimEnd('/')
        val model = config.model.trim().ifEmpty { ImageGenProvider.GEMINI.defaultModel }
        val url = "$base/v1beta/models/$model:generateContent"

        val body = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", JsonPrimitive(prompt)) }) })
                        },
                    )
                },
            )
            put(
                "generationConfig",
                buildJsonObject {
                    put("responseModalities", buildJsonArray { add(JsonPrimitive("TEXT")); add(JsonPrimitive("IMAGE")) })
                },
            )
        }.toString()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(IMG_JSON_MEDIA))
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("x-goog-api-key", config.apiKey.trim())
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) throw IOException("Gemini 生图 HTTP ${resp.code}: ${raw.take(280)}")
            val obj = AgentJson.parseToJsonElement(raw).jsonObject
            val parts = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("content")?.jsonObject?.get("parts")?.jsonArray
                ?: throw IOException("Gemini 响应缺少候选内容")

            var textNote = ""
            for (partElem in parts) {
                val pObj = partElem.jsonObject
                pObj["text"]?.jsonPrimitive?.contentOrNull?.let { textNote += it }
                val inline = pObj["inlineData"]?.jsonObject ?: pObj["inline_data"]?.jsonObject
                if (inline != null) {
                    val mime = inline["mimeType"]?.jsonPrimitive?.contentOrNull
                        ?: inline["mime_type"]?.jsonPrimitive?.contentOrNull
                        ?: "image/png"
                    val data = inline["data"]?.jsonPrimitive?.contentOrNull ?: continue
                    val ext = when {
                        mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                        mime.contains("webp") -> "webp"
                        else -> "png"
                    }
                    val file = saveImageBytes(Base64.getDecoder().decode(data), ext)
                    return GeneratedImageResult(
                        attachment = MessageAttachment(
                            name = file.name,
                            mimeType = mime,
                            localPath = file.absolutePath,
                            kind = AttachmentKind.IMAGE,
                            sizeBytes = file.length(),
                        ),
                        revisedPrompt = textNote.trim(),
                    )
                }
            }
            throw IOException("Gemini 响应未包含图片数据")
        }
    }

    private fun downloadBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载生成图片失败 HTTP ${resp.code}")
            return resp.body.bytes()
        }
    }

    private fun saveImageBytes(bytes: ByteArray, ext: String): File {
        val file = File(outputDir, "dalapp_img_${UUID.randomUUID().toString().take(8)}.$ext")
        file.writeBytes(bytes)
        return file
    }

    fun createTool(configProvider: () -> ImageGenConfig): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = "image_generate",
            description = "Generate an image from a text prompt using the configured image generation provider.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("prompt", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Detailed visual prompt")) })
                        put("size", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional size e.g. 1024x1024")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("prompt")) })
            },
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val prompt = arguments["prompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val size = arguments["size"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val result = generate(configProvider(), prompt, size)
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("fileName", JsonPrimitive(result.attachment.name))
                    put("mimeType", JsonPrimitive(result.attachment.mimeType))
                    put("shownToUser", JsonPrimitive(true))
                    if (result.revisedPrompt.isNotBlank()) put("revisedPrompt", JsonPrimitive(result.revisedPrompt))
                }.toString(),
                summary = "已生成图片 ${result.attachment.name}",
                attachments = listOf(result.attachment),
            )
        }
    }
}
