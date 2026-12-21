package com.henry.dalapp.session

enum class GenerationPhase { PREPARING, GENERATING, COMPACTING, APPROVAL }

data class GenerationProgress(
    val conversationId: String,
    val phase: GenerationPhase = GenerationPhase.PREPARING,
    /** A collective operation may need approval and still have another member actively working. */
    val keepsAwake: Boolean = phase != GenerationPhase.APPROVAL,
)

/**
 * Main-confined lifetime of a submitted foreground operation, including cleanup. Distinct
 * conversation IDs may overlap. Delegated operations call [run] from an independent scope
 * while the originating run is still attached. The conversation exists before submission.
 */
interface GenerationHost {
    suspend fun <T> run(progress: GenerationProgress, block: suspend () -> T): T
    fun update(progress: GenerationProgress)
}

class GenerationUnavailable(cause: Throwable) : Exception(cause)

/** Only an explicit Stop action produces this cause, never a service timeout or teardown. */
class GenerationStopped : kotlinx.coroutines.CancellationException("Generation stopped by user")
