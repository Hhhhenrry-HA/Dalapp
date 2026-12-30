package com.henry.dalapp.feature.settings

import com.henry.dalapp.R

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import com.henry.dalapp.speech.FishLanguage
import com.henry.dalapp.speech.FishSort
import com.henry.dalapp.speech.FishVoiceQuery
import com.henry.dalapp.speech.FishVoiceType
import com.henry.dalapp.ui.components.DalappSpacing

@Composable
internal fun FishFilters(query: FishVoiceQuery, online: Boolean, show: (FishVoiceQuery, Boolean) -> Unit) {
    val focus = LocalFocusManager.current
    fun search(next: FishVoiceQuery = query) {
        focus.clearFocus()
        show(next, true)
    }
    Column {
        OutlinedTextField(
            value = query.keyword,
            onValueChange = { show(query.copy(keyword = it), false) },
            label = { Text(stringResource(R.string.speech_settings_voice_search)) },
            trailingIcon = {
                TextButton(onClick = { search() }) { Text(stringResource(R.string.speech_settings_voice_search_button)) }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
            FishFilter(query.type, FishVoiceType.entries, { type ->
                when (type) {
                    FishVoiceType.ALL -> R.string.fish_library_all
                    FishVoiceType.FEMALE -> R.string.fish_library_female
                    FishVoiceType.MALE -> R.string.fish_library_male
                }
            }) { show(query.copy(type = it), online) }
            FishFilter(query.language, FishLanguage.entries, { language ->
                when (language) {
                    FishLanguage.CHINESE -> R.string.speech_settings_language_zh
                    FishLanguage.ANY -> R.string.fish_library_any_language
                    FishLanguage.JAPANESE -> R.string.speech_settings_language_ja
                    FishLanguage.ENGLISH -> R.string.speech_settings_language_en
                }
            }) { search(query.copy(language = it)) }
            FishFilter(query.sort, FishSort.entries, { sort ->
                when (sort) {
                    FishSort.POPULAR -> R.string.fish_library_popular
                    FishSort.SCORE -> R.string.fish_library_score
                    FishSort.NEWEST -> R.string.fish_library_newest
                }
            }) { search(query.copy(sort = it)) }
        }
    }
}

@Composable
private fun <T> FishFilter(value: T, choices: List<T>, label: (T) -> Int, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { open = true }, label = { Text(stringResource(label(value))) },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null) })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(stringResource(label(choice))) }, onClick = {
                    open = false
                    select(choice)
                })
            }
        }
    }
}
