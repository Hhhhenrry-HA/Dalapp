package com.henry.dalapp.feature.environment

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.storage.PhoneHome
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The permission prompt belongs to the visible sheet; the endpoint belongs to the app process.
 * Re-entering device management or rotating the phone must never open or close it. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class PhoneHomeViewModel(val home: PhoneHome) : ViewModel() {
    private val working = MutableStateFlow(false)
    val busy = working.asStateFlow()
    private val problem = MutableStateFlow(false)
    val error = problem.asStateFlow()

    fun open(address: String) = change { home.open(address) }
    fun close() = change { home.close() }

    private fun change(block: suspend () -> Unit) {
        if (!working.compareAndSet(false, true)) return
        problem.value = false
        viewModelScope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { problem.value = true }
            finally { working.value = false }
        }
    }
}
