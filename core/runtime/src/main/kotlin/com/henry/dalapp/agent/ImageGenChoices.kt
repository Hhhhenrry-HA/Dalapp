package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/** 各绘图后端参数的合法取值：请求校验与设置页选项共用这一处。 */
object ImageGenChoices {
    val GPT_SIZES = listOf("auto", "1024x1024", "1536x1024", "1024x1536")
    val GPT_QUALITIES = listOf("auto", "low", "medium", "high", "xhigh", "max")
    val OPENAI_IMAGE_QUALITIES = listOf("auto", "low", "medium", "high")
    val BACKGROUNDS = listOf("auto", "opaque", "transparent")
    val OPENAI_IMAGE_FORMATS = listOf("png", "jpeg", "webp")
    val GPT_FORMATS = OPENAI_IMAGE_FORMATS + "gif"
    internal val TRANSPARENT_STATIC_FORMATS = setOf("png", "webp")
    internal const val GIF_DEFAULT_SIZE = "512x512"
    internal val GIF_FRAMES = 2..16
    internal const val GIF_DEFAULT_FRAMES = 8
    internal val GIF_FRAME_DURATION_MS = 20..2000
    internal const val GIF_DEFAULT_FRAME_DURATION_MS = 150
    internal val GEMINI_FORMATS = listOf("png", "jpeg")
    internal val GEMINI_CUSTOM_SIDES = 512..2048
    internal const val GEMINI_CUSTOM_MAX_RATIO = 8
    internal val GEMINI_CUSTOM_PIXELS = 262_144L..4_194_304L
    internal val SEED_RANGE = 0L..0xffff_ffffL
    internal const val SAMPLING_MIN_STEPS = 1
    internal const val SAMPLING_MIN_CFG = 0.0
    val GEMINI_ASPECT_RATIOS = listOf("1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4", "9:16", "16:9", "21:9", "1:4", "4:1", "1:8", "8:1")
    val GEMINI_TIERS = listOf("1K", "2K", "4K", "8K")
    val GEMINI_THINKING_LEVELS = listOf("minimal", "medium", "high")
    const val NOVELAI_MEDIUM = "nai-diffusion-5-full-medium"
    const val MEDIUM_STEPS = 14
    const val MEDIUM_SAMPLER = "k_euler_ancestral"
    internal val novelV5Models = listOf("nai-diffusion-5-full", NOVELAI_MEDIUM, "nai-diffusion-5-curated")
    internal val novelV3Models = listOf("nai-diffusion-3", "nai-diffusion-furry-3")
    internal val novelV45Models = listOf("nai-diffusion-4-5-full", "nai-diffusion-4-5-curated")
    val NOVELAI_MODELS = novelV5Models + novelV45Models + "nai-diffusion-4-full" + novelV3Models
    val NOVELAI_SAMPLERS = listOf("k_euler_ancestral", "k_euler", "k_dpmpp_2m", "k_dpmpp_2s_ancestral", "k_dpmpp_sde", "ddim")
    val NOVELAI_SCHEDULERS = listOf("native", "karras", "exponential", "polyexponential")
    val NOVELAI_SIZES = listOf("832x1216", "1216x832", "1024x1024", "768x1280", "1280x768")
    val DIFFUSION_SIZES = listOf("1024x1024", "832x1216", "1216x832", "768x1344", "1344x768", "512x512")
}

/** Comfly 工作流里需要写入的位置；键名是节点映射的存储契约。 */
enum class ComflyRole(val key: String, val required: Boolean, private vararg val inputs: String) {
    POSITIVE("positive", true, "text", "prompt", "positive"),
    NEGATIVE("negative", false, "text", "negative", "prompt"),
    SEED("seed", true, "seed", "noise_seed"),
    WIDTH("width", true, "width"),
    HEIGHT("height", true, "height"),
    SAVE_IMAGE("save_image", true),
    ;

    internal fun inputFor(node: ComflyNode): String? = inputs.firstOrNull { input ->
        val value = node.scalarInputs[input] ?: return@firstOrNull false
        this != POSITIVE && this != NEGATIVE || value.isString
    }
}

data class ComflyNode(
    val id: String,
    val classType: String,
    val title: String,
    /** 可直接写入的标量输入。 */
    internal val scalarInputs: Map<String, JsonPrimitive>,
    /** 输入名 → 上游节点 ID。 */
    val links: Map<String, String>,
)

internal enum class ComflySamplingInput(val input: String) {
    STEPS("steps"), CFG("cfg"), SAMPLER("sampler_name"), SCHEDULER("scheduler"),
}

object ComflyWorkflow {
    internal data class Target(val nodeId: String, val input: String?)

    private fun readObject(json: String, error: String): JsonObject = try {
        requireNotNull(AgentJson.parseToJsonElement(json.removePrefix("\uFEFF")) as? JsonObject) { error }
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(error)
    }

    internal fun readGraph(json: String): JsonObject = readObject(json, "不是有效的 API 格式工作流")

    internal fun writableScalar(raw: JsonElement?): JsonPrimitive? = (raw as? JsonPrimitive)?.takeUnless { it is JsonNull }

    fun nodes(workflowJson: String): List<ComflyNode> = nodes(readGraph(workflowJson))

