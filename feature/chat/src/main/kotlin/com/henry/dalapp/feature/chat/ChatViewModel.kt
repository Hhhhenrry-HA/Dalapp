package com.henry.dalapp.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey

/** The Activity owns this subscription entry; the foreground task owns ongoing work. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ChatViewModel(val chat: LocalChat) : ViewModel() {
    enum class Creation { IDLE, SAVING, COMPLETE, FAILED }

    var createdId: String? = null
        private set
    private val creating = MutableStateFlow(Creation.IDLE)
    val creation = creating.asStateFlow()

    fun createAssistant(name: String, identity: String, soul: String) {
        val prior = creating.value
        if (prior != Creation.IDLE && prior != Creation.FAILED) return
        if (!creating.compareAndSet(prior, Creation.SAVING)) return
        viewModelScope.launch {
            try {
                createdId = chat.createAssistant(name, identity, soul)
                creating.value = Creation.COMPLETE
            } catch (cancelled: CancellationException) {
                creating.value = Creation.IDLE
                throw cancelled
            } catch (_: Exception) {
                creating.value = Creation.FAILED
            }
        }
    }

    fun clearCreation() {
        val prior = creating.value
        if (prior != Creation.SAVING) creating.compareAndSet(prior, Creation.IDLE)
    }
}
