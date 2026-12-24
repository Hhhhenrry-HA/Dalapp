package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** 保护五种绘图后端的外部协议格式、流提取、参考图禁静默丢弃与魔数校验。 */
class ImageGenProtocolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
    private val validJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 1)
    private val validWebp = "RIFF\u0000\u0000\u0000\u0000WEBPxxxx".toByteArray(Charsets.ISO_8859_1)

    @Test
    fun gptResponsesRequestSeparatesMainAndImageModelAndPreservesReferenceOrder() {
        val cfg = ImageGenConfig(
            provider = ImageGenProvider.GPT_RESPONSES,
            mainModel = "gpt-6-luna",
            model = "gpt-image-2.6-flare",
            quality = "high",
            size = "1024x1024",
        )
        val req = ImageGenRequest(
            prompt = "把图1背景改成浅桃色",
            outputFormat = "gif",
            frameCount = 6,
            frameDurationMs = 120,
        )
        val refs = listOf(
            EncodedReferenceImage("image/png", "QUFB"),
            EncodedReferenceImage("image/jpeg", "QkJC"),
        )
        val body = ImageGenClient.buildGptResponsesBody(cfg, req, refs)
        assertEquals("gpt-6-luna", body["model"]!!.jsonPrimitive.content)
        assertEquals("required", body["tool_choice"]!!.jsonPrimitive.content)
        val tool = body["tools"]!!.jsonArray.single().jsonObject
        assertEquals("image_generation", tool["type"]!!.jsonPrimitive.content)
        assertEquals("edit", tool.getValue("action").jsonPrimitive.content)
        val generation = ImageGenClient.buildGptResponsesBody(cfg, req, emptyList())
        assertEquals("generate", generation.getValue("tools").jsonArray.single().jsonObject.getValue("action").jsonPrimitive.content)
        assertEquals("gpt-image-2.6-flare", tool["model"]!!.jsonPrimitive.content)
        assertEquals("gif", tool["output_format"]!!.jsonPrimitive.content)
        assertEquals(6, tool["frame_count"]!!.jsonPrimitive.int)
        assertEquals(120, tool["frame_duration_ms"]!!.jsonPrimitive.int)
        assertEquals("512x512", tool["size"]!!.jsonPrimitive.content)

        val content = body["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        assertEquals("data:image/png;base64,QUFB", content[1].jsonObject["image_url"]!!.jsonPrimitive.content)
        assertEquals("data:image/jpeg;base64,QkJC", content[2].jsonObject["image_url"]!!.jsonPrimitive.content)
    }

    @Test
    fun gptResponsesStreamSkipsPartialsAndRejectsTruncation() {
        val sse = listOf(
            """data: {"type":"response.image_generation_call.partial_image","partial_image_b64":"PREVIEW"}""",
            """data: {"type":"response.output_item.done","item":{"type":"image_generation_call","result":"FINAL_B64"}}""",
            """data: {"type":"response.completed","response":{"status":"completed"}}""",
        ).joinToString("\n\n")
        fun read(raw: String) = readResponseImages(okio.Buffer().writeUtf8(raw))
        assertEquals(listOf("FINAL_B64"), read(sse))
        val done = """data: {"type":"response.output_item.done","item":{"type":"image_generation_call","result":"EARLY"}}"""
        val final = """{"response":{"output":[{"type":"image_generation_call","status":"completed","result":"A"},{"type":"image_generation_call","status":"completed","result":"B"}]}}"""
        assertEquals(listOf("A", "B"), read("$done\r\revent: response.completed\rdata: $final\r\r"))
        for (tail in listOf("", "data: [DONE]", "event: response.failed\ndata: {}",
            """data: {"type":"response.completed","response":{"output":[{"type":"image_generation_call","status":"failed","result":"BAD"}]}}""",
            """data: {"type":"response.completed","response":{"output":[{"type":"message","result":"BAD"}]}}""",
        )) {
            assertTrue(runCatching { read("$done\n\n$tail") }.exceptionOrNull() is ImageServiceFailure)
        }
    }

    @Test
    fun geminiRequestMapsConfigAndOmitsForbiddenSamplingKeys() {
        val req = ImageGenRequest(
            prompt = "透明背景图标",
            aspectRatio = "1:1",
            imageSize = "2K",
            background = "transparent",
            outputFormat = "png",
            thinkingLevel = "high",
        )
        val body = ImageGenClient.buildGeminiBody(req, listOf(EncodedReferenceImage("image/png", "QUFB")))
        val gen = body["generationConfig"]!!.jsonObject
        assertFalse(gen.containsKey("temperature"))
        assertFalse(gen.containsKey("topP"))
        assertFalse(gen.containsKey("topK"))
        assertFalse(gen.containsKey("seed"))
        assertFalse(gen.containsKey("maxOutputTokens"))

        val imgCfg = gen["imageConfig"]!!.jsonObject
        assertEquals("1:1", imgCfg["aspectRatio"]!!.jsonPrimitive.content)
        assertEquals("2K", imgCfg["imageSize"]!!.jsonPrimitive.content)
        assertEquals("TRANSPARENT", imgCfg["background"]!!.jsonPrimitive.content)
        assertEquals("HIGH", gen["thinkingConfig"]!!.jsonObject["thinkingLevel"]!!.jsonPrimitive.content)
        assertEquals("IMAGE_PNG", gen["responseFormat"]!!.jsonObject["image"]!!.jsonObject["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiExtractionSkipsThoughtPartsAndKeepsMultipleFinalImages() {
        val pngB64 = Base64.getEncoder().encodeToString(validPng)
        val jpgB64 = Base64.getEncoder().encodeToString(validJpeg)
        val raw = """
            {
              "candidates": [{"finishReason":"SAFETY"}, {
                "finishReason": "FINISH_REASON_UNSPECIFIED",
                "content": {
                  "parts": [
                    {"thought": true, "inlineData": {"mimeType": "image/png", "data": "$pngB64"}},
                    {"inlineData": {"mimeType": "image/png", "data": "$pngB64"}},
                    {"inlineData": {"mimeType": "image/jpeg", "data": "$jpgB64"}}
                  ]
                }
              }]
            }
        """.trimIndent()
        val (images, _) = ImageGenClient.extractGeminiImages(raw, expectedFormat = null)
        assertEquals(2, images.size)
        assertEquals("png", images[0].second.ext)
        assertEquals("jpg", images[1].second.ext)
    }

    @Test
    fun novelAiV5BodyAndMsgPackStreamExtractFinalPngAndRejectErrors() {
        val body = ImageGenClient.buildNovelAiBody(
            config = ImageGenConfig(provider = ImageGenProvider.NOVELAI, model = "nai-diffusion-5-full"),
            request = ImageGenRequest(prompt = "1girl, watercolor", negative = "lowres", size = "1216x832"),
            seed = 12345L,
        )
        val params = body["parameters"]!!.jsonObject
        assertEquals(4, params["params_version"]!!.jsonPrimitive.int)
        assertEquals("none", params["ucPresetId"]!!.jsonPrimitive.content)
        assertEquals("none", params["qualityPresetId"]!!.jsonPrimitive.content)
        assertEquals("msgpack", params["stream"]!!.jsonPrimitive.content)
        assertEquals("1girl, watercolor", params["v4_prompt"]!!.jsonObject["caption"]!!.jsonObject["base_caption"]!!.jsonPrimitive.content)

        val stream = ByteArrayOutputStream().apply {
            writeFramedMsgPack(mapOf("event_type" to "intermediate", "samp_ix" to 0, "image" to byteArrayOf(0, 1, 2)))
            writeFramedMsgPack(mapOf("event_type" to "final", "samp_ix" to 0, "image" to validPng))
        }.toByteArray()
        assertArrayEquals(validPng, MsgPackDecoder.extractNovelAiFinalPng(ByteArrayInputStream(stream)))

        val errStream = ByteArrayOutputStream().apply {
            writeFramedMsgPack(mapOf("event_type" to "error", "message" to "quota exceeded"))
        }.toByteArray()
        try {
            MsgPackDecoder.extractNovelAiFinalPng(ByteArrayInputStream(errStream))
            fail("error frame must throw")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun comflyGraphPatchAppliesPromptSizeAndSamplingInputsAndRejectsSameNegNode() {
        val workflow = """
            {
              "1": {"inputs": {"text": "old pos"}},
              "2": {"inputs": {"text": "old neg"}},
              "3": {"inputs": {"seed": 1, "steps": 20, "cfg": 7.0, "sampler_name": "euler", "scheduler": "normal"}},
              "4": {"inputs": {"width": 512, "height": 512}},
              "5": {"inputs": {"images": ["3", 0]}}
            }
        """.trimIndent()
        val (patched, saveNode) = ImageGenClient.patchComflyGraph(
            workflowJson = workflow,
            nodeMapJson = DEFAULT_COMFLY_NODE_MAP,
            defaultSize = "1024x1024",
            request = ImageGenRequest(
                prompt = "sunlit studio",
                negative = "blurry",
                size = "832x1216",
                steps = 28,
                cfg = 5.5,
                sampler = "dpmpp_2m",
                scheduler = "karras",
            ),
            seed = 99L,
        )
        assertEquals("5", saveNode)
        assertEquals("sunlit studio", patched["1"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("blurry", patched["2"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(832, patched["4"]!!.jsonObject["inputs"]!!.jsonObject["width"]!!.jsonPrimitive.int)
        assertEquals(1216, patched["4"]!!.jsonObject["inputs"]!!.jsonObject["height"]!!.jsonPrimitive.int)
        assertEquals(28, patched["3"]!!.jsonObject["inputs"]!!.jsonObject["steps"]!!.jsonPrimitive.int)

        try {
            ImageGenClient.patchComflyGraph(
                workflowJson = workflow,
                nodeMapJson = """{"positive":"1","negative":"1","seed":"3","width":"4","height":"4","save_image":"5"}""",
                defaultSize = "1024x1024",
                request = ImageGenRequest(prompt = "a", negative = "b"),
                seed = 1L,
            )
            fail("same positive and negative node must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun perProviderDrawingDefaultsSurviveSwitchingProviders() {
        val openAi = ImageGenConfig().selectProvider(ImageGenProvider.OPENAI)
            .updateProfile(ImageGenProvider.OPENAI) { it.copy(quality = "low", background = "opaque", outputFormat = "webp") }
        val back = openAi.selectProvider(ImageGenProvider.GEMINI).selectProvider(ImageGenProvider.OPENAI)
        assertEquals("low", back.quality)
        assertEquals("opaque", back.background)
        assertEquals("webp", back.outputFormat)
        assertEquals("", openAi.selectProvider(ImageGenProvider.GEMINI).outputFormat)
    }

    @Test
    fun geminiSettingsDefaultsApplyOnlyWhenCallerOmitsThem() {
        val cfg = ImageGenConfig(provider = ImageGenProvider.GEMINI, size = "2K", aspectRatio = "16:9")
        val defaults = ImageGenClient.buildGeminiBody(ImageGenRequest(prompt = "海边"), emptyList(), cfg)
            .getValue("generationConfig").jsonObject.getValue("imageConfig").jsonObject
        assertEquals("16:9", defaults["aspectRatio"]!!.jsonPrimitive.content)
        assertEquals("2K", defaults["imageSize"]!!.jsonPrimitive.content)

        val custom = ImageGenClient.buildGeminiBody(ImageGenRequest(prompt = "海边", imageSize = "1536x768"), emptyList(), cfg)
            .getValue("generationConfig").jsonObject.getValue("imageConfig").jsonObject
        assertFalse(custom.containsKey("aspectRatio"))
        assertEquals("1536x768", custom["imageSize"]!!.jsonPrimitive.content)
    }

    @Test
    fun comflyImportGuessesStandardWorkflowMappingThatPatchesCorrectNodes() {
        // ComfyUI「导出（API）」的默认文生图工作流结构。
        val workflow = """
            {
              "3": {"class_type": "KSampler", "inputs": {"seed": 1, "steps": 20, "cfg": 8, "sampler_name": "euler", "scheduler": "normal",
                    "denoise": 1, "model": ["4", 0], "positive": ["6", 0], "negative": ["7", 0], "latent_image": ["5", 0]}},
              "4": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "model.safetensors"}},
              "5": {"class_type": "EmptyLatentImage", "inputs": {"width": 512, "height": 512, "batch_size": 1}},
              "6": {"class_type": "CLIPTextEncode", "inputs": {"text": "pos", "clip": ["4", 1]}},
              "7": {"class_type": "CLIPTextEncode", "inputs": {"text": "neg", "clip": ["4", 1]}},
              "8": {"class_type": "VAEDecode", "inputs": {"samples": ["3", 0], "vae": ["4", 2]}},
              "9": {"class_type": "SaveImage", "inputs": {"filename_prefix": "ComfyUI", "images": ["8", 0]}}
            }
        """.trimIndent()
        val nodes = ComflyWorkflow.nodes(workflow)
        val map = ComflyWorkflow.guess(nodes)
        assertTrue(ComflyWorkflow.isComplete(nodes, map))
        val mapJson = ComflyWorkflow.writeMap(map)
        assertEquals(map, ComflyWorkflow.readMap(mapJson))

        val (patched, saveNode) = ImageGenClient.patchComflyGraph(
            workflowJson = workflow,
            nodeMapJson = mapJson,
            defaultSize = "832x1216",
            request = ImageGenRequest(prompt = "sunlit studio", negative = "blurry"),
            seed = 7L,
        )
        assertEquals("9", saveNode)
        assertEquals("sunlit studio", patched["6"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("blurry", patched["7"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(832, patched["5"]!!.jsonObject["inputs"]!!.jsonObject["width"]!!.jsonPrimitive.int)
        assertEquals(7, patched["3"]!!.jsonObject["inputs"]!!.jsonObject["seed"]!!.jsonPrimitive.int)
    }

    @Test
    fun backendsWithoutReferenceSupportRefuseReferenceImagesInsteadOfDropping() = runTest {
        val client = ImageGenClient(tmp.newFolder("out"))
        val ref = tmp.newFile("ref.png").apply { writeBytes(validPng) }
        for (config in listOf(
            ImageGenConfig(provider = ImageGenProvider.NOVELAI),
            ImageGenConfig(provider = ImageGenProvider.COMFLY),
            ImageGenConfig(provider = ImageGenProvider.OPENAI, model = "dall-e-3"),
        )) {
            try {
                client.generate(
                    config.copy(apiKey = "k", baseUrl = "https://example.invalid"),
                    ImageGenRequest(prompt = "edit", referenceFiles = listOf(MessageAttachment(name = ref.name, mimeType = "image/png", localPath = ref.path, kind = AttachmentKind.IMAGE))),
                )
                fail("${config.provider}/${config.model} must reject reference images")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun magicByteAndGifFrameValidationRejectsFakeOrSingleFrameOutputs() {
        assertEquals("png", ImageGenClient.detectAndVerifyImageType(validPng, "png").ext)
        assertEquals("jpg", ImageGenClient.detectAndVerifyImageType(validJpeg, "jpeg").ext)
        assertEquals("webp", ImageGenClient.detectAndVerifyImageType(validWebp, "webp").ext)
        assertEquals("gif", ImageGenClient.detectAndVerifyImageType(buildMinimalGif(frames = 2), "gif").ext)

        try {
            ImageGenClient.detectAndVerifyImageType(buildMinimalGif(frames = 1), "gif")
            fail("single-frame GIF must be rejected")
        } catch (_: IOException) {
            // expected
        }
        try {
            ImageGenClient.detectAndVerifyImageType("""{"error":"nope"}""".toByteArray(), null)
            fail("error JSON must not be accepted as image")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test fun signaturesRequireCompleteHeadersAndTheCorrectRiffForm() {
        for (bytes in listOf(validPng.copyOf(7), validJpeg.copyOf(2), validWebp.copyOf(11),
            "RIFF1234WAVE".encodeToByteArray(), "xxxx1234WEBP".encodeToByteArray())) {
            assertEquals(null, ImageFileFormat.detect(bytes))
        }
        assertEquals(ImageFileFormat.WEBP, ImageFileFormat.detect("RIFF1234WEBP".encodeToByteArray()))
        org.junit.Assert.assertThrows(IOException::class.java) {
            ImageGenClient.detectAndVerifyImageType(validWebp, "png")
        }
    }

    private fun buildMinimalGif(frames: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(1, 0, 1, 0, 0x00, 0, 0)) // 1x1, no global color table
        repeat(frames) {
            out.write(0x2C) // image descriptor
            out.write(byteArrayOf(0, 0, 0, 0, 1, 0, 1, 0, 0x00)) // 1x1, no local color table
            out.write(0x02) // LZW min code size
            out.write(0x01) // 1 byte sub-block
            out.write(0x00)
            out.write(0x00) // sub-block terminator
        }
        out.write(0x3B) // trailer
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeFramedMsgPack(map: Map<String, Any>) {
        val payload = encodeSimpleMsgPackMap(map)
        val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array()
        write(len)
        write(payload)
    }

    private fun encodeSimpleMsgPackMap(map: Map<String, Any>): ByteArray {
        val out = ByteArrayOutputStream()
        assertTrue(map.size < 16)
        out.write(0x80 or map.size)
        for ((k, v) in map) {
            writeMsgPackStr(out, k)
            when (v) {
                is String -> writeMsgPackStr(out, v)
                is Int -> out.write(v and 0x7F)
                is ByteArray -> {
                    out.write(0xC4)
                    out.write(v.size)
                    out.write(v)
                }

                else -> error("unsupported test value: $v")
            }
        }
        return out.toByteArray()
    }

    private fun writeMsgPackStr(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        assertTrue(b.size < 32)
        out.write(0xA0 or b.size)
        out.write(b)
    }
}
