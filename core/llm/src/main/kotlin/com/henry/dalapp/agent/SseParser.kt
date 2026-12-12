package com.henry.dalapp.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedReader

/**
 * 标准 SSE (Server-Sent Events) 行解析器，支持多行 data 拼接与协同取消。
 */
object SseParser {

    data class SseEvent(
        val event: String?,
        val data: String,
    )

    suspend fun parse(
        reader: BufferedReader,
        onEvent: suspend (SseEvent) -> Unit,
    ) {
        var eventName: String? = null
        val dataLines = ArrayList<String>()

        suspend fun dispatch() {
            if (dataLines.isEmpty()) {
                eventName = null
                return
            }
            val payload = dataLines.joinToString("\n")
            val name = eventName
            eventName = null
            dataLines.clear()
            onEvent(SseEvent(event = name, data = payload))
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val line = reader.readLine() ?: break
            when {
                line.isEmpty() -> dispatch()
                line.startsWith(":") -> continue
                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    val value = line.removePrefix("data:")
                    dataLines.add(if (value.startsWith(" ")) value.substring(1) else value)
                }
            }
        }
        dispatch()
    }
}

object RequestRedactor {
    private val secretPatterns = listOf(
        Regex("""("?(?:api[_-]?key|authorization|x-api-key|x-goog-api-key|token|secret)"?\s*[:=]\s*"?)(?:Bearer\s+)?([^"\s,}]+)""", RegexOption.IGNORE_CASE),
        Regex("""(Bearer\s+)([A-Za-z0-9._\-]{8,})""", RegexOption.IGNORE_CASE),
    )

    fun redact(text: String, maxLength: Int = 4_000): String {
        var cleaned = text
        for (pattern in secretPatterns) {
            cleaned = pattern.replace(cleaned) { match ->
                "${match.groupValues[1]}***"
            }
        }
        return if (cleaned.length > maxLength) {
            cleaned.take(maxLength) + "\n...[truncated ${cleaned.length - maxLength} chars]"
        } else {
            cleaned
        }
    }

    fun redactUrl(url: String): String {
        return url.replace(Regex("""([?&](?:key|api_key|token)=)[^&]+""", RegexOption.IGNORE_CASE), "$1***")
    }
}
