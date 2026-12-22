package com.henry.dalapp.feature.chat.browser

import kotlinx.coroutines.CancellationException
import java.util.logging.Logger

/** A failed cleanup must not replace a returned attachment, the original failure, or cancellation. */
internal inline fun releaseBrowserResource(stage: String, release: () -> Unit) {
    try {
        release()
    } catch (failure: Exception) {
        // Cleanup callbacks can contain private URLs. Log the failing component and type only.
        Logger.getLogger("AssistantBrowser").warning("Cleanup $stage: ${failure.javaClass.name}")
    }
}

internal class BrowserOperationFailure(val stage: String, cause: Exception) : IllegalStateException(
    buildString {
        append(stage).append(": ").append(cause.javaClass.simpleName.ifBlank { cause.javaClass.name })
        // Network errors have already been classified without the underlying URL or credentials.
        if (cause is BrowserNetworkException || cause is IllegalArgumentException ||
            cause is IllegalStateException) {
            cause.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(300)) }
        }
    }, cause,
)

internal inline fun <T> browserStage(stage: String, work: () -> T): T = try {
    work()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: BrowserOperationFailure) {
    throw failure
} catch (failure: Exception) {
    throw BrowserOperationFailure(stage, failure)
}
