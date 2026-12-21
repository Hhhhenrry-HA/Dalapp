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
