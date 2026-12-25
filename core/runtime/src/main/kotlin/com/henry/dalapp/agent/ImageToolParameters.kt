package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/** [referenceLimit] is the conversation's authorized limit, not merely the backend's capability. */
internal fun imageToolParameters(config: ImageGenConfig, referenceLimit: Int): JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("required", buildJsonArray { add(JsonPrimitive("prompt")) })
    put("properties", buildJsonObject {
        put("prompt", stringParameter("Visual description of the image to create."))
        when (config.provider) {
            ImageGenProvider.GPT_RESPONSES, ImageGenProvider.OPENAI -> {
                val responses = config.provider == ImageGenProvider.GPT_RESPONSES
                val formats = if (responses) ImageGenChoices.GPT_FORMATS else ImageGenChoices.OPENAI_IMAGE_FORMATS
                val transparentFormats = formats.filter { it in ImageGenChoices.TRANSPARENT_STATIC_FORMATS }
                put("size", stringParameter(if (responses) {
                    "Canvas size as WIDTHxHEIGHT, or auto. Omit to use the configured size for still images or ${ImageGenChoices.GIF_DEFAULT_SIZE} for GIF."
                } else "Canvas size as WIDTHxHEIGHT, or auto. Omit to use the configured size."))
                put("quality", stringParameter("Rendering quality. Omit to use the configured quality.",
                    if (responses) ImageGenChoices.GPT_QUALITIES else ImageGenChoices.OPENAI_IMAGE_QUALITIES))
                put("background", stringParameter("Background treatment. Transparent output uses ${transparentFormats.joinToString(" or ")}.",
                    ImageGenChoices.BACKGROUNDS))
                put("output_format", stringParameter("Requested image encoding.", formats))
                if (responses) {
                    put("frame_count", numberParameter("integer", "Frame count when output_format is gif. Default: ${ImageGenChoices.GIF_DEFAULT_FRAMES}.",
                        ImageGenChoices.GIF_FRAMES.first, ImageGenChoices.GIF_FRAMES.last))
                    put("frame_duration_ms", numberParameter("integer", "Milliseconds per frame when output_format is gif. Default: ${ImageGenChoices.GIF_DEFAULT_FRAME_DURATION_MS}.",
                        ImageGenChoices.GIF_FRAME_DURATION_MS.first, ImageGenChoices.GIF_FRAME_DURATION_MS.last))
                }
            }
            ImageGenProvider.GEMINI -> {
                put("aspect_ratio", stringParameter("Canvas aspect ratio for a resolution tier.", ImageGenChoices.GEMINI_ASPECT_RATIOS))
                val sides = ImageGenChoices.GEMINI_CUSTOM_SIDES
                val pixels = ImageGenChoices.GEMINI_CUSTOM_PIXELS
                val ratio = ImageGenChoices.GEMINI_CUSTOM_MAX_RATIO
                put("image_size", stringParameter("Resolution tier (${ImageGenChoices.GEMINI_TIERS.joinToString(", ")}) or WIDTHxHEIGHT. " +
                    "Custom dimensions use ${sides.first}–${sides.last} pixels per side, a ratio from 1:$ratio to $ratio:1, and ${pixels.first}–${pixels.last} total pixels. " +
                    "Custom dimensions determine the aspect ratio; omit aspect_ratio."))
                put("background", stringParameter("Background treatment. Use PNG for transparent output.", ImageGenChoices.BACKGROUNDS))
                put("output_format", stringParameter("Requested image encoding.", ImageGenChoices.GEMINI_FORMATS))
                put("thinking_level", stringParameter("Thinking level for image generation. Omit to use the model default.", ImageGenChoices.GEMINI_THINKING_LEVELS))
            }
            ImageGenProvider.NOVELAI -> {
                put("size", diffusionSizeParameter())
                put("negative", negativeParameter())
                put("seed", seedParameter())
                put("cfg", cfgParameter("Omit to use the configured scale."))
                if (config.novelModel != ImageGenChoices.NOVELAI_MEDIUM) {
                    put("steps", stepsParameter("Omit to use the configured step count."))
                    put("sampler", stringParameter("Sampler name. Omit to use the configured sampler."))
                }
                put("scheduler", stringParameter("Noise schedule name. Omit to use the configured schedule."))
            }
            ImageGenProvider.COMFLY -> {
                val workflow = comflyToolInputs(config)
                if (workflow != null) {
                    put("size", diffusionSizeParameter())
                    put("seed", seedParameter())
                    if (workflow.negative) put("negative", negativeParameter())
                    for (input in workflow.sampling) when (input) {
                        ComflySamplingInput.STEPS -> put("steps", stepsParameter("Omit to keep the workflow value."))
                        ComflySamplingInput.CFG -> put("cfg", cfgParameter("Omit to keep the workflow value."))
                        ComflySamplingInput.SAMPLER -> put("sampler", stringParameter("Workflow sampler name. Omit to keep the workflow value."))
                        ComflySamplingInput.SCHEDULER -> put("scheduler", stringParameter("Workflow scheduler name. Omit to keep the workflow value."))
                    }
                }
            }
            ImageGenProvider.NONE -> Unit
        }
        val limit = referenceLimit.coerceAtMost(config.referenceLimit)
        if (limit > 0) {
            put("use_recent_images", numberParameter("integer", "Number of the latest conversation images to use when no filenames are specified.", 1, limit))
            put("reference_names", buildJsonObject {
                put("type", JsonPrimitive("array"))
                put("description", JsonPrimitive("Conversation attachment filenames, in the order they should be used. Leave use_recent_images unset when naming files."))
                put("items", buildJsonObject { put("type", JsonPrimitive("string")) })
                put("maxItems", JsonPrimitive(limit))
            })
        }
    })
}

