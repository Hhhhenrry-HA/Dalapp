package com.henry.dalapp.env

import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** No file handles enter the JS process. A running calculation owns neither a lock nor a writable path. */
class WorkspaceTransform internal constructor(private val run: RunFiles) {
    private val space = run.space
    companion object {
        const val MAX_FILE_BYTES = 1024 * 1024
        const val MAX_INLINE_BYTES = 16 * 1024
    }

    suspend fun transform(input: String?, output: String?, compute: suspend (String?) -> String): ToolExecutionResult {
        val batch = FileBatch(run)
        val text = space.exclusive {
            if (output != null) {
                require(WorkspacePath.deliverySegments(output) != null && space.view.stat(output) == null) {
                    "Choose a new relative output path."
                }
                batch.capture(output)
                require(batch.entry(output) == null)
            }
            input?.let { path ->
                require(WorkspacePath.deliverySegments(path) != null) { "Expected a relative input path." }
                val source = requireNotNull(space.view.stat(path)) { "Input file unavailable." }
                require(!source.directory && source.size in 0L..MAX_FILE_BYTES.toLong()) { "Expected a UTF-8 file up to $MAX_FILE_BYTES bytes." }
                requireNotNull(batch.capture(path, text = true)).fileText()
            }
        }
        val value = compute(text)
        currentCoroutineContext().ensureActive()
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= MAX_FILE_BYTES) { "Result exceeds $MAX_FILE_BYTES bytes." }
        val warning = if (output == null) {
            require(bytes.size <= MAX_INLINE_BYTES) { "Specify an output file for results over $MAX_INLINE_BYTES bytes." }
            null
        } else space.exclusive {
            batch.save(output, bytes)
            batch.commit()
        }
        return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
            put("ok", true)
            put("workspace", LOCAL_WORKSPACE_ID)
            if (output == null) put("text", value) else {
                put("path", output); put("sizeBytes", bytes.size)
            }
            if (warning != null) put("warning", warning)
        }.toString())
    }
}
