package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentAction
import com.henry.dalapp.agent.AgentControl
import com.henry.dalapp.agent.AgentMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

class TurnBridge(private val invoke: suspend (String, String, String, JsonObject) -> JsonElement) {
    fun bind(owner: String, address: String, run: String, receive: suspend (String) -> AgentMessage) =
        TurnHandle({ invoke(owner, address, run, it) }, receive)
}

class TurnHandle internal constructor(
    private val call: suspend (JsonObject) -> JsonElement,
    private val receive: suspend (String) -> AgentMessage,
) : AgentControl {
    private val change = Channel<Unit>(Channel.CONFLATED)
    private suspend fun send(op: String, block: JsonObjectBuilder.() -> Unit = {}) =
        call(buildJsonObject { put("op", op); block() })
    suspend fun open() { send("open") }
    suspend fun close() { send("close") }

    suspend fun offer(item: SentLetter, later: Boolean) {
        send("offer") { put("id", item.id); put("revision",item.revision); put("later",later) }
        if (!later) change.trySend(Unit)
    }

    override suspend fun next(finished: Boolean): AgentAction {
        val reply = send("next") { put("finished", finished) }.jsonObject
        return when (val step = reply.getValue("step").jsonPrimitive.content) {
            "model" -> AgentAction.Model
            "finish" -> AgentAction.Finish
            "steer", "queued" -> AgentAction.Input(receive(reply.getValue("id").jsonPrimitive.content), step == "queued")
            else -> error("Unknown agent action")
        }
    }
    override suspend fun changed() = send("changed").jsonPrimitive.boolean
    override suspend fun awaitChange() {
        do { change.receive() } while (!changed())
    }
}
