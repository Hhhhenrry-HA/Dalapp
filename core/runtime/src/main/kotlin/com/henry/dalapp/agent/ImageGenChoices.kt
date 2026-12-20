package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 各绘图后端参数的合法取值：请求校验与设置页选项共用这一处。 */
object ImageGenChoices {
    val GPT_SIZES = listOf("auto", "1024x1024", "1536x1024", "1024x1536")
    val GPT_QUALITIES = listOf("auto", "low", "medium", "high", "xhigh", "max")
    val OPENAI_IMAGE_QUALITIES = listOf("auto", "low", "medium", "high")
    val BACKGROUNDS = listOf("auto", "opaque", "transparent")
    val GPT_FORMATS = listOf("png", "jpeg", "webp", "gif")
    val OPENAI_IMAGE_FORMATS = listOf("png", "jpeg", "webp")
    val GEMINI_ASPECT_RATIOS = listOf("1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4", "9:16", "16:9", "21:9", "1:4", "4:1", "1:8", "8:1")
    val GEMINI_TIERS = listOf("1K", "2K", "4K", "8K")
    val GEMINI_THINKING_LEVELS = listOf("minimal", "medium", "high")
    val NOVELAI_MODELS = listOf(
        "nai-diffusion-5-full", "nai-diffusion-5-full-medium", "nai-diffusion-5-curated",
        "nai-diffusion-4-5-full", "nai-diffusion-4-5-curated", "nai-diffusion-4-full", "nai-diffusion-3", "nai-diffusion-furry-3",
    )
    val NOVELAI_SAMPLERS = listOf("k_euler_ancestral", "k_euler", "k_dpmpp_2m", "k_dpmpp_2s_ancestral", "k_dpmpp_sde", "ddim")
    val NOVELAI_SCHEDULERS = listOf("native", "karras", "exponential", "polyexponential")
    val NOVELAI_SIZES = listOf("832x1216", "1216x832", "1024x1024", "768x1280", "1280x768")
    val DIFFUSION_SIZES = listOf("1024x1024", "832x1216", "1216x832", "768x1344", "1344x768", "512x512")
}

/** Comfly 工作流里需要写入的位置；键名是节点映射的存储契约。 */
enum class ComflyRole(val key: String, val input: String?, val required: Boolean) {
    POSITIVE("positive", "text", true),
    NEGATIVE("negative", "text", false),
    SEED("seed", "seed", true),
    WIDTH("width", "width", true),
    HEIGHT("height", "height", true),
    SAVE_IMAGE("save_image", null, true),
}

data class ComflyNode(
    val id: String,
    val classType: String,
    val title: String,
    /** 可直接写入的标量输入名。 */
    val scalarInputs: Set<String>,
    /** 输入名 → 上游节点 ID。 */
    val links: Map<String, String>,
)

object ComflyWorkflow {
    fun nodes(workflowJson: String): List<ComflyNode> {
        val graph = runCatching { AgentJson.parseToJsonElement(workflowJson).jsonObject }
            .getOrElse { throw IllegalArgumentException("不是有效的 API 格式工作流") }
        val nodes = graph.mapNotNull { (id, raw) ->
            val node = raw as? JsonObject ?: return@mapNotNull null
            val inputs = node["inputs"] as? JsonObject ?: return@mapNotNull null
            ComflyNode(
                id = id,
                classType = node["class_type"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                title = (node["_meta"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty(),
                scalarInputs = inputs.filterValues { it is JsonPrimitive }.keys,
                links = inputs.mapNotNull { (name, v) ->
                    ((v as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.let { name to it }
                }.toMap(),
            )
        }
        require(nodes.isNotEmpty()) { "工作流里没有节点。请在 ComfyUI 中用「导出（API）」保存后再导入。" }
        return nodes.sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
    }

    fun candidates(nodes: List<ComflyNode>, role: ComflyRole): List<ComflyNode> = when (role.input) {
        null -> nodes.filter { "images" in it.links || it.classType.contains("Save", ignoreCase = true) }
        else -> nodes.filter { role.input in it.scalarInputs }
    }

    fun readMap(nodeMapJson: String): Map<ComflyRole, String> {
        val obj = runCatching { AgentJson.parseToJsonElement(nodeMapJson).jsonObject }.getOrNull() ?: return emptyMap()
        return ComflyRole.entries.mapNotNull { role ->
            obj[role.key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.let { role to it }
        }.toMap()
    }

    fun writeMap(map: Map<ComflyRole, String>): String = buildJsonObject {
        ComflyRole.entries.forEach { role -> map[role]?.let { put(role.key, JsonPrimitive(it)) } }
    }.toString()

    /** 映射里每个必填位置都指向工作流中可写的节点。 */
    fun isComplete(nodes: List<ComflyNode>, map: Map<ComflyRole, String>): Boolean = ComflyRole.entries.all { role ->
        val id = map[role] ?: return@all !role.required
        candidates(nodes, role).any { it.id == id }
    }

    /** 按常见 ComfyUI 结构推断映射：从采样器的正负条件连线找提示词节点，找不到的位置留空。 */
    fun guess(nodes: List<ComflyNode>): Map<ComflyRole, String> {
        val byId = nodes.associateBy { it.id }
        fun only(role: ComflyRole) = candidates(nodes, role)
        val save = only(ComflyRole.SAVE_IMAGE).let { list -> list.firstOrNull { it.classType == "SaveImage" } ?: list.firstOrNull() }
        val sampler = only(ComflyRole.SEED).firstOrNull { "positive" in it.links } ?: only(ComflyRole.SEED).firstOrNull()
        val size = nodes.firstOrNull { "width" in it.scalarInputs && "height" in it.scalarInputs && "batch_size" in it.scalarInputs }
            ?: nodes.firstOrNull { "width" in it.scalarInputs && "height" in it.scalarInputs }
        fun textNode(link: String): ComflyNode? = sampler?.links?.get(link)?.let(byId::get)?.takeIf { "text" in it.scalarInputs }
        val texts = only(ComflyRole.POSITIVE)
        val positive = textNode("positive")
            ?: texts.firstOrNull { it.title.contains("positive", true) || it.title.contains("正") }
            ?: texts.firstOrNull()
        val negative = textNode("negative")
            ?: texts.firstOrNull { it != positive && (it.title.contains("negative", true) || it.title.contains("负")) }
        return buildMap {
            positive?.let { put(ComflyRole.POSITIVE, it.id) }
            negative?.takeIf { it != positive }?.let { put(ComflyRole.NEGATIVE, it.id) }
            sampler?.let { put(ComflyRole.SEED, it.id) }
            size?.let { put(ComflyRole.WIDTH, it.id); put(ComflyRole.HEIGHT, it.id) }
            save?.let { put(ComflyRole.SAVE_IMAGE, it.id) }
        }
    }
}
