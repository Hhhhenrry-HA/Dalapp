package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ComflyMappingTest {
    private val graph = """
        {
          "1": {"class_type": "Conditioning", "inputs": {"text": ["9", 0], "prompt": "old positive", "negative": "old negative"}},
          "2": {"class_type": "Sampler", "inputs": {"seed": null, "noise_seed": 1, "positive": ["1", 0], "negative": ["1", 1]}},
          "3": {"class_type": "Latent", "inputs": {"width": 512, "height": 512}},
          "4": {"class_type": "SaveImage", "inputs": {"images": ["2", 0]}},
          "9": {"class_type": {}, "_meta": {"title": []}, "inputs": {"text": 42, "prompt": {}}},
          "version": 1,
          "metadata": ["untouched"]
        }
    """.trimIndent()

    private val mapping = mapOf(
        ComflyRole.POSITIVE to "1",
        ComflyRole.NEGATIVE to "1",
        ComflyRole.SEED to "2",
        ComflyRole.WIDTH to "3",
        ComflyRole.HEIGHT to "3",
        ComflyRole.SAVE_IMAGE to "4",
    )

    @Test
    fun aliasesUseWritableFieldsWithoutReplacingLinksOrUnmappedJson() {
        val nodes = ComflyWorkflow.nodes("\uFEFF$graph")
        assertEquals(listOf("1"), ComflyWorkflow.candidates(nodes, ComflyRole.POSITIVE).map { it.id })
        assertEquals(mapping, ComflyWorkflow.guess(nodes))
        val mappingJson = ComflyWorkflow.writeMap(mapping)
        assertEquals(mapping, ComflyWorkflow.readMap(mappingJson))
        assertTrue(ComflyWorkflow.isComplete(nodes, mapping))

        val (patched, output) = patch(workflowJson = "\uFEFF$graph", mappingJson = mappingJson, negative = "blurry")
        val original = AgentJson.parseToJsonElement(graph).jsonObject
        assertEquals("4", output)
        assertEquals(JsonPrimitive("sunlit studio"), patched.inputs("1")["prompt"])
        assertEquals(JsonPrimitive("blurry"), patched.inputs("1")["negative"])
        assertEquals(original.inputs("1")["text"], patched.inputs("1")["text"])
        assertEquals(JsonPrimitive(42L), patched.inputs("2")["noise_seed"])
        assertEquals(original.inputs("2")["seed"], patched.inputs("2")["seed"])
        assertEquals(JsonPrimitive(832), patched.inputs("3")["width"])
        assertEquals(JsonPrimitive(1216), patched.inputs("3")["height"])
        for (key in listOf("4", "9", "version", "metadata")) assertEquals(original[key], patched[key])
    }

    @Test
    fun sharedPromptFieldIsAConflictEvenWithNoNegativePrompt() {
        val sharedFieldGraph = graph.replace(", \"negative\": \"old negative\"", "")
        val nodes = ComflyWorkflow.nodes(sharedFieldGraph)
        assertFalse(ComflyWorkflow.isComplete(nodes, mapping))
        assertEquals(mapping - ComflyRole.NEGATIVE, ComflyWorkflow.guess(nodes))
        assertThrows(IllegalArgumentException::class.java) { patch(workflowJson = sharedFieldGraph) }
        assertThrows(IllegalArgumentException::class.java) { patch(workflowJson = sharedFieldGraph, negative = "blurry") }
    }

    @Test
    fun negativeRemainsOptionalButRequiredRolesMustBeMapped() {
        val nodes = ComflyWorkflow.nodes(graph)
        val noNegative = mapping - ComflyRole.NEGATIVE
        assertTrue(ComflyWorkflow.isComplete(nodes, noNegative))
        val mappingJson = ComflyWorkflow.writeMap(noNegative)
        assertEquals(JsonPrimitive("old negative"), patch(mappingJson = mappingJson).first.inputs("1")["negative"])
        assertThrows(IllegalArgumentException::class.java) { patch(mappingJson = mappingJson, negative = "blurry") }
        for (role in listOf(ComflyRole.POSITIVE, ComflyRole.WIDTH, ComflyRole.HEIGHT, ComflyRole.SEED, ComflyRole.SAVE_IMAGE)) {
            val missing = mapping - role
            assertFalse(ComflyWorkflow.isComplete(nodes, missing))
            assertThrows(IllegalArgumentException::class.java) { patch(mappingJson = ComflyWorkflow.writeMap(missing)) }
        }
    }

    @Test
    fun malformedRawMapCannotBeConfirmedOrApplied() {
        val nodes = ComflyWorkflow.nodes(graph)
        val invalidMaps = listOf(
            "{",
            "[]",
            """{"positive":"1","negative":{},"seed":"2","width":"3","height":"3","save_image":"4"}""",
            """{"positive":["1"],"seed":"2","width":"3","height":"3","save_image":"4"}""",
        )
        for (raw in invalidMaps) {
            assertFalse(ComflyWorkflow.isComplete(nodes, ComflyWorkflow.readMap(raw)))
            assertThrows(IllegalArgumentException::class.java) { patch(mappingJson = raw) }
        }
    }

    private fun patch(
        workflowJson: String = graph,
        mappingJson: String = ComflyWorkflow.writeMap(mapping),
        negative: String = "",
    ): Pair<JsonObject, String> = ImageGenClient.patchComflyGraph(
        workflowJson, mappingJson, "832x1216", ImageGenRequest(prompt = "sunlit studio", negative = negative), 42L,
    )

    private fun JsonObject.inputs(id: String): JsonObject = getValue(id).jsonObject.getValue("inputs").jsonObject
}
