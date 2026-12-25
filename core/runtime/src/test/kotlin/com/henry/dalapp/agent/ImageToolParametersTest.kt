package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageToolParametersTest {
    @Test fun channelOnlyExposesFieldsThatItsRequestUses() {
        val shared = setOf("prompt", "size", "quality", "background", "output_format")
        val openAi = properties(ImageGenProvider.OPENAI)
        val gpt = properties(ImageGenProvider.GPT_RESPONSES)
        val gemini = properties(ImageGenProvider.GEMINI)
        assertEquals(shared, openAi.keys)
        assertEquals(shared + setOf("frame_count", "frame_duration_ms"), gpt.keys)
        assertEquals(setOf("prompt", "aspect_ratio", "image_size", "background", "output_format", "thinking_level"), gemini.keys)
        assertEquals(setOf("auto", "low", "medium", "high"), openAi.choices("quality"))
        assertEquals(setOf("auto", "low", "medium", "high", "xhigh", "max"), gpt.choices("quality"))
        assertEquals(setOf("png", "jpeg", "webp"), openAi.choices("output_format"))
        assertEquals(setOf("png", "jpeg", "webp", "gif"), gpt.choices("output_format"))
        assertEquals(setOf("png", "jpeg"), gemini.choices("output_format"))
        assertEquals(setOf("auto", "opaque", "transparent"), gemini.choices("background"))
        assertEquals(setOf("minimal", "medium", "high"), gemini.choices("thinking_level"))
        assertEquals(2..16, gpt.bounds("frame_count"))
        assertEquals(20..2000, gpt.bounds("frame_duration_ms"))
    }

    @Test fun novelAiMediumHasNoOverrideForFixedStepsOrSampler() {
        val full = properties(ImageGenProvider.NOVELAI)
        val medium = properties(ImageGenProvider.NOVELAI, " ${ImageGenChoices.NOVELAI_MEDIUM} ")
        assertEquals(setOf("prompt", "size", "negative", "seed", "cfg", "steps", "sampler", "scheduler"), full.keys)
        assertEquals(full.keys - setOf("steps", "sampler"), medium.keys)
        assertEquals(0xffff_ffffL, medium.getValue("seed").jsonObject.getValue("maximum").jsonPrimitive.long)
    }

    @Test fun comflySamplingUsesOnlyWritableInputsOnMappedSeedNode() {
        val config = ImageGenConfig(provider = ImageGenProvider.COMFLY, comflyWorkflowJson = """
            {
              "1":{"inputs":{"text":"positive"}},
              "2":{"inputs":{"text":"negative"}},
              "3":{"inputs":{"noise_seed":1,"steps":20,"cfg":["9",0],"sampler_name":null}},
              "4":{"inputs":{"width":512,"height":512}},
              "5":{"class_type":"SaveImage","inputs":{"images":["3",0]}},
              "9":{"inputs":{"cfg":7,"scheduler":"normal","sampler_name":"euler"}}
            }
        """.trimIndent(), comflyNodeMapJson = """{"positive":"1","seed":"3","width":"4","height":"4","save_image":"5"}""")
        val fields = setOf("prompt", "size", "seed", "steps")
        assertEquals(fields, imageToolParameters(config, 0).properties.keys)
        assertEquals(fields + "negative", imageToolParameters(config.copy(comflyNodeMapJson = ""), 0).properties.keys)
    }

    @Test fun referencesRequireBothConversationAccessAndImageModelSupport() {
        val config = ImageGenConfig(provider = ImageGenProvider.GEMINI, model = "gemini-2.5-flash-image")
        val denied = imageToolParameters(config, 0)
        assertEquals(listOf("prompt"), denied.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertFalse("reference_names" in denied.properties)
        assertFalse("use_recent_images" in denied.properties)
        val allowed = imageToolParameters(config, 2).properties
        assertEquals(1..2, allowed.bounds("use_recent_images"))
        assertEquals(2, allowed.getValue("reference_names").jsonObject.getValue("maxItems").jsonPrimitive.int)
        assertTrue("reference_names" in imageToolParameters(config, 3).properties)
        assertEquals(1..3, imageToolParameters(config, 14).properties.bounds("use_recent_images"))
        val noImageInput = imageToolParameters(config.copy(provider = ImageGenProvider.OPENAI, model = "dall-e-3"), 14).properties
        assertFalse("reference_names" in noImageInput)
        assertFalse("use_recent_images" in noImageInput)
    }

    private fun properties(provider: ImageGenProvider, model: String = "") =
        imageToolParameters(ImageGenConfig(provider = provider, model = model), 0).properties

    private val JsonObject.properties get() = getValue("properties").jsonObject

    private fun JsonObject.choices(key: String) = getValue(key).jsonObject.getValue("enum").jsonArray
        .mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()

    private fun JsonObject.bounds(key: String): IntRange = getValue(key).jsonObject.let {
        it.getValue("minimum").jsonPrimitive.int..it.getValue("maximum").jsonPrimitive.int
    }
}
