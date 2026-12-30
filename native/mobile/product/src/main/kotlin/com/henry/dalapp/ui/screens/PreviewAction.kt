package com.henry.dalapp.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Own the click before the next frame disables the button. Stopping the wait
 * cannot recall a paid request, so keep the slot until that operation exits. */
internal class PreviewAction {
    private var running by mutableStateOf<Job?>(null)
    val busy get() = running != null

    fun start(scope: CoroutineScope, work: suspend () -> Unit) {
        if (busy) return
        val job = scope.launch(start = CoroutineStart.LAZY) { work() }
        running = job
        job.invokeOnCompletion { running = null }
        job.start()
    }

    fun stop() { running?.cancel() }
}
