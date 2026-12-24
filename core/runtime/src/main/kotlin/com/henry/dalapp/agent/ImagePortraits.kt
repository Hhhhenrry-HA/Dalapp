package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

// The established Dalapp / LittleWhiteBox multimodal transport limit, independent of subject count.
private const val MAX_REFERENCES = 14

private data class ImageReferenceCapability(val images: Int = 0, val portraits: Int = 0)

private val ImageGenConfig.referenceCapability: ImageReferenceCapability
    get() = when (provider) {
        ImageGenProvider.GPT_RESPONSES -> ImageReferenceCapability(MAX_REFERENCES, MAX_REFERENCES)
        ImageGenProvider.OPENAI -> if (imageModel.startsWith("gpt-image-") || imageModel == "chatgpt-image-latest") {
            ImageReferenceCapability(MAX_REFERENCES, MAX_REFERENCES)
        } else ImageReferenceCapability()
        ImageGenProvider.GEMINI -> when {
            imageModel.startsWith("gemini-2.5-flash-image") -> ImageReferenceCapability(3, 3)
            imageModel.startsWith("gemini-3-pro-image") || imageModel.startsWith("gemini-3.1-pro-image") -> ImageReferenceCapability(MAX_REFERENCES, 5)
            imageModel.startsWith("gemini-3.1-flash-image") -> ImageReferenceCapability(MAX_REFERENCES, 4)
            // The app default and the verified LittleWhiteBox proxy alias use the same conservative app budget.
            imageModel == provider.defaultModel || imageModel == "gemini-nano-banana-2.1" -> ImageReferenceCapability(MAX_REFERENCES, 4)
            // Existing Gemini-compatible gateways can still use the professional image-input path.
            else -> ImageReferenceCapability(MAX_REFERENCES)
        }
        ImageGenProvider.NOVELAI -> ImageReferenceCapability(portraits = if (novelStream || novelModel in ImageGenChoices.novelV45Models) 1 else 0)
        ImageGenProvider.NONE, ImageGenProvider.COMFLY -> ImageReferenceCapability()
    }

internal val ImageGenConfig.imageModel: String
    get() = model.trim().ifEmpty { provider.defaultModel }

/** Maximum number of distinct people that may use their saved portraits in one request. */
val ImageGenConfig.portraitLimit: Int get() = referenceCapability.portraits

/** Maximum images usable for a single depicted person, before limits on the saved profile. */
val ImageGenConfig.singlePortraitReferenceLimit: Int
    get() = when {
        portraitLimit == 0 -> 0
        provider == ImageGenProvider.NOVELAI -> 1
        else -> referenceLimit
    }

const val NOVEL_PORTRAIT_ANLAS = 5

/** The precise NovelAI character reference incurs a per-output Anlas surcharge. */
internal fun ImageGenProvider?.chargesForPortrait(references: Int) = this == ImageGenProvider.NOVELAI && references > 0
val ImageGenConfig.portraitSurcharge: Boolean get() = provider.chargesForPortrait(singlePortraitReferenceLimit)

internal val ImageGenConfig.referenceLimit: Int get() = referenceCapability.images
internal const val IMAGE_EDIT_UNSUPPORTED = "当前绘图模型不支持用聊天图片改图，请换用支持改图的模型。"
internal fun referenceLimitMessage(limit: Int) = "当前绘图模型一次最多使用 $limit 张参考图，请减少参考图后再画。"

/** Bind only the depicted subjects supplied by the authorized caller. Pass empty references for an explicit text-only draw. */
fun ImageGenRequest.withPortraits(config: ImageGenConfig, subjects: List<PortraitSubject>): ImageGenRequest =
    copy(portraitSubjects = subjects.map { it.copy(references = it.references.toList()) }).also { it.validatePortraits(config) }

internal fun ImageGenRequest.validatePortraits(config: ImageGenConfig) {
    if (referenceFiles.isNotEmpty() && config.referenceLimit == 0) {
        throw IllegalArgumentException(IMAGE_EDIT_UNSUPPORTED)
    }
    val withPhotos = portraitSubjects.filter { it.references.isNotEmpty() }
    val limit = config.portraitLimit
    if (withPhotos.isNotEmpty()) {
        require(limit > 0) { "当前绘图模型不支持外貌参考图，请换模型或明确选择仅使用外貌描述。" }
        require(withPhotos.size <= limit) { "当前绘图模型一次最多使用 $limit 人的外貌参考图。" }
        require(config.provider != ImageGenProvider.NOVELAI || portraitSubjects.size == 1) {
            "NovelAI 的主图只能用于单人出镜，请换模型或明确选择仅使用外貌描述。"
        }
        require(withPhotos.all { it.name.isNotBlank() && it.references.all { ref -> ref.kind == AttachmentKind.IMAGE } }) {
            "外貌参考图必须对应到有名字的出镜者，且素材必须是图片。"
        }
    }
    val identities = portraitSubjects.map { it.name.trim().lowercase(Locale.ROOT) }
    require(withPhotos.isEmpty() || identities.distinct().size == identities.size) {
        "出镜者同名，无法区分外貌参考图；请使用不同的出镜名称。"
    }
    if (referenceFiles.size + (if (config.provider == ImageGenProvider.NOVELAI) 0 else withPhotos.sumOf { it.references.size }) > config.referenceLimit) {
        throw IllegalArgumentException(referenceLimitMessage(config.referenceLimit))
    }
}

internal data class ResolvedImagePortraits(
    val prompt: String,
    val references: List<MessageAttachment>,
    val novelReference: MessageAttachment? = null,
)

internal fun ImageGenRequest.resolvePortraits(config: ImageGenConfig): ResolvedImagePortraits {
    validatePortraits(config)
    if (portraitSubjects.isEmpty()) return ResolvedImagePortraits(prompt, referenceFiles)
    if (config.provider == ImageGenProvider.NOVELAI) {
        // Director references are global, not ordinary edits and not an indexed image part.
        val tags = portraitSubjects.map { it.appearance.trim() }.filter(String::isNotEmpty)
        return ResolvedImagePortraits(
            (listOf(prompt) + tags).joinToString(", "),
            referenceFiles,
            portraitSubjects.singleOrNull()?.references?.firstOrNull(),
        )
    }
    val ordered = referenceFiles.toMutableList()
    val fixed = buildList {
        for (subject in portraitSubjects) {
            val features = subject.appearance.trim()
            val numbers = subject.references.map { image -> ordered.add(image); ordered.size }
            if (features.isBlank() && numbers.isEmpty()) continue
            val name = JsonPrimitive(subject.name.trim()).toString()
            add(buildString {
                append("- ").append(name)
                if (numbers.isNotEmpty()) append(" — reference ").append(numbers.joinToString(", ") { "image $it" })
                if (features.isNotBlank()) append(": ").append(features)
            })
        }
    }
    val promptWithIdentity = if (fixed.isEmpty()) prompt else buildString {
        append(prompt).append("\n\nFixed appearance of the people in this scene:\n")
        append(fixed.joinToString("\n"))
        if (ordered.size > referenceFiles.size) append("\nEach numbered portrait supplies only the named person's identity. Combine views of the same person, keep different people's features distinct, and render them in the scene's clothing, pose, expression, viewpoint and setting.")
    }
    return ResolvedImagePortraits(promptWithIdentity, ordered)
}
