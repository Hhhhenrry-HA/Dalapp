package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * 创建本机答复交付协议的三个原生工具：
 * `read_work_requirements`、`request_approval`、`deliver_response`。
 * 三者均不触发普通工具执行审批（`readOnly = true`），与危险工具审批通道独立。
 */
fun createDeliverResponseTools(config: DeliverResponseConfig): List<AgentTool> {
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
                contentJson = DeliverResponseProtocol.READ_RESULT,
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
                contentJson = DeliverResponseProtocol.APPROVAL_RESULT,
            )
    }

    val deliverTool = object : AgentTool {
        override val concludesTurn: Boolean = true
        override val definition = ToolDefinition(
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            description = DeliverResponseProtocol.DELIVERY_DESCRIPTION,
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "body",
                            buildJsonObject {
                                put("type", JsonPrimitive("string"))
                                put("description", JsonPrimitive(DeliverResponseProtocol.DELIVERY_BODY_DESCRIPTION))
                            },
                        )
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("body")) })
                put("additionalProperties", JsonPrimitive(false))
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            if (DeliverResponseProtocol.extractBody(arguments) == null) {
                return ToolExecutionResult(
                    status = ToolOutcomeStatus.FAILED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive(DeliverResponseProtocol.DELIVERY_INVALID_BODY_ERROR))
                    }.toString(),
                )
            }
            return ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = DeliverResponseProtocol.DELIVERY_RESULT,
            )
        }
    }

    return listOf(readTool, approvalTool, deliverTool)
}
