package com.henry.dalapp.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.network.externalDocument
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private data class ArchiveLocation(
    val op: String, val title: String, val chat: JsonObject? = null, val thread: Long? = null,
    val before: JsonElement? = null,
)

// No active resident, clocks, connection settings or composer for a recovered copy.
@Composable
internal fun ArchiveReader(resident: AndroidResident, id: String, close: () -> Unit) {
    val label = stringResource(R.string.archive_read_only)
    val stack = remember(id) { mutableStateListOf(ArchiveLocation("inbox", label)) }
    val place = stack.last()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val window = LocalWindowInfo.current
    var pending by rememberSaveable(id) { mutableStateOf<Pair<String, String>?>(null) }
    var writing by remember { mutableStateOf(false) }
    fun message(resource: Int) = Toast.makeText(context, resource, Toast.LENGTH_SHORT).show()
    val save = rememberLauncherForActivityResult(SaveLocalDocument("application/octet-stream")) { result ->
        val file = pending
        pending = null
        if (result != null && file != null) {
            writing = true
            scope.launch {
                try {
                    val destination = result.getOrThrow()
                    context.saveDocument(destination, { window.isWindowFocused }) {
                        resident.archiveIo {
                            require(destination.externalDocument(context))
                            archiveAttachment(id, file.first, file.second)
                        }
                    }
                    message(R.string.resident_saved)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message(R.string.archive_failed) }
                finally { writing = false }
            }
        }
    }
    val back: () -> Unit = {
        if (!writing) {
            if (stack.size == 1) close() else stack.removeAt(stack.lastIndex)
        }
    }
    BackHandler(onBack = back)
    var attempt by remember { mutableIntStateOf(0) }
    var data by remember(place, attempt) { mutableStateOf<JsonObject?>(null) }
    var failed by remember(place, attempt) { mutableStateOf(false) }
    LaunchedEffect(place, attempt) {
        try {
            data = resident.archiveIo {
                archive(place.op, id) {
                    place.chat?.let {
                        put("address", it.string("address"))
                        put("room", it.getValue("room"))
                    }
                    place.thread?.let { put("thread", it) }
                    place.before?.let { put("before", it) }
                }.jsonObject
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    SubPageScaffold(place.title, back) { padding ->
        val page = data
        key(place) {
            LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding),
                contentPadding = PaddingValues(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (failed) item {
                    Text(stringResource(R.string.archive_read_failed), color = MaterialTheme.colorScheme.error)
                    TextButton({ attempt++ }) { Text(stringResource(R.string.archive_reload)) }
                } else if (page == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else {
                    val entries = (page["rows"] ?: page.getValue("lines")).jsonArray
                    if (place.op == "page" && place.thread == null && place.chat?.get("room") == JsonNull) item {
                        TextButton({
                            stack.add(ArchiveLocation("work", place.title, place.chat))
                        }) { Text(stringResource(R.string.archive_work)) }
                    }
                    if (entries.isEmpty()) item { Text(stringResource(R.string.archive_empty)) }
                    items(entries) { entry ->
                        val row = entry.jsonObject
                        when (place.op) {
                            "inbox" -> TextButton({ stack.add(ArchiveLocation("page", row.string("name"), row)) },
                                Modifier.fillMaxWidth()) {
                                Text(row.string("name"))
                                if (row["room"] != JsonNull) Text(stringResource(R.string.archive_group))
                            }
                            "work" -> TextButton({
                                stack.add(ArchiveLocation("page", row.string("title"), place.chat, row.number("id")))
                            }, Modifier.fillMaxWidth()) { Text(row.string("title")) }
                            else -> {
                                val author = if ("members" in row)
                                    stringResource(R.string.group_profile_changed, row.string("title"))
                                else row["from"]?.jsonPrimitive?.contentOrNull ?: stringResource(R.string.home_me)
                                SectionCard(author) {
                                    row["members"]?.jsonArray?.let { names ->
                                        Text(stringResource(R.string.group_member_count, names.size))
                                        if (names.isNotEmpty()) Text(names.joinToString("、") { it.jsonPrimitive.content })
                                    }
                                    val body = row.string("body")
                                    if (body.isNotEmpty()) SelectionContainer { Text(body) }
                                    row.getValue("files").jsonArray.forEach { item ->
                                        val file = item.jsonObject
                                        val name = file.string("name")
                                        Text(name, style = MaterialTheme.typography.bodySmall)
                                        TextButton({
                                            pending = file.string("id") to file.string("sha256")
                                            try { save.launch(name.substringAfterLast('/')) }
                                            catch (_: android.content.ActivityNotFoundException) {
                                                pending = null
                                                message(R.string.composer_file_picker_unavailable)
                                            }
                                        }, enabled = pending == null && !writing) {
                                            Text(stringResource(R.string.resident_save_file))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val next = page["next"]?.takeUnless { it == JsonNull }
                    if (next != null) item {
                        OutlinedButton({ stack.add(place.copy(before = next)) }) { Text(stringResource(R.string.archive_earlier)) }
                    }
                }
            }
        }
    }
}
