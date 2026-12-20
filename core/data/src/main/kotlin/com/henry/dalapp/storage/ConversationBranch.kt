package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CompactionRecord
import com.henry.dalapp.agent.MessageRole

/** Keep only the archive that was folded before the original question and its answer. */
internal fun Iterable<AgentMessage>.rewindMarker(): AgentMessage? {
    val prefix = lastOrNull { it.compaction?.turnStart != null }?.compaction?.turnStart ?: return null
    return AgentMessage(role = MessageRole.CHECKPOINT, content = prefix.content,
        compaction = CompactionRecord(0, 0, prefix.archivedThrough, turnStart = prefix, restored = true))
}
