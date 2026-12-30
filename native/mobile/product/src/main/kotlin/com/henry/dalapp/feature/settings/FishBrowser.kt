package com.henry.dalapp.feature.settings


import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.speech.FishVoice
import com.henry.dalapp.speech.FishVoicePage
import com.henry.dalapp.speech.FishVoiceQuery
import com.henry.dalapp.speech.SpeechError
import com.henry.dalapp.speech.SpeechException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Page-local. Typing filters the starter catalog without sending each keystroke to Fish. */
internal class FishBrowser(
    private val scope: CoroutineScope,
    private val search: suspend (FishVoiceQuery, Int) -> FishVoicePage,
) {
    var query by mutableStateOf(FishVoiceQuery())
        private set
    var online by mutableStateOf(false)
        private set
    var voices by mutableStateOf(recommendedFishVoices(query))
        private set
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<SpeechError?>(null)
        private set
    var more by mutableStateOf(false)
        private set
    private var page = 0
    private var request: Job? = null

    fun show(next: FishVoiceQuery, online: Boolean) {
        request?.cancel()
        query = next
        this.online = online
        voices = if (online) emptyList() else recommendedFishVoices(next)
        page = 0
        loading = false
        failure = null
        more = false
        if (online) loadNext()
    }

    fun loadNext() {
        if (loading || !online || (page > 0 && !more)) return
        val next = page + 1
        val filters = query
        loading = true
        failure = null
        request = scope.launch {
            try {
                val result = search(filters, next)
                ensureActive()
                val previous = voices.size
                voices = (voices + result.voices).distinctBy(FishVoice::id)
                more = result.hasMore && voices.size > previous
                page = next
            } catch (error: SpeechException) {
                ensureActive()
                failure = error.error
            }
            loading = false
            request = null
        }
    }
}
