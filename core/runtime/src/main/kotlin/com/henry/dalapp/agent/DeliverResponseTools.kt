package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/** Both routes share the review contract. Only the group route can ask peers to reply. */
fun createDeliverResponseTools(config: DeliverResponseConfig): List<AgentTool> = reviewTools(config) + deliverTool

fun GroupTurn.replyTools(): List<AgentTool> = if (delivery.enabled) reviewTools(delivery) + tool() else listOf(tool())

private fun reviewTools(config: DeliverResponseConfig): List<AgentTool> {
    val requirements = config.effectiveWorkRequirements.trim()
    val readDescription = if (requirements.isEmpty()) {
        DeliverResponseProtocol.READ_DESCRIPTION
    } else {
        "${DeliverResponseProtocol.READ_DESCRIPTION}\n\n$requirements"
    }
    val emptySchema = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", buildJsonObject {})
        put("required", buildJsonArray {})
        put("additionalProperties", JsonPrimitive(false))
    }

    val readTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = DeliverResponseProtocol.READ_REQUIREMENTS_TOOL,
            description = readDescription,
            parametersSchema = emptySchema,
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = DeliverResponseProtocol.READ_RECEIPT,
            )
    }

    val approvalTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = DeliverResponseProtocol.REQUEST_APPROVAL_TOOL,
            description = DeliverResponseProtocol.APPROVAL_DESCRIPTION,
            parametersSchema = emptySchema,
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = DeliverResponseProtocol.APPROVAL_RECEIPT,
            )
    }

    return listOf(readTool, approvalTool)
}

internal val deliveryBodySchema = buildJsonObject {
    put("type", JsonPrimitive("string"))
    put("description", JsonPrimitive(DeliverResponseProtocol.DELIVERY_BODY_DESCRIPTION))
}

private val deliverTool = object : AgentTool {
    override val concludesTurn = true
    override val definition = ToolDefinition(
        name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
        description = DeliverResponseProtocol.DELIVERY_DESCRIPTION,
        parametersSchema = buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", buildJsonObject { put("body", deliveryBodySchema) })
            put("required", buildJsonArray { add(JsonPrimitive("body")) })
            put("additionalProperties", JsonPrimitive(false))
        },
        readOnly = true,
    )

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
        if (DeliverResponseProtocol.extractBody(arguments) == null) {
            ToolExecutionResult(ToolOutcomeStatus.FAILED, DeliverResponseProtocol.INVALID_BODY_RECEIPT)
        } else {
            ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, DeliverResponseProtocol.DELIVERY_RECEIPT)
        }
}
