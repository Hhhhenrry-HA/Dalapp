package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.RequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Keep the call cancellable through body consumption, not just until the headers arrive. */
private suspend fun <T> OkHttpClient.imageResponse(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { pending ->
        val body = request.body
        val singleUse = if (body == null) request else request.newBuilder().post(object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }).build()
        val call = newCall(singleUse)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = try { response.use(read) }
                catch (e: Exception) {
                    pending.resumeWithException(e)
                    return
                }
                pending.resume(result)
            }
        })
    }

/** Provider payloads and raw transport exceptions must never reach the UI or tool receipts. */
class ImageServiceFailure internal constructor(message: String, val httpStatus: Int? = null) : IOException(message)

private const val IMAGE_CONFIG_ERROR = "绘图配置或响应格式异常，请检查地址、密钥和绘图参数。"
private val IMG_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
private val RAW_JSON_MEDIA = "application/json".toMediaType()
private const val NOVELAI_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

const val DEFAULT_COMFLY_NODE_MAP: String = """{
  "positive": "1",
  "negative": "2",
  "seed": "3",
  "width": "4",
  "height": "4",
  "save_image": "5"
}"""

@Serializable
enum class ImageGenProvider(
    val labelZh: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val defaultSize: String = "1024x1024",
) {
    NONE("未启用", "", "", ""),
    GPT_RESPONSES("GPT 绘图", "https://api.openai.com/v1", "gpt-image-2.6-flare", "1024x1024"),
    GEMINI("Gemini 原生", "https://generativelanguage.googleapis.com", "gemini-nano-banana-3", ""),
    NOVELAI("NovelAI", "https://image.novelai.net$NOVEL_V5_PATH", "nai-diffusion-5-full", "1216x832"),
    COMFLY("Comfly 工作流", "", "", "1024x1024"),
    OPENAI("OpenAI Images", "https://api.openai.com/v1", "gpt-image-1", "1024x1024"),
}

@Serializable
data class ImageGenProviderProfile(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val size: String = "1024x1024",
    /** GPT 绘图与 OpenAI Images 的默认质量；空表示服务端默认。 */
    val quality: String = "",
    /** GPT 绘图与 OpenAI Images 的默认背景；空表示服务端默认。 */
    val background: String = "",
    /** Gemini 默认画面比例；空表示由模型决定。 */
    val aspectRatio: String = "",
    /** GPT 绘图与 OpenAI Images 的默认输出格式；空表示 png/服务端默认。 */
    val outputFormat: String = "",
) {
    override fun toString() = "ImageGenProviderProfile(redacted)"

    companion object {
        fun defaultsFor(provider: ImageGenProvider): ImageGenProviderProfile = ImageGenProviderProfile(
            baseUrl = provider.defaultBaseUrl,
            apiKey = "",
            model = provider.defaultModel,
            // Gemini 的 size 存分辨率档位，空表示交给模型默认。
            size = if (provider == ImageGenProvider.GEMINI) "" else provider.defaultSize.ifEmpty { "1024x1024" },
            quality = if (provider == ImageGenProvider.GPT_RESPONSES) "high" else "",
        )
    }
}

@Serializable
data class ImageGenConfig(
    val provider: ImageGenProvider = ImageGenProvider.NONE,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val mainModel: String = "gpt-6-luna",
    val size: String = "1024x1024",
    val quality: String = "",
    val background: String = "",
    val aspectRatio: String = "",
    val outputFormat: String = "",
    val novelAiSteps: Int = 28,
    val novelAiScale: Double = 6.0,
    val novelAiSampler: String = "k_euler_ancestral",
    val novelAiScheduler: String = "karras",
    val comflyWorkflowJson: String = "",
    val comflyNodeMapJson: String = DEFAULT_COMFLY_NODE_MAP,
    val profiles: Map<ImageGenProvider, ImageGenProviderProfile> = emptyMap(),
) {
    override fun toString() = "ImageGenConfig(provider=$provider)"

    fun selectProvider(target: ImageGenProvider): ImageGenConfig =
        if (provider == target) this else applyProfiles(target, syncedProfiles())

    fun updateProfile(target: ImageGenProvider, edit: (ImageGenProviderProfile) -> ImageGenProviderProfile): ImageGenConfig {
        require(target != ImageGenProvider.NONE)
        val saved = syncedProfiles()
        val updated = edit(saved[target] ?: ImageGenProviderProfile.defaultsFor(target))
        return applyProfiles(provider, saved + (target to updated))
    }

    private fun applyProfiles(target: ImageGenProvider, saved: Map<ImageGenProvider, ImageGenProviderProfile>): ImageGenConfig {
        val next = saved[target].takeUnless { target == ImageGenProvider.NONE } ?: ImageGenProviderProfile.defaultsFor(target)
        return copy(
            provider = target,
            baseUrl = next.baseUrl,
            apiKey = next.apiKey,
            model = next.model,
            size = next.size,
            quality = next.quality,
            background = next.background,
            aspectRatio = next.aspectRatio,
            outputFormat = next.outputFormat,
            profiles = saved,
        )
    }

    fun syncedProfiles(): Map<ImageGenProvider, ImageGenProviderProfile> =
        if (provider != ImageGenProvider.NONE) {
            profiles + (provider to ImageGenProviderProfile(baseUrl, apiKey, model, size, quality, background, aspectRatio, outputFormat))
        } else {
            profiles
        }

    /**
     * 设置页默认背景：auto/空交给服务端；默认透明只用于支持透明的格式，
     * 调用方明确要求 jpeg/gif 时以调用方为准。
     */
    internal fun defaultBackgroundFor(format: String): String? =
        background.trim().takeIf { it.isNotEmpty() && it != "auto" }
            ?.takeUnless { it == "transparent" && format !in setOf("png", "webp") }

    fun withoutSecrets(): ImageGenConfig = copy(
        apiKey = "",
        profiles = syncedProfiles().mapValues { (_, profile) -> profile.copy(apiKey = "") },
    )

    fun preserveSecretsFrom(current: ImageGenConfig): ImageGenConfig {
        val currentMap = current.syncedProfiles()
        val restoredMap = syncedProfiles().mapValues { (key, profile) ->
            val existing = currentMap[key]
            if (existing != null && existing.baseUrl == profile.baseUrl) {
                profile.copy(apiKey = existing.apiKey)
            } else {
                profile.copy(apiKey = "")
            }
        }
        val activeKey = if (provider != ImageGenProvider.NONE) restoredMap[provider]?.apiKey.orEmpty() else ""
        return copy(apiKey = activeKey, profiles = restoredMap)
    }
}

