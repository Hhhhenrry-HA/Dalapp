package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonPrimitive

internal class SummaryRecords private constructor(val previous: String, val archive: String, val background: String) {
    companion object {
        fun from(previous: String, archived: List<AgentMessage>, retained: List<AgentMessage>, pinnedIds: Set<String>): SummaryRecords {
            val tailIds = pinnedIds + retained.map { it.id }
            val archivedIds = archived.mapTo(HashSet()) { it.id }
            val captured = archived + retained.filterNot { it.id in archivedIds }
            val receipts = ToolReceipts(captured)
            val preludeIds = buildSet {
                var i = 0
                while (i < captured.size) {
                    val prelude = DeliverResponseProtocol.matchPreludeAt(captured, i)
                    if (prelude != null) {
                        addAll(prelude.ids)
                        i += prelude.messages.size
                    } else {
                        i++
                    }
                }
            }
            val privacy = SummarySourcePrivacy(captured, receipts, preludeIds)
            val archiveText = RecordLines()
            val backgroundText = RecordLines()
            var toolBatch = archiveText
            for (message in HistoryProjector.projectForModel(captured.filterNot { it.role == MessageRole.CHECKPOINT })) {
                val sink = when {
                    message.id in tailIds -> backgroundText
                    // A synthesized missing receipt belongs to the same group as its call.
                    message.role == MessageRole.TOOL && message.toolStatus == ToolOutcomeStatus.UNCONFIRMED -> toolBatch
                    else -> archiveText
                }
                if (message.role == MessageRole.ASSISTANT) toolBatch = sink
                val text = privacy.format(message) ?: continue
                sink.append(message.role, text)
            }
            return SummaryRecords(privacy.clean(previous), archiveText.toString(), backgroundText.toString())
        }
    }
}

private class RecordLines {
    private val text = StringBuilder()
    private var turn = 0

    fun append(role: MessageRole, record: String) {
        if (turn == 0 || role == MessageRole.USER) {
            if (text.isNotEmpty()) text.append('\n')
            text.append("第 ").append(++turn).append(" 段历史:\n")
        }
        if (text.last() != '\n') text.append('\n')
        text.append(record)
    }

    override fun toString(): String = text.toString()
}

private class SummarySourcePrivacy(
    messages: List<AgentMessage>,
    private val receipts: ToolReceipts,
    private val preludeIds: Set<String>,
) {
    private val privatePaths = messages.asSequence().flatMap { it.attachments.asSequence() }
        .map { it.localPath }.filter { it.isNotBlank() }.flatMap {
            sequenceOf(it, it.replace('\\', '/'), it.replace('/', '\\'))
        }.flatMap { value -> sequenceOf(value, JsonPrimitive(value).toString().removeSurrounding("\"")) }
        .distinct().sortedByDescending { it.length }.toList()

    fun clean(text: String): String {
        var safe = text.replace("\r\n", "\n").trim()
        for (path in privatePaths) safe = safe.replace(path, "[local file]", ignoreCase = true)
        safe = privateAppPath.replace(safe, "[local file]")
        safe = fileUri.replace(safe, "[local file]")
        safe = embeddedData.replace(safe, "[binary omitted]")
        safe = binaryField.replace(safe) { "${it.groupValues[1]}\"[binary omitted]\"" }
        if (!safe.isWellFormedSummaryUtf16()) throw SummaryRequestException("摘要资料含有无效字符。")
        return safe
    }

    fun format(message: AgentMessage): String? {
        if (message.id in preludeIds) return null
        return when (message.role) {
            MessageRole.USER -> if (message.isGroupInput || message.isDelegationEvent || message.delegationSource != null) {
                withAttachments(message, message.modelUserText())
            } else "用户: ${withAttachments(message).ifBlank { "[空]" }}"
            MessageRole.ASSISTANT -> {
                val byCall = receipts[message.id]
                val parts = buildList {
                    val reply = message.assistantExpressionTextOrNull()?.let(::clean) ?: withAttachments(message)
                    reply.takeIf { it.isNotEmpty() }?.let(::add)
                    message.toolCalls.filterNot { it.name == TASK_PLAN_TOOL_NAME }.forEach { call ->
                        val delivered = DeliverResponseProtocol.deliveredBodyOrNull(call, byCall[call.id])
                        if (delivered != null) {
                            clean(delivered).takeIf { it.isNotEmpty() }?.let(::add)
                        } else {
                            add("工具调用: ${clean(call.name)} ${clean(call.argumentsJson).ifBlank { "{}" }}")
                        }
                    }
                }
                parts.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "助手: ")
            }
            MessageRole.TOOL -> {
                if (message.privateToTurn || message.toolName == TASK_PLAN_TOOL_NAME) return null
                if (message.toolName == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL &&
                    message.toolStatus == ToolOutcomeStatus.SUCCEEDED
                ) {
                    return null
                }
                val status = message.toolStatus?.name?.lowercase() ?: "unknown"
                // Pending or interrupted operations do not become evidence of successful execution.
                val body = when (message.toolStatus) {
                    ToolOutcomeStatus.PENDING, ToolOutcomeStatus.RUNNING, ToolOutcomeStatus.AWAITING_APPROVAL -> ""
                    else -> withAttachments(message)
                }
                "工具(${clean(message.toolName.orEmpty())}) [$status]: ${body.ifBlank { "[无结果]" }}"
            }
            MessageRole.NOTICE, MessageRole.CHECKPOINT -> null
        }
    }

    private fun withAttachments(message: AgentMessage, text: String = message.content) = buildString {
        append(clean(text))
        for (attachment in message.attachments) {
            if (isNotEmpty()) append('\n')
            val name = clean(attachment.name.substringAfterLast('/').substringAfterLast('\\'))
            val mimeType = clean(attachment.mimeType)
            append("附件: ").append(name).append(" (").append(mimeType)
            append(", ").append(attachment.kind.name).append(", ").append(attachment.sizeBytes).append(" bytes)")
        }
    }

    private companion object {
        val privateAppPath = Regex("""(?i)(?:/data/(?:data|user(?:_de)?/\d+)/|/storage/emulated/\d+/Android/data/)[^\s"'<>`]+""")
        val fileUri = Regex("""(?i)\b(?:file|content)://[^\s"'<>`]+""")
        val embeddedData = Regex("""(?i)\bdata:[a-z][\w.+-]*/[\w.+-]+(?:;[\w.+-]+(?:=[\w.+-]+)?)*,[^\s"'<>`)]+""")
        val binaryField = Regex("""(?i)("(?:b64(?:_json)?|base64|inline_data|inlineData)"\s*:\s*)"[A-Za-z0-9+/_=\-]+""" + '"')
    }
}
