package com.henry.dalapp.feature.chat

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey

/** The Activity owns this subscription entry; the foreground task owns ongoing work. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ChatViewModel(val chat: LocalChat) : ViewModel()