private data class ComflyToolInputs(val negative: Boolean, val sampling: List<ComflySamplingInput>)

/** Match the actual write target: sampling overrides apply only to the node mapped to SEED. */
private fun comflyToolInputs(config: ImageGenConfig): ComflyToolInputs? = try {
    val graph = ComflyWorkflow.readGraph(config.comflyWorkflowJson)
    val targets = ComflyWorkflow.resolve(graph, config.comflyNodeMapJson)
    val seedNode = graph[targets.getValue(ComflyRole.SEED).nodeId] as JsonObject
    val inputs = seedNode.getValue("inputs") as JsonObject
    ComflyToolInputs(ComflyRole.NEGATIVE in targets,
        ComflySamplingInput.entries.filter { ComflyWorkflow.writableScalar(inputs[it.input]) != null })
} catch (_: IllegalArgumentException) {
    // A misconfigured graph has no known writable overrides; request construction reports its error.
    null
}

private fun stringParameter(description: String, values: List<String> = emptyList()): JsonObject = buildJsonObject {
    put("type", JsonPrimitive("string"))
    put("description", JsonPrimitive(description))
    if (values.isNotEmpty()) put("enum", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
}

private fun numberParameter(type: String, description: String, minimum: Number, maximum: Number? = null): JsonObject = buildJsonObject {
    put("type", JsonPrimitive(type))
    put("description", JsonPrimitive(description))
    put("minimum", JsonPrimitive(minimum))
    maximum?.let { put("maximum", JsonPrimitive(it)) }
}

private fun diffusionSizeParameter() = stringParameter("Canvas size as WIDTHxHEIGHT, with positive whole numbers. Omit to use the configured size.")
private fun negativeParameter() = stringParameter("Visual elements to avoid.")
private fun seedParameter() = numberParameter("integer", "Generation seed. Omit to choose a random seed.", ImageGenChoices.SEED_RANGE.first, ImageGenChoices.SEED_RANGE.last)
private fun stepsParameter(default: String) = numberParameter("integer", "Number of sampling steps. $default", ImageGenChoices.SAMPLING_MIN_STEPS)
private fun cfgParameter(default: String) = numberParameter("number", "Classifier-free guidance scale. $default", ImageGenChoices.SAMPLING_MIN_CFG)
