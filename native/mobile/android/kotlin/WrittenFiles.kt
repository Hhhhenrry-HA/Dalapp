package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** The displayed version belongs to one committed action, not the current
 * head of a project path. File labels are never passed to the filesystem. */
internal class ChatFile(val run: Long, val metadata: JSONObject) {
    val path = metadata.getString("path").also { require(it.destinationLabel()) }
    val kind = metadata.getString("kind")
    val revision = metadata.getLong("revision")
}

internal suspend fun Phone.writtenFiles(who: Contact, run: Long): List<ChatFile> =
    (request("written_files", who) { put("run", run) } as JSONArray).objects().map { ChatFile(run, it) }

internal suspend fun Phone.writtenText(who: Contact, file: ChatFile): String {
    require(file.kind == "text")
    val data = verifiedBytes(file) { offset ->
        request("written_chunk", who) {
            put("run", file.run); put("version", file.metadata); put("offset", offset)
        } as JSONArray
    }
    return withContext(Dispatchers.Default) { data.decodeToString(throwOnInvalidSequence = true) }
}

internal suspend fun Phone.verifiedBytes(file: ChatFile, read: suspend (Int) -> JSONArray): ByteArray =
    verifiedBytes(file.metadata.getLong("size"), file.metadata.getString("digest"), read)

internal suspend fun Phone.verifiedBytes(length: Long, digestExpected: String,
    read: suspend (Int) -> JSONArray): ByteArray {
    val window = page.ticket()
    require(length in 0..(8L shl 20))
    val size = length.toInt()
    val data = ByteArray(size)
    var offset = 0
    do {
        if (!page.focused(window)) throw AccessExpired()
        val chunk = read(offset)
        val count = chunk.length()
        check(count <= size - offset && (count > 0 || size == 0))
        withContext(Dispatchers.Default) {
            for (i in 0 until count) data[offset + i] = chunk.getInt(i).also { check(it in 0..255) }.toByte()
        }
        offset += count
    } while (offset < size)
    withContext(Dispatchers.Default) {
        val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        check(digest == digestExpected)
    }
    if (!page.focused(window)) throw AccessExpired()
    return data
}

@Composable internal fun ColumnScope.WrittenFiles(phone: Phone, who: Contact, run: Long, back: () -> Unit) {
    var versions by remember { mutableStateOf<List<ChatFile>?>(null) }
    var selected by remember { mutableStateOf<ChatFile?>(null) }
    var text by remember(selected) { mutableStateOf<String?>(null) }
    var failure by remember(selected) { mutableIntStateOf(0) }
    val file = selected
    val leave = { if (file == null) back() else selected = null }
    BackHandler(onBack = leave)
    LaunchedEffect(file) {
        try {
            when {
                file == null -> versions = phone.writtenFiles(who, run)
                file.kind != "text" -> failure = R.string.panel_work_not_text
                else -> text = phone.writtenText(who, file)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = R.string.panel_work_unreadable }
    }
    TextButton(onClick = leave) { Text(stringResource(if (file == null) R.string.panel_work_return else R.string.panel_back)) }
    val entries = versions
    when {
        failure != 0 -> Problem(failure)
        entries == null || file != null && text == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        entries.isEmpty() -> Text(stringResource(R.string.panel_work_empty))
        file != null -> {
            Text(stringResource(R.string.panel_work_version, file.path, file.revision), style = MaterialTheme.typography.titleMedium)
            val body = requireNotNull(text)
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) { contents(body) }
        }
        else -> LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries) { item ->
                OutlinedButton(modifier = Modifier.action(PanelAction.WRITTEN_VERSION), onClick = { selected = item }) {
                    Text(stringResource(R.string.panel_work_version, item.path, item.revision))
                }
            }
        }
    }
}
