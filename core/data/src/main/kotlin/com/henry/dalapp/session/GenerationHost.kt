package com.henry.dalapp.session

enum class GenerationPhase { PREPARING, GENERATING, COMPACTING, APPROVAL }

data class GenerationProgress(
    val conversationId: String?,
    val phase: GenerationPhase = GenerationPhase.PREPARING,
)

/** Android keeps an explicitly submitted task alive until this block and its cleanup finish. */
interface GenerationHost {
    suspend fun <T> run(progress: GenerationProgress, block: suspend () -> T): T
    fun update(progress: GenerationProgress)
}

class GenerationUnavailable(cause: Throwable) : Exception(cause)
