package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.ModelPreset

/** One random choice for the next submission. Merely viewing an estimate never writes messages. */
internal class NextTurnPrelude {
    private val records by lazy { DeliverResponseProtocol.buildPreludeMessages(now = 0L) }

    fun forRequest(config: DeliverResponseConfig, preset: ModelPreset): List<AgentMessage> =
        if (DeliverResponseProtocol.isActive(config, preset)) records else emptyList()
}
