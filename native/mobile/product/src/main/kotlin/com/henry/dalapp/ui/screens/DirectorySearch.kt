package com.henry.dalapp.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.JournalResults
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.location
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.navigation.Route

@Composable
internal fun DirectorySearch(inbox: Inbox, resident: AndroidResident, back: () -> Unit, open: (String) -> Unit,
    navigate: (Route) -> Unit, input: String, onInput: (String) -> Unit) {
    var remote by remember { mutableStateOf(false) }
    if (remote) {
        RemoteSearch(resident, input) { remote = false }
        return
    }
    val query = input.trim()
    val rows = remember(inbox, query) { (inbox.directory + inbox.groups).filter { it.name.contains(query, true) } }
    SubPageScaffold(stringResource(R.string.inbox_search_title), back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding().padding(horizontal = 16.dp)) {
            OutlinedTextField(input, onInput, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(stringResource(R.string.inbox_search_local_hint)) })
            TextButton(onClick = { remote = true }) {
                Text(stringResource(R.string.remote_search_choose))
            }
            JournalResults(resident, query, showEmpty = rows.isEmpty(), names = {
                items(rows, key = { it.key }) { row ->
                    Row(Modifier.fillMaxWidth().clickable { open(row.key) }.padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ChatAvatar(row.key, row.name, Modifier.size(44.dp))
                        PrimaryName(row.name)
                    }
                }
            }) { hit ->
                val room = hit.room
                navigate(if (room == null) Route.Chat(checkNotNull(hit.owner), hit.work, hit = hit.location)
                    else Route.Group(room, hit.seq))
            }
        }
    }
}