    internal fun nodes(graph: JsonObject): List<ComflyNode> {
        val nodes = graph.mapNotNull { (id, raw) ->
            val node = raw as? JsonObject ?: return@mapNotNull null
            val inputs = node["inputs"] as? JsonObject ?: return@mapNotNull null
            ComflyNode(
                id = id,
                classType = (node["class_type"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty(),
                title = ((node["_meta"] as? JsonObject)?.get("title") as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty(),
                scalarInputs = inputs.mapNotNull { (name, value) -> writableScalar(value)?.let { name to it } }.toMap(),
                links = inputs.mapNotNull { (name, value) ->
                    ((value as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.let { name to it }
                }.toMap(),
            )
        }
        require(nodes.isNotEmpty()) { "工作流里没有节点。请在 ComfyUI 中用「导出（API）」保存后再导入。" }
        return nodes.sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
    }

    private fun target(node: ComflyNode, role: ComflyRole): Target? = when (role) {
        ComflyRole.SAVE_IMAGE -> node.takeIf { "images" in it.links || it.classType.contains("Save", ignoreCase = true) }
            ?.let { Target(it.id, null) }
        else -> role.inputFor(node)?.let { Target(node.id, it) }
    }

    fun candidates(nodes: List<ComflyNode>, role: ComflyRole): List<ComflyNode> = nodes.filter { target(it, role) != null }

    fun readMap(nodeMapJson: String): Map<ComflyRole, String> =
        runCatching { parseMap(nodeMapJson) }.getOrDefault(emptyMap())

    internal fun parseMap(nodeMapJson: String): Map<ComflyRole, String> {
        val obj = readObject(nodeMapJson, "Comfly 节点映射 JSON 格式无效")
        return ComflyRole.entries.mapNotNull { role ->
            val raw = obj[role.key] ?: return@mapNotNull null
            require(raw is JsonPrimitive) { "Comfly 节点映射 ${role.key} 必须是节点 ID" }
            raw.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.let { role to it }
        }.toMap()
    }

    fun writeMap(map: Map<ComflyRole, String>): String = buildJsonObject {
        ComflyRole.entries.forEach { role -> map[role]?.let { put(role.key, JsonPrimitive(it)) } }
    }.toString()

    /** 映射里每个必填位置都有对应节点，写入位置不能重叠。 */
    fun isComplete(nodes: List<ComflyNode>, map: Map<ComflyRole, String>): Boolean =
        runCatching { resolve(nodes, map) }.isSuccess

    internal fun resolve(graph: JsonObject, nodeMapJson: String): Map<ComflyRole, Target> {
        val map = parseMap(nodeMapJson.ifBlank { DEFAULT_COMFLY_NODE_MAP })
        return resolve(nodes(graph), map)
    }

    internal fun resolve(nodes: List<ComflyNode>, map: Map<ComflyRole, String>): Map<ComflyRole, Target> {
        val byId = nodes.associateBy { it.id }
        val writes = mutableSetOf<Target>()
        return buildMap {
            for (role in ComflyRole.entries) {
                val id = map[role]
                if (id == null) {
                    require(!role.required) { "Comfly 节点映射缺少 ${role.key}" }
                    continue
                }
                val destination = requireNotNull(byId[id]?.let { target(it, role) }) {
                    "节点 $id 不适用于 Comfly 映射 ${role.key}"
                }
                require(destination.input == null || writes.add(destination)) {
                    "Comfly 节点 $id 的 ${destination.input} 输入不能映射到多个位置"
                }
                put(role, destination)
            }
        }
    }

    /** 按常见 ComfyUI 结构推断映射：从采样器的正负条件连线找提示词节点，找不到的位置留空。 */
    fun guess(nodes: List<ComflyNode>): Map<ComflyRole, String> {
        val byId = nodes.associateBy { it.id }
        val outputs = candidates(nodes, ComflyRole.SAVE_IMAGE)
        val save = outputs.firstOrNull { it.classType == "SaveImage" } ?: outputs.firstOrNull()
        val seeds = candidates(nodes, ComflyRole.SEED)
        val sampler = seeds.firstOrNull { "positive" in it.links } ?: seeds.firstOrNull()
        val size = nodes.firstOrNull { "width" in it.scalarInputs && "height" in it.scalarInputs && "batch_size" in it.scalarInputs }
            ?: nodes.firstOrNull { "width" in it.scalarInputs && "height" in it.scalarInputs }
        fun linkedText(role: ComflyRole): ComflyNode? = sampler?.links?.get(role.key)?.let(byId::get)
            ?.takeIf { role.inputFor(it) != null }
        val texts = candidates(nodes, ComflyRole.POSITIVE)
        val positive = linkedText(ComflyRole.POSITIVE)
            ?: texts.firstOrNull { it.title.contains("positive", true) || it.title.contains("正") }
            ?: texts.firstOrNull()
        val positiveTarget = positive?.let { target(it, ComflyRole.POSITIVE) }
        fun separateNegative(node: ComflyNode) = target(node, ComflyRole.NEGATIVE) != positiveTarget
        val negative = linkedText(ComflyRole.NEGATIVE)?.takeIf(::separateNegative)
            ?: candidates(nodes, ComflyRole.NEGATIVE).firstOrNull {
                separateNegative(it) && (it.title.contains("negative", true) || it.title.contains("负"))
            }
        return buildMap {
            positive?.let { put(ComflyRole.POSITIVE, it.id) }
            negative?.let { put(ComflyRole.NEGATIVE, it.id) }
            sampler?.let { put(ComflyRole.SEED, it.id) }
            size?.let { put(ComflyRole.WIDTH, it.id); put(ComflyRole.HEIGHT, it.id) }
            save?.let { put(ComflyRole.SAVE_IMAGE, it.id) }
        }
    }
}