data class ImageGenRequest(
    val prompt: String,
    val negative: String = "",
    val size: String? = null,
    val aspectRatio: String? = null,
    val imageSize: String? = null,
    val quality: String? = null,
    val background: String? = null,
    val outputFormat: String? = null,
    val thinkingLevel: String? = null,
    val frameCount: Int? = null,
    val frameDurationMs: Int? = null,
    val steps: Int? = null,
    val cfg: Double? = null,
    val seed: Long? = null,
    val sampler: String? = null,
    val scheduler: String? = null,
    val referenceFiles: List<MessageAttachment> = emptyList(),
    val maxImages: Int? = null,
    internal val portraitSubjects: List<PortraitSubject> = emptyList(),
) {
    internal fun oneOrMoreImagePrompt(): String = if (maxImages == 1) "$prompt\n\nCreate one final image." else prompt
}

data class GeneratedImageResult(
    val attachments: List<MessageAttachment>,
    val revisedPrompt: String = "",
) {
    val attachment: MessageAttachment get() = attachments.first()
}

internal data class EncodedReferenceImage(
    val mime: String,
    val base64: String,
) {
    val dataUrl: String get() = "data:$mime;base64,$base64"
}

const val IMAGE_GENERATE_TOOL_NAME = "image_generate"

class ImageGenClient(
    private val outputDir: File? = null,
    httpClient: OkHttpClient = com.henry.dalapp.network.NetworkRoute.httpBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(360, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
    downloadClient: OkHttpClient? = null,
    private val novelPortraitRenderer: NovelPortraitRenderer? = null,
    private val saveImage: ((String, String, ByteArray) -> MessageAttachment)? = null,
) {
    init { require((outputDir == null) != (saveImage == null)) }
    private val httpClient = httpClient.newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
    private val downloads = downloadClient?.newBuilder()?.followRedirects(false)?.followSslRedirects(false)?.build() ?: this.httpClient
    private val secureRandom = SecureRandom()

    /** Use the same provider transports, but let the receiving run own its attachments. */
    fun withImageStorage(save: (String, String, ByteArray) -> MessageAttachment): ImageGenClient =
        ImageGenClient(httpClient = httpClient, downloadClient = downloads, novelPortraitRenderer = novelPortraitRenderer, saveImage = save)

    /** A preview owns its files until [display] exits, even if generation never returns a result. */
    suspend fun withPreview(
        config: ImageGenConfig,
        request: ImageGenRequest,
        cacheDir: File,
        display: suspend (GeneratedImageResult) -> Unit,
    ) {
        val directory = File(cacheDir, "image-preview-${UUID.randomUUID()}")
        try {
            val preview = ImageGenClient(directory, httpClient, downloads, novelPortraitRenderer)
            val result = preview.generate(config, request)
            currentCoroutineContext().ensureActive()
            display(result)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (!directory.deleteRecursively()) {
                    java.util.logging.Logger.getLogger(ImageGenClient::class.java.name).warning("Could not remove preview images")
                }
            }
        }
    }

    suspend fun generate(config: ImageGenConfig, prompt: String, sizeOverride: String? = null): GeneratedImageResult =
        generate(config, ImageGenRequest(prompt = prompt, size = sizeOverride))

    suspend fun generate(config: ImageGenConfig, request: ImageGenRequest): GeneratedImageResult =
        withContext(Dispatchers.IO) {
            if (outputDir != null && !outputDir.exists()) outputDir.mkdirs()
            val cleanedPrompt = request.prompt.trim()
            require(cleanedPrompt.isNotEmpty()) { "绘图提示词不能为空" }
            // 设置页的默认格式只补给支持它的两个后端；模型调用时明确指定的格式优先。
            val defaultFormat = config.outputFormat.trim().lowercase(Locale.ROOT).takeIf {
                it.isNotEmpty() && config.provider in setOf(ImageGenProvider.OPENAI, ImageGenProvider.GPT_RESPONSES)
            }
            require(request.maxImages == null || request.maxImages > 0)
            val portraits = request.resolvePortraits(config)
            val normalized = request.copy(
                prompt = portraits.prompt.trim(),
                outputFormat = request.outputFormat ?: defaultFormat,
                referenceFiles = portraits.references,
            )

            try {
                when (config.provider) {
                    ImageGenProvider.NONE -> throw ImageServiceFailure("请先在「设置 → 图片生成」中选择绘图服务。")
                    ImageGenProvider.OPENAI -> generateOpenAiImages(config, normalized)
                    ImageGenProvider.GPT_RESPONSES -> generateGptResponses(config, normalized)
                    ImageGenProvider.GEMINI -> generateGemini(config, normalized)
                    ImageGenProvider.NOVELAI -> generateNovelAi(config, normalized, portraits.novelReference)
                    ImageGenProvider.COMFLY -> generateComfly(config, normalized)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ImageServiceFailure) {
                throw e
            } catch (_: javax.net.ssl.SSLException) {
                throw ImageServiceFailure("无法验证绘图服务的安全连接，请检查地址和证书。")
            } catch (_: java.net.SocketTimeoutException) {
                throw ImageServiceFailure("绘图服务超时，结果未确认，未自动重试。")
            } catch (_: IOException) {
                throw ImageServiceFailure("绘图服务连接或读取失败，结果未确认，未自动重试。")
            } catch (_: IllegalArgumentException) {
                throw ImageServiceFailure(IMAGE_CONFIG_ERROR)
            } catch (_: IllegalStateException) {
                throw ImageServiceFailure(IMAGE_CONFIG_ERROR)
            }
        }

    // ---------- 1. OpenAI Images ----------

    private suspend fun generateOpenAiImages(config: ImageGenConfig, request: ImageGenRequest): GeneratedImageResult {
        val editing = request.referenceFiles.isNotEmpty()
        val url = config.generationUrl(edit = editing)
        val model = config.imageModel
        val size = request.size?.trim()?.takeIf { it.isNotEmpty() } ?: config.size.trim()
        val format = request.outputFormat?.lowercase(Locale.ROOT)
        val background = request.background?.lowercase(Locale.ROOT) ?: config.defaultBackgroundFor(format ?: "png")
        require(format == null || format in ImageGenChoices.OPENAI_IMAGE_FORMATS)
        require(background == null || background in VALID_BACKGROUNDS)
        if (background == "transparent" && format == "jpeg") {
            throw ImageServiceFailure("JPEG 不支持透明背景，请改用 PNG 或 WebP。")
        }

        val fields = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("prompt", JsonPrimitive(request.prompt))
            put("n", JsonPrimitive(1))
            if (size.isNotBlank()) put("size", JsonPrimitive(size))
            // 空值和 auto 交给服务端默认，不发送，避免不认识该字段的模型拒绝请求。
            (request.quality ?: config.quality).trim().takeIf { it.isNotEmpty() && it != "auto" }?.let { put("quality", JsonPrimitive(it)) }
            if (background != null && background != "auto") put("background", JsonPrimitive(background))
            if (format != null) put("output_format", JsonPrimitive(format))
        }
        val body = if (editing) {
            MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                fields.forEach { (key, value) -> addFormDataPart(key, value.jsonPrimitive.content) }
                readReferenceImages(request.referenceFiles).forEachIndexed { index, (type, bytes) ->
                    addFormDataPart("image[]", "reference-${index + 1}.${type.ext}", bytes.toRequestBody(type.mime.toMediaType()))
                }
            }.build()
        } else fields.toString().toRequestBody(IMG_JSON_MEDIA)

        val reqBuilder = Request.Builder()
            .url(url)
            .post(body)
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        val raw = httpClient.imageResponse(reqBuilder.build()) { resp ->
            if (editing && resp.code == 404) {
                throw ImageServiceFailure("OpenAI 未找到改图接口（HTTP 404），请检查模型和转发地址。", resp.code)
            }
            if (!resp.isSuccessful) throw ImageServiceFailure("OpenAI 生图失败 HTTP ${resp.code}", resp.code)
            resp.body.string()
        }
        val obj = AgentJson.parseToJsonElement(raw).jsonObject
        val item = obj["data"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw ImageServiceFailure("生图响应缺少 data 字段")
        val revised = item["revised_prompt"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val b64 = item["b64_json"]?.jsonPrimitive?.contentOrNull
        val bytes = if (!b64.isNullOrBlank()) {
            decodeStrictBase64(b64)
        } else {
            val imgUrl = item["url"]?.jsonPrimitive?.contentOrNull
                ?: throw ImageServiceFailure("生图响应缺少 b64_json 或 url")
            downloadBytes(imgUrl)
        }
        val detected = detectAndVerifyImageType(bytes, format)
        val att = saveAttachment(bytes, detected)
        return GeneratedImageResult(attachments = listOf(att), revisedPrompt = revised)
    }

    // ---------- 2. GPT Responses image_generation tool ----------

    private suspend fun generateGptResponses(config: ImageGenConfig, request: ImageGenRequest): GeneratedImageResult {
        val url = config.generationUrl()
        require(config.apiKey.isNotBlank()) { "GPT 绘图缺少 API Key" }

        val refs = encodeReferences(request.referenceFiles)
        val body = buildGptResponsesBody(config, request, refs)

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .post(body.toString().toRequestBody(IMG_JSON_MEDIA))
            .build()

        val sources = httpClient.imageResponse(req) { resp ->
            if (!resp.isSuccessful) throw ImageServiceFailure("GPT 绘图失败 HTTP ${resp.code}", resp.code)
            readResponseImages(resp.body.source())
        }
        val attachments = sources.take(request.maxImages ?: sources.size).map { source ->
            val bytes = if (source.startsWith("http://") || source.startsWith("https://")) {
                downloadBytes(source)
            } else {
                decodeStrictBase64(source.replace(Regex("^data:image/[\\w.+-]+;base64,", RegexOption.IGNORE_CASE), ""))
            }
            saveAttachment(bytes, detectAndVerifyImageType(bytes, request.outputFormat?.lowercase(Locale.ROOT)))
        }
        return GeneratedImageResult(attachments)
    }

    // ---------- 3. Gemini Native (Nano Banana / generateContent) ----------

    private suspend fun generateGemini(config: ImageGenConfig, request: ImageGenRequest): GeneratedImageResult {
        val url = config.generationUrl()
        require(config.apiKey.isNotBlank()) { "Gemini 原生绘图缺少 API Key" }

        val refs = encodeReferences(request.referenceFiles)
        val body = buildGeminiBody(request, refs, config)

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey.trim())
            .post(body.toString().toRequestBody(IMG_JSON_MEDIA))
            .build()

        val raw = httpClient.imageResponse(req) { resp ->
            if (!resp.isSuccessful) throw ImageServiceFailure("Gemini 生图失败 HTTP ${resp.code}", resp.code)
            resp.body.string()
        }
        val (images, note) = extractGeminiImages(raw, request.outputFormat?.lowercase(Locale.ROOT), request.maxImages)
        val attachments = images.map { (bytes, detected) -> saveAttachment(bytes, detected) }
        return GeneratedImageResult(attachments = attachments, revisedPrompt = note)
    }

    // ---------- 4. NovelAI ----------

    private suspend fun generateNovelAi(
        config: ImageGenConfig,
        request: ImageGenRequest,
        portrait: MessageAttachment?,
    ): GeneratedImageResult {
        val url = config.generationUrl()
        val token = config.apiKey.trim()
        require(token.isNotEmpty()) { "NovelAI 缺少 Token" }

        val png = portrait?.let { prepareNovelPortrait(it, config.novelStream) }
        val portraitData = png?.let { if (config.novelStream) NOVEL_PORTRAIT_PART else Base64.getEncoder().encodeToString(it) }
        val seed = request.seed ?: randomUint32()
        val json = buildNovelAiBody(config, request, seed, portraitData).toString().toRequestBody(RAW_JSON_MEDIA)
        val body = if (config.novelStream) MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("request", "blob", json)
            .apply { if (png != null) addFormDataPart(NOVEL_PORTRAIT_PART, "blob", png.toRequestBody("image/png".toMediaType())) }
            .build() else json

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", NOVELAI_UA)
            .post(body)
            .build()

        val bytes = httpClient.imageResponse(req) { resp ->
            if (resp.code == 404) {
                throw ImageServiceFailure("NovelAI 未找到绘图接口（HTTP 404），请检查反代是否转发了 ${config.novelPath}。", resp.code)
            }
            if (resp.code == 402) throw ImageServiceFailure("NovelAI 点数不足（HTTP 402），未自动重试。", resp.code)
            if (!resp.isSuccessful) throw ImageServiceFailure("NovelAI 生图失败 HTTP ${resp.code}", resp.code)
            if (config.novelStream) MsgPackDecoder.extractNovelAiFinalPng(resp.body.byteStream())
            else readNovelImage(resp.body.source())
        }
        val detected = if (config.novelStream) detectAndVerifyImageType(bytes, "png") else detectStaticImageType(bytes)
        val att = saveAttachment(bytes, detected)
        return GeneratedImageResult(attachments = listOf(att))
    }

    // ---------- 5. Comfly / ComfyUI API Workflow ----------

    private suspend fun generateComfly(config: ImageGenConfig, request: ImageGenRequest): GeneratedImageResult {
        val base = config.imageApiBase()
        require(config.comflyWorkflowJson.isNotBlank()) { "请在「设置 → 图片生成」中导入或填写 Comfly 工作流 JSON（API 格式）。" }

        val authHeader = buildBasicAuthHeader(config.apiKey)
        val seed = request.seed ?: randomUint32()
        val (patchedGraph, saveNodeId) = patchComflyGraph(
            workflowJson = config.comflyWorkflowJson,
            nodeMapJson = config.comflyNodeMapJson,
            defaultSize = config.size.ifBlank { ImageGenProvider.COMFLY.defaultSize },
            request = request,
            seed = seed,
        )

        val submitBody = buildJsonObject { put("prompt", patchedGraph) }.toString()
        val submitReq = Request.Builder()
            .url(base.imageRoute("/prompt"))
            .apply { if (authHeader != null) header("Authorization", authHeader) }
            .post(submitBody.toRequestBody(IMG_JSON_MEDIA))
            .build()

        val promptId = httpClient.imageResponse(submitReq) { resp ->
            if (!resp.isSuccessful) throw ImageServiceFailure("Comfly 提交任务失败 HTTP ${resp.code}", resp.code)
            val raw = resp.body.string()
            AgentJson.parseToJsonElement(raw).jsonObject["prompt_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw ImageServiceFailure("Comfly 未返回 prompt_id")
        }

        val deadlineMs = System.currentTimeMillis() + 300_000L
        while (System.currentTimeMillis() < deadlineMs) {
            currentCoroutineContext().ensureActive()
            delay(500)
            val histReq = Request.Builder()
                .url(base.imageRoute("/history"))
                .apply { if (authHeader != null) header("Authorization", authHeader) }
                .get()
                .build()
            val histObj = httpClient.imageResponse(histReq) { resp ->
                if (!resp.isSuccessful) throw ImageServiceFailure("Comfly 查询进度失败 HTTP ${resp.code}")
                val raw = resp.body.string()
                AgentJson.parseToJsonElement(raw).jsonObject
            }
            val item = histObj[promptId]?.jsonObject ?: continue
            val status = item["status"]?.jsonObject
            if (status?.get("status_str")?.jsonPrimitive?.contentOrNull == "error") {
                throw ImageServiceFailure("Comfly 工作流执行报错")
            }
            val imagesArr = item["outputs"]?.jsonObject
                ?.get(saveNodeId)?.jsonObject
                ?.get("images")?.jsonArray
            if (!imagesArr.isNullOrEmpty()) {
                val attachments = imagesArr.take(request.maxImages ?: imagesArr.size).map { elem ->
                    val imgObj = elem.jsonObject
                    val filename = imgObj["filename"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: throw ImageServiceFailure("Comfly 输出缺少 filename")
                    val subfolder = imgObj["subfolder"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val type = imgObj["type"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "output"
                    val viewUrl = base.imageRoute("/view").newBuilder()
                        .addQueryParameter("filename", filename)
                        .addQueryParameter("subfolder", subfolder)
                        .addQueryParameter("type", type)
                        .build()
                    val viewReq = Request.Builder()
                        .url(viewUrl)
                        .apply { if (authHeader != null) header("Authorization", authHeader) }
                        .get()
                        .build()
                    val bytes = httpClient.imageResponse(viewReq) { r ->
                        if (!r.isSuccessful) throw ImageServiceFailure("Comfly 下载成图失败 HTTP ${r.code}")
                        r.body.bytes()
                    }
                    val detected = detectAndVerifyImageType(bytes, expectedFormat = null)
                    saveAttachment(bytes, detected)
                }
                return GeneratedImageResult(attachments = attachments)
            }
            if (status?.get("completed")?.jsonPrimitive?.booleanOrNull == true) {
                throw ImageServiceFailure("Comfly 任务已完成，但指定 save_image 节点（$saveNodeId）未产出图片")
            }
        }
        throw ImageServiceFailure("等待 Comfly 出图超时（300 秒）")
    }

    // ---------- Helpers ----------

    private fun encodeReferences(files: List<MessageAttachment>): List<EncodedReferenceImage> =
        readReferenceImages(files).map { (type, bytes) -> EncodedReferenceImage(type.mime, Base64.getEncoder().encodeToString(bytes)) }

    private fun readReferenceImages(files: List<MessageAttachment>): List<Pair<ImageFileFormat, ByteArray>> {
        var remaining = MessageAttachment.MAX_BYTES
        return files.map { attachment ->
            val bytes = readReferenceFile(attachment, remaining)
            remaining -= bytes.size
            detectStaticImageType(bytes) to bytes
        }
    }

    private fun readReferenceFile(attachment: MessageAttachment, limit: Long): ByteArray {
        fun checkSize(size: Long) {
            if (size > limit) throw ImageServiceFailure("参考图超过大小上限，请缩小图片或减少张数。")
        }
        checkSize(attachment.sizeBytes)
        val bytes = attachment.contentSource?.invoke() ?: File(attachment.localPath).let { file ->
            if (!file.isFile) throw ImageServiceFailure("参考图已不可读取，请重新选择图片。")
            checkSize(file.length())
            file.readBytes()
        }
        checkSize(bytes.size.toLong())
        return bytes
    }

    private suspend fun prepareNovelPortrait(attachment: MessageAttachment, v5: Boolean): ByteArray {
        val renderer = novelPortraitRenderer ?: throw ImageServiceFailure("当前设备不能转换 NovelAI 角色主图。")
        val png = try {
            val source = readReferenceFile(attachment, NOVEL_PORTRAIT_MAX_BYTES.toLong())
            detectStaticImageType(source)
            renderer.render(source) { width, height -> novelPortraitLayout(width, height, v5) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw ImageServiceFailure(NOVEL_PORTRAIT_READ_ERROR)
        }
        currentCoroutineContext().ensureActive()
        if (ImageFileFormat.detect(png) != ImageFileFormat.PNG || png.size > NOVEL_PORTRAIT_MAX_BYTES) {
            throw ImageServiceFailure(NOVEL_PORTRAIT_READ_ERROR)
        }
        return png
    }

    private suspend fun downloadBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).get().build()
        return downloads.imageResponse(req) { resp ->
            if (!resp.isSuccessful) throw ImageServiceFailure("下载生成图片失败 HTTP ${resp.code}")
            resp.body.bytes()
        }
    }

    private suspend fun saveAttachment(bytes: ByteArray, detected: ImageFileFormat): MessageAttachment {
        currentCoroutineContext().ensureActive()
        val name = "dalapp_img_${UUID.randomUUID().toString().take(8)}.${detected.ext}"
        saveImage?.let { return it(name, detected.mime, bytes) }
        val file = File(checkNotNull(outputDir), name)
        file.writeBytes(bytes)
        return MessageAttachment(
            name = file.name,
            mimeType = detected.mime,
            localPath = file.absolutePath,
            kind = AttachmentKind.IMAGE,
            sizeBytes = file.length(),
        )
    }

    private fun randomUint32(): Long = (secureRandom.nextInt().toLong() and 0xFFFF_FFFFL)

    // ---------- Agent Tool ----------

    fun createTool(
        configProvider: () -> ImageGenConfig,
        conversationImagesProvider: () -> List<MessageAttachment> = { emptyList() },
    ): AgentTool = object : AgentTool {
        override val definition: ToolDefinition
            get() {
                val cfg = configProvider()
                val referenceLimit = cfg.referenceLimit
                val refHint = if (referenceLimit > 0) {
                    "To edit images already shared or generated in this conversation, pass use_recent_images or reference_names."
                } else {
                    "The configured model generates from text."
                }
                return ToolDefinition(
                    name = IMAGE_GENERATE_TOOL_NAME,
                    description = "Generate an image using ${cfg.provider.labelZh}. $refHint " +
                        "Returns attachments, fileName (first image), fileNames, count, mimeType (first image), and revisedPrompt when provided. " +
                        "A network error can leave billing unconfirmed; a repeat request requires the user's decision.",
                    parametersSchema = buildJsonObject {
                        put("type", JsonPrimitive("object"))
                        put(
                            "properties",
                            buildJsonObject {
                                put("prompt", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Detailed visual prompt")) })
                                put("negative", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional negative prompt (NovelAI / Comfly)")) })
                                put("size", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional WxH size e.g. 1024x1024, 1216x832, or auto")) })
                                put("aspect_ratio", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional Gemini aspect ratio e.g. 1:1, 16:9, 3:4, 9:16")) })
                                put("image_size", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional Gemini resolution tier: 1K, 2K, 4K, or custom WxH")) })
                                put("quality", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional GPT Responses quality: auto, low, medium, high, xhigh, max")) })
                                put("background", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional background: auto, opaque, transparent (transparent yields RGBA PNG)")) })
                                put("output_format", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional format: png, jpeg, webp, or gif (GPT Responses animation only)")) })
                                put("thinking_level", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional Gemini thinking level: minimal, medium, high")) })
                                put("frame_count", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("GIF frame count (2-16), only when output_format is gif")) })
                                put("frame_duration_ms", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("GIF frame duration in ms (20-2000), only when output_format is gif")) })
                                put("steps", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("Optional sampling steps (NovelAI / Comfly)")) })
                                put("cfg", buildJsonObject { put("type", JsonPrimitive("number")); put("description", JsonPrimitive("Optional CFG scale (NovelAI / Comfly)")) })
                                put("seed", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("Optional uint32 seed (NovelAI / Comfly)")) })
                                put("sampler", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional sampler name (NovelAI / Comfly)")) })
                                put("scheduler", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Optional scheduler name (NovelAI / Comfly)")) })
                                if (referenceLimit > 0) {
                                    put("use_recent_images", buildJsonObject {
                                        put("type", JsonPrimitive("integer")); put("minimum", JsonPrimitive(1)); put("maximum", JsonPrimitive(referenceLimit))
                                        put("description", JsonPrimitive("Use up to this many of the latest conversation images. Omit when naming specific files."))
                                    })
                                    put("reference_names", buildJsonObject {
                                        put("type", JsonPrimitive("array")); put("maxItems", JsonPrimitive(referenceLimit))
                                        put("items", buildJsonObject { put("type", JsonPrimitive("string")) })
                                        put("description", JsonPrimitive("Conversation attachment filenames, in the order they should be used."))
                                    })
                                }
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("prompt")) })
                    },
                    readOnly = false,
                )
            }

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val prompt = arguments["prompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val config = configProvider()
            val refFiles = resolveReferenceFiles(arguments, conversationImagesProvider(), config.referenceLimit)
            val req = ImageGenRequest(
                prompt = prompt,
                negative = arguments["negative"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                size = arguments["size"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                aspectRatio = arguments["aspect_ratio"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                imageSize = arguments["image_size"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                quality = arguments["quality"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                background = arguments["background"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                outputFormat = arguments["output_format"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                thinkingLevel = arguments["thinking_level"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                frameCount = arguments["frame_count"]?.jsonPrimitive?.intOrNull,
                frameDurationMs = arguments["frame_duration_ms"]?.jsonPrimitive?.intOrNull,
                steps = arguments["steps"]?.jsonPrimitive?.intOrNull,
                cfg = arguments["cfg"]?.jsonPrimitive?.doubleOrNull,
                seed = arguments["seed"]?.jsonPrimitive?.longOrNull,
                sampler = arguments["sampler"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                scheduler = arguments["scheduler"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                referenceFiles = refFiles,
            )
            val result = generate(config, req)
            val names = result.attachments.map { it.name }
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("fileName", JsonPrimitive(result.attachment.name))
                    put("fileNames", buildJsonArray { names.forEach { add(JsonPrimitive(it)) } })
                    put("count", JsonPrimitive(result.attachments.size))
                    put("mimeType", JsonPrimitive(result.attachment.mimeType))
                    if (result.revisedPrompt.isNotBlank()) put("revisedPrompt", JsonPrimitive(result.revisedPrompt))
                }.toString(),
                summary = if (result.attachments.size == 1) {
                    "已生成图片 ${result.attachment.name}"
                } else {
                    "已生成 ${result.attachments.size} 张图片"
                },
                attachments = result.attachments,
            )
        }
    }

    private fun resolveReferenceFiles(arguments: JsonObject, available: List<MessageAttachment>, referenceLimit: Int): List<MessageAttachment> {
        val byNames = arguments["reference_names"]?.let { elem ->
            (elem as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        }.orEmpty()
        if (byNames.isNotEmpty()) {
            return byNames.map { name ->
                val match = available.lastOrNull { it.name.equals(name, ignoreCase = true) || File(it.localPath).name.equals(name, ignoreCase = true) }
                    ?: throw IllegalArgumentException("当前对话中找不到名为「$name」的图片附件")
                match
            }
        }
        val recentCount = arguments["use_recent_images"]?.jsonPrimitive?.intOrNull ?: 0
        if (recentCount > 0) {
            require(referenceLimit > 0) { IMAGE_EDIT_UNSUPPORTED }
            require(recentCount <= referenceLimit) { referenceLimitMessage(referenceLimit) }
            require(available.isNotEmpty()) { "当前对话里还没有可引用的图片" }
            return available.takeLast(recentCount)
        }
        return emptyList()
    }

    companion object {
        private val VALID_GEMINI_ASPECT_RATIOS = ImageGenChoices.GEMINI_ASPECT_RATIOS.toSet()
        private val VALID_GEMINI_TIERS = ImageGenChoices.GEMINI_TIERS.toSet()
        private val VALID_BACKGROUNDS = ImageGenChoices.BACKGROUNDS.toSet()
        private val VALID_THINKING_LEVELS = ImageGenChoices.GEMINI_THINKING_LEVELS.toSet()
        private val VALID_GPT_QUALITIES = ImageGenChoices.GPT_QUALITIES.toSet()
        private val VALID_GPT_FORMATS = ImageGenChoices.GPT_FORMATS.toSet()
        private val WXH_REGEX = Regex("""^([1-9]\d*)x([1-9]\d*)$""")

        internal fun buildGptResponsesBody(
            config: ImageGenConfig,
            request: ImageGenRequest,
            refs: List<EncodedReferenceImage>,
        ): JsonObject {
            val mainModel = config.mainModel.trim().ifEmpty { "gpt-6-luna" }
            val imageModel = config.imageModel
            val format = request.outputFormat?.lowercase(Locale.ROOT) ?: "png"
            require(format in VALID_GPT_FORMATS) { "GPT 绘图仅支持 png / jpeg / webp / gif 格式" }
            val isGif = format == "gif"
            val background = (request.background ?: config.defaultBackgroundFor(format))?.lowercase(Locale.ROOT)
            if (background != null) {
                require(background in VALID_BACKGROUNDS) { "background 仅支持 auto / opaque / transparent" }
                require(!(background == "transparent" && format !in setOf("png", "webp"))) {
                    "透明背景仅支持 png 或 webp 输出"
                }
            }
            val quality = (request.quality ?: config.quality).lowercase(Locale.ROOT).ifEmpty { "high" }
            require(quality in VALID_GPT_QUALITIES) { "quality 必须是 auto/low/medium/high/xhigh/max 之一" }
            val size = request.size?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (isGif) "512x512" else config.size.trim().ifEmpty { "1024x1024" }

            val frameCount = if (isGif) (request.frameCount ?: 8).also { require(it in 2..16) { "GIF 帧数需在 2–16 之间" } } else null
            val frameDurationMs = if (isGif) (request.frameDurationMs ?: 150).also { require(it in 20..2000) { "GIF 每帧时长需在 20–2000 毫秒之间" } } else null

            return buildJsonObject {
                put("model", JsonPrimitive(mainModel))
                put(
                    "input",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", JsonPrimitive("user"))
                                put(
                                    "content",
                                    buildJsonArray {
                                        add(buildJsonObject { put("type", JsonPrimitive("input_text")); put("text", JsonPrimitive(request.oneOrMoreImagePrompt())) })
                                        refs.forEach { ref ->
                                            add(
                                                buildJsonObject {
                                                    put("type", JsonPrimitive("input_image"))
                                                    put("image_url", JsonPrimitive(ref.dataUrl))
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    },
                )
                put(
                    "tools",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", JsonPrimitive("image_generation"))
                                put("action", JsonPrimitive(if (refs.isEmpty()) "generate" else "edit"))
                                put("model", JsonPrimitive(imageModel))
                                put("size", JsonPrimitive(size))
                                put("quality", JsonPrimitive(quality))
                                if (background != null) put("background", JsonPrimitive(background))
                                if (request.outputFormat != null || isGif) put("output_format", JsonPrimitive(format))
                                if (frameCount != null) put("frame_count", JsonPrimitive(frameCount))
                                if (frameDurationMs != null) put("frame_duration_ms", JsonPrimitive(frameDurationMs))
                            },
                        )
                    },
                )
                put("tool_choice", JsonPrimitive("required"))
                request.maxImages?.let { put("max_tool_calls", JsonPrimitive(it)) }
                put("stream", JsonPrimitive(true))
            }
        }

        internal fun buildGeminiBody(
            request: ImageGenRequest,
            refs: List<EncodedReferenceImage>,
            config: ImageGenConfig = ImageGenConfig(),
        ): JsonObject {
            val imageSize = request.imageSize?.trim()?.takeIf { it.isNotEmpty() }
                ?: config.size.trim().takeIf { it in VALID_GEMINI_TIERS }
            var isCustomWxH = false
            if (imageSize != null) {
                if (imageSize !in VALID_GEMINI_TIERS) {
                    val m = WXH_REGEX.matchEntire(imageSize)
                        ?: throw IllegalArgumentException("Gemini image_size 必须是 1K/2K/4K/8K 或 宽x高（如 1536x768）")
                    val w = m.groupValues[1].toInt()
                    val h = m.groupValues[2].toInt()
                    val longest = maxOf(w, h)
                    val shortest = minOf(w, h)
                    require(shortest >= 512 && longest <= 2048) { "自定义尺寸每边需在 512–2048 之间" }
                    require(longest <= shortest * 8) { "自定义尺寸宽高比需在 1:8 至 8:1 之间" }
                    val pixels = w.toLong() * h.toLong()
                    require(pixels in 262_144L..4_194_304L) { "自定义尺寸总像素需在 262144–4194304 之间" }
                    isCustomWxH = true
                }
            }
            // 设置页的默认比例只在调用方没有指定比例、也没有给出自定义宽高时生效。
            val aspectRatio = request.aspectRatio?.trim()?.takeIf { it.isNotEmpty() }
                ?: config.aspectRatio.trim().takeIf { it.isNotEmpty() && !isCustomWxH }
            if (aspectRatio != null) {
                require(aspectRatio in VALID_GEMINI_ASPECT_RATIOS) { "不支持的画幅比例：$aspectRatio" }
                require(!isCustomWxH) { "aspect_ratio 与自定义 宽x高 image_size 互斥" }
            }
            val background = request.background?.lowercase(Locale.ROOT)
            if (background != null) {
                require(background in VALID_BACKGROUNDS) { "background 仅支持 auto / opaque / transparent" }
            }
            val outputFormat = request.outputFormat?.lowercase(Locale.ROOT)
            if (outputFormat != null) {
                require(outputFormat in setOf("png", "jpeg")) { "Gemini 仅支持 png / jpeg 输出格式" }
                require(!(background == "transparent" && outputFormat == "jpeg")) { "透明背景不能与 jpeg 同时使用" }
            }
            val thinkingLevel = request.thinkingLevel?.lowercase(Locale.ROOT)
            if (thinkingLevel != null) {
                require(thinkingLevel in VALID_THINKING_LEVELS) { "thinking_level 仅支持 minimal / medium / high" }
            }

            val imageConfig = buildJsonObject {
                if (aspectRatio != null) put("aspectRatio", JsonPrimitive(aspectRatio))
                if (imageSize != null) put("imageSize", JsonPrimitive(imageSize))
                if (background != null) put("background", JsonPrimitive(background.uppercase(Locale.ROOT)))
            }

            return buildJsonObject {
                put(
                    "contents",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", JsonPrimitive("user"))
                                put(
                                    "parts",
                                    buildJsonArray {
                                        refs.forEach { ref ->
                                            add(
                                                buildJsonObject {
                                                    put(
                                                        "inlineData",
                                                        buildJsonObject {
                                                            put("mimeType", JsonPrimitive(ref.mime))
                                                            put("data", JsonPrimitive(ref.base64))
                                                        },
                                                    )
                                                },
                                            )
                                        }
                                        add(buildJsonObject { put("text", JsonPrimitive(request.oneOrMoreImagePrompt())) })
                                    },
                                )
                            },
                        )
                    },
                )
                put(
                    "generationConfig",
                    buildJsonObject {
                        put("responseModalities", buildJsonArray { add(JsonPrimitive("IMAGE")) })
                        if (thinkingLevel != null) {
                            put(
                                "thinkingConfig",
                                buildJsonObject {
                                    put("thinkingLevel", JsonPrimitive(thinkingLevel.uppercase(Locale.ROOT)))
                                    put("includeThoughts", JsonPrimitive(false))
                                },
                            )
                        }
                        if (imageConfig.isNotEmpty()) put("imageConfig", imageConfig)
                        if (outputFormat != null) {
                            put(
                                "responseFormat",
                                buildJsonObject {
                                    put(
                                        "image",
                                        buildJsonObject {
                                            put("mimeType", JsonPrimitive(if (outputFormat == "png") "IMAGE_PNG" else "IMAGE_JPEG"))
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }

        internal fun extractGeminiImages(raw: String, expectedFormat: String?, maxImages: Int? = null): Pair<List<Pair<ByteArray, ImageFileFormat>>, String> {
            val obj = runCatching { AgentJson.parseToJsonElement(raw).jsonObject }
                .getOrElse { throw ImageServiceFailure("Gemini 响应无法解析") }
            if (obj["error"] != null && obj["error"] !is kotlinx.serialization.json.JsonNull) {
                throw ImageServiceFailure("Gemini 生图返回错误")
            }
            val block = obj["promptFeedback"]?.jsonObject?.get("blockReason")?.jsonPrimitive?.contentOrNull
            if (!block.isNullOrBlank() && block != "BLOCK_REASON_UNSPECIFIED") {
                throw ImageServiceFailure("Gemini 拒绝了这次绘图请求。")
            }
            val candidates = obj["candidates"]?.jsonArray ?: throw ImageServiceFailure("Gemini 响应缺少候选内容")
            val parts = candidates.flatMap { element ->
                val candidate = element.jsonObject
                val reason = candidate["finishReason"]?.jsonPrimitive?.contentOrNull
                if (reason != null && reason != "STOP" && reason != "FINISH_REASON_UNSPECIFIED") emptyList()
                else candidate["content"]?.jsonObject?.get("parts")?.jsonArray.orEmpty()
            }

            val note = StringBuilder()
            val images = mutableListOf<Pair<ByteArray, ImageFileFormat>>()
            for (partElem in parts) {
                val part = partElem.jsonObject
                if (part["thought"]?.jsonPrimitive?.booleanOrNull == true) continue
                part["text"]?.jsonPrimitive?.contentOrNull?.let { note.append(it) }
                if (maxImages != null && images.size >= maxImages) continue
                val inline = part["inlineData"]?.jsonObject ?: part["inline_data"]?.jsonObject ?: continue
                val data = inline["data"]?.jsonPrimitive?.contentOrNull ?: continue
                val bytes = decodeStrictBase64(data)
                val detected = detectAndVerifyImageType(bytes, expectedFormat)
                images.add(bytes to detected)
            }
            if (images.isEmpty()) throw ImageServiceFailure("Gemini 响应未包含图片数据")
            return images to note.toString().trim()
        }

        internal fun buildNovelAiBody(
            config: ImageGenConfig,
            request: ImageGenRequest,
            seed: Long,
            portraitData: String? = null,
        ): JsonObject {
            val model = config.novelModel
            val v5 = config.novelStream
            val medium = model == ImageGenChoices.NOVELAI_MEDIUM
            val (width, height) = parseWxH(request.size ?: config.size.ifBlank { ImageGenProvider.NOVELAI.defaultSize })
            val steps = if (medium) ImageGenChoices.MEDIUM_STEPS else request.steps ?: config.novelAiSteps
            require(steps > 0 && seed in 0L..0xffff_ffffL)
            val scale = (request.cfg ?: config.novelAiScale).also { require(it.isFinite() && it >= 0.0) { "cfg 必须为非负数值" } }
            val sampler = if (medium) ImageGenChoices.MEDIUM_SAMPLER else (request.sampler ?: config.novelAiSampler).trim().ifEmpty { "k_euler_ancestral" }
            val scheduler = (request.scheduler ?: config.novelAiScheduler).trim().ifEmpty { "karras" }
            val negative = request.negative

            return buildJsonObject {
                put("action", JsonPrimitive("generate"))
                put("input", JsonPrimitive(request.prompt))
                put("model", JsonPrimitive(model))
                if (v5) put("use_new_shared_trial", JsonPrimitive(true))
                put(
                    "parameters",
                    buildJsonObject params@{
                        if (portraitData != null) novelPortraitParameters(portraitData).forEach { (key, value) -> put(key, value) }
                        put("width", JsonPrimitive(width))
                        put("height", JsonPrimitive(height))
                        put("scale", JsonPrimitive(scale))
                        put("seed", JsonPrimitive(seed))
                        put("sampler", JsonPrimitive(sampler))
                        put("noise_schedule", JsonPrimitive(scheduler))
                        put("steps", JsonPrimitive(steps))
                        put("n_samples", JsonPrimitive(1))
                        put("dynamic_thresholding", JsonPrimitive(false))
                        put("negative_prompt", JsonPrimitive(negative))
                        if (v5) {
                            put("ucPresetId", JsonPrimitive("none"))
                            put("qualityPresetId", JsonPrimitive("none"))
                            put("stream", JsonPrimitive("msgpack"))
                            put("straight_alpha", JsonPrimitive(true))
                            put("add_original_image", JsonPrimitive(true))
                            put("inpaintImg2ImgStrength", JsonPrimitive(1))
                        } else {
                            put("ucPreset", JsonPrimitive(0))
                            if (model in ImageGenChoices.novelV3Models) {
                                put("sm", JsonPrimitive(false))
                                put("sm_dyn", JsonPrimitive(false))
                                return@params
                            }
                            put("qualityToggle", JsonPrimitive(true))
                            put("skip_cfg_above_sigma", kotlinx.serialization.json.JsonNull)
                        }
                        put("params_version", JsonPrimitive(if (v5) 4 else 3))
                        put("autoSmea", JsonPrimitive(false))
                        put("cfg_rescale", JsonPrimitive(0))
                        put("controlnet_strength", JsonPrimitive(1))
                        put("legacy", JsonPrimitive(false))
                        put("legacy_v3_extend", JsonPrimitive(false))
                        put("use_coords", JsonPrimitive(v5))
                        put("legacy_uc", JsonPrimitive(false))
                        put("normalize_reference_strength_multiple", JsonPrimitive(true))
                        put("deliberate_euler_ancestral_bug", JsonPrimitive(false))
                        put("prefer_brownian", JsonPrimitive(true))
                        put("image_format", JsonPrimitive("png"))
                        put("characterPrompts", buildJsonArray {})
                        put(
                            "v4_prompt",
                            buildJsonObject {
                                put(
                                    "caption",
                                    buildJsonObject {
                                        put("base_caption", JsonPrimitive(request.prompt))
                                        put("char_captions", buildJsonArray {})
                                    },
                                )
                                put("use_coords", JsonPrimitive(v5))
                                put("use_order", JsonPrimitive(true))
                            },
                        )
                        put(
                            "v4_negative_prompt",
                            buildJsonObject {
                                put(
                                    "caption",
                                    buildJsonObject {
                                        put("base_caption", JsonPrimitive(negative))
                                        put("char_captions", buildJsonArray {})
                                    },
                                )
                                put("legacy_uc", JsonPrimitive(false))
                            },
                        )
                    },
                )
            }
        }

        internal fun patchComflyGraph(
            workflowJson: String,
            nodeMapJson: String,
            defaultSize: String,
            request: ImageGenRequest,
            seed: Long,
        ): Pair<JsonObject, String> {
            require(seed in 0L..0xffff_ffffL)
            val rawGraph = ComflyWorkflow.readGraph(workflowJson)
            val nodeMap = ComflyWorkflow.parseMap(nodeMapJson.ifBlank { DEFAULT_COMFLY_NODE_MAP })
            val targets = ComflyWorkflow.resolve(ComflyWorkflow.nodes(rawGraph), nodeMap)
            val rebuilt = rawGraph.toMutableMap()

            fun patch(role: ComflyRole, value: JsonPrimitive, inputOverride: String? = null) {
                val target = targets.getValue(role)
                val input = inputOverride ?: requireNotNull(target.input)
                val node = rebuilt.getValue(target.nodeId).jsonObject
                val inputs = node.getValue("inputs").jsonObject
                require(ComflyWorkflow.writableScalar(inputs[input]) != null) {
                    "节点 ${target.nodeId} 的 inputs 中不存在可写标量字段 $input"
                }
                val updatedInputs = JsonObject(inputs + (input to value))
                rebuilt[target.nodeId] = JsonObject(node + ("inputs" to updatedInputs))
            }

            val (width, height) = parseWxH(request.size ?: defaultSize)
            patch(ComflyRole.POSITIVE, JsonPrimitive(request.prompt))
            patch(ComflyRole.WIDTH, JsonPrimitive(width))
            patch(ComflyRole.HEIGHT, JsonPrimitive(height))
            patch(ComflyRole.SEED, JsonPrimitive(seed))
            if (request.negative.isNotEmpty()) {
                require(ComflyRole.NEGATIVE in targets) { "提供负面提示词时必须映射负面提示词节点" }
                patch(ComflyRole.NEGATIVE, JsonPrimitive(request.negative))
            }
            request.steps?.let {
                require(it > 0) { "steps 必须为正整数" }
                patch(ComflyRole.SEED, JsonPrimitive(it), "steps")
            }
            request.cfg?.let {
                require(it.isFinite() && it >= 0.0) { "cfg 必须为非负数值" }
                patch(ComflyRole.SEED, JsonPrimitive(it), "cfg")
            }
            request.sampler?.takeIf { it.isNotBlank() }?.let {
                patch(ComflyRole.SEED, JsonPrimitive(it), "sampler_name")
            }
            request.scheduler?.takeIf { it.isNotBlank() }?.let {
                patch(ComflyRole.SEED, JsonPrimitive(it), "scheduler")
            }

            return JsonObject(rebuilt) to targets.getValue(ComflyRole.SAVE_IMAGE).nodeId
        }

        internal fun buildBasicAuthHeader(rawAuth: String): String? {
            val trimmed = rawAuth.trim()
            if (trimmed.isEmpty()) return null
            val idx = trimmed.indexOf(':')
            require(idx > 0) { "Comfly 认证凭据格式应为 username:password" }
            val encoded = Base64.getEncoder().encodeToString(trimmed.toByteArray(Charsets.UTF_8))
            return "Basic $encoded"
        }

        internal fun parseWxH(raw: String): Pair<Int, Int> {
            val m = WXH_REGEX.matchEntire(raw.trim())
                ?: throw IllegalArgumentException("尺寸格式必须为 宽x高（如 1024x1024），当前为：$raw")
            return m.groupValues[1].toInt() to m.groupValues[2].toInt()
        }

        internal fun detectAndVerifyImageType(bytes: ByteArray, expectedFormat: String?): ImageFileFormat {
            val detected = ImageFileFormat.detect(bytes)
                ?: throw ImageServiceFailure("无法识别返回的图片格式")
            if (detected == ImageFileFormat.GIF && countGifFrames(bytes) < 2) {
                throw ImageServiceFailure("返回的 GIF 不完整或不足 2 帧")
            }
            if (expectedFormat != null) {
                val expectedExt = if (expectedFormat == "jpeg") "jpg" else expectedFormat
                if (detected.ext != expectedExt) {
                    throw ImageServiceFailure("返回图片格式（${detected.ext}）与要求的格式（$expectedFormat）不符")
                }
            }
            return detected
        }

        private fun detectStaticImageType(bytes: ByteArray): ImageFileFormat =
            ImageFileFormat.detect(bytes)?.takeUnless { it == ImageFileFormat.GIF }
                ?: throw ImageServiceFailure("参考图必须是 PNG、JPEG 或 WebP 图片")

        /** 按 GIF 块结构遍历帧数，避免把压缩数据里的 0x2C 误判为图像分隔符。 */
        private fun countGifFrames(bytes: ByteArray): Int {
            var pos = 6
            fun take(n: Int): Int {
                if (pos + n > bytes.size) throw ImageServiceFailure("GIF 数据截断")
                val start = pos
                pos += n
                return start
            }
            fun u8(): Int = bytes[take(1)].toInt() and 0xFF
            fun skipPalette(flags: Int) {
                if ((flags and 0x80) != 0) take(3 * (2 shl (flags and 0x07)))
            }
            fun skipSubBlocks() {
                while (true) {
                    val len = u8()
                    if (len == 0) break
                    take(len)
                }
            }
            take(4) // logical screen width/height
            val gctFlags = u8()
            take(2) // bg color + aspect
            skipPalette(gctFlags)
            var frames = 0
            while (pos < bytes.size) {
                when (u8()) {
                    0x3B -> return frames
                    0x21 -> {
                        take(1) // extension label
                        skipSubBlocks()
                    }

                    0x2C -> {
                        take(8) // left, top, width, height
                        skipPalette(u8())
                        take(1) // LZW min code size
                        skipSubBlocks()
                        frames++
                    }

                    else -> throw ImageServiceFailure("GIF 结构损坏")
                }
            }
            throw ImageServiceFailure("GIF 缺少结束标记")
        }

        private fun decodeStrictBase64(raw: String): ByteArray {
            val cleaned = raw.replace(Regex("[ \t\r\n]"), "")
            if (cleaned.isEmpty()) throw ImageServiceFailure("图片 Base64 数据为空")
            return runCatching { Base64.getDecoder().decode(cleaned) }
                .getOrElse { throw ImageServiceFailure("图片 Base64 解码失败") }
        }
    }
}
