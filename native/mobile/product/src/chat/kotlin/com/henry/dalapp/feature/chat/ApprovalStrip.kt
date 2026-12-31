package com.henry.dalapp.feature.chat

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable
internal fun ApprovalStrip(chat: LocalChat, frame: ReplyFrame, names: Map<String, String>) {
    val review = remember(frame.ref, frame.review, frame.delegation) {
        ChatReview(frame.ref, frame.review, frame.delegation)
    }
    var expanded by remember(review) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.resident_reviewing), Modifier.weight(1f).padding(start = 8.dp))
        FilledTonalButton({ expanded = true }) { Text(stringResource(R.string.resident_review)) }
    }
    if (expanded) key(review) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { expanded = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(Modifier.fillMaxSize()) {
                InFocusedWindow { focused ->
                    DecisionPage(chat.resident, review, names, chat.saving, chat.error, { expanded = false }) { accepted ->
                        chat.decide(review, accepted, focused) { expanded = false }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DecisionPage(
    resident: AndroidResident,
    review: ChatReview,
    names: Map<String, String>,
    busy: Boolean,
    issue: Int?,
    close: () -> Unit,
    decide: (JsonObject?) -> Unit
) {
    var view by remember(review) { mutableStateOf<JsonObject?>(null) }
    var contents by remember(review) { mutableStateOf<List<Material>?>(null) }
    var error by remember(review) { mutableStateOf<Int?>(null) }
    LaunchedEffect(review) {
        try {
            val data = review.delegation ?: review.inspect(resident)
            view = data
            contents = withContext(Dispatchers.Default) { review.present(resident, data, names) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.chatIssue()
        }
    }
    Column(Modifier.safeDrawingPadding().dalappPageWidth().padding(horizontal = DalappSpacing.Page)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChatBackButton(close, 0)
            Text(stringResource(R.string.resident_preview), style = MaterialTheme.typography.titleLarge)
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(contents.orEmpty()) { it.Render() }
            if (contents == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        (error ?: issue)?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        val ready = contents != null && (review.delegation != null || view?.get("approval") is JsonObject)
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ decide(null) }, enabled = !busy) {
                Text(stringResource(R.string.resident_refuse))
            }
            Button({ decide(checkNotNull(view)) }, enabled = ready && !busy) {
                val action = (view?.get("approval") as? JsonObject)?.string("action")
                Text(
                    stringResource(
                        when (action) {
                            "approve_change" -> R.string.review_agree_change
                            "approve_write", "approve_large_write" -> R.string.resident_grant_write
                            "approve_private_reply", "approve_private_media" -> R.string.resident_share
                            "approve_scoped_parts" -> R.string.resident_prepare_delivery
                            else -> R.string.resident_allow
                        }
                    )
                )
            }
        }
    }
}

private suspend fun ChatReview.present(
    resident: AndroidResident,
    data: JsonObject,
    names: Map<String, String>
): List<Material> = buildList {
    if (delegation != null) {
        val action = data.getValue("action").jsonObject.getValue("Delegate").jsonObject
        val who = action.string("target")
        add(Material.Label(R.string.resident_delegate, names[who] ?: who))
        plain(action.string("instruction"))
        add(Material.Label(if (action.flag("follow")) R.string.assistant_delegate_resume else R.string.assistant_delegate_collect))
        return@buildList
    }
    data["forwarded_question"]?.jsonPrimitive?.contentOrNull?.let {
        add(Material.Label(R.string.resident_forward))
        plain(it)
    }
    val file = data["file"] as? JsonObject
    val large = data["large_write"] as? JsonObject
    val media = data["private_media"] as? JsonObject ?: data["scoped_parts"] as? JsonObject
    val reply = data["reply"] as? JsonArray
    val change = data.getValue("summary").jsonObject["change"] as? JsonObject
    val edit = file ?: large
    if (edit != null) {
        add(
            Material.Label(
                if (edit.flag("shared")) R.string.resident_public_project else R.string.resident_project,
                edit.string("project").checkedLabel()
            )
        )
        plain(edit.string("path").checkedLabel())
    }
    when {
        change != null -> presentChange(names.getValue(ref.owner), change)
        file != null -> {
            val before = (file["before"] as? JsonObject)?.string("text")
            changes(before.orEmpty(), file.string("after"))
            (file["before"] as? JsonObject)?.let { old ->
                add(Material.Label(R.string.resident_previous))
                plain(old.string("text"))
            }
            add(Material.Label(R.string.resident_replacement))
            plain(file.string("after"))
        }

        large != null -> {
            val old = large["previous"] as? JsonObject
            val previous = old?.let { proposed(resident, it.number("size"), it.string("sha256"), "before") }
            val updated = proposed(resident, large.number("after_bytes"), large.string("after_sha256"), "after")
            if (old == null || old.string("kind") == "text") {
                changes(previous?.decodeToString(throwOnInvalidSequence = true).orEmpty(),
                    updated.decodeToString(throwOnInvalidSequence = true))
            }
            if (old != null) {
                add(Material.Label(R.string.resident_previous))
                preview(old.string("kind"), checkNotNull(previous))
            }
            add(Material.Label(R.string.resident_replacement))
            preview("text", updated)
        }

        reply != null -> for ((i, entry) in reply.withIndex()) {
            val part = entry.jsonObject
            val version = part["file"] as? JsonObject
            if (version == null) plain(part.string("text")) else {
                add(Material.Version(version))
                preview(version.string("kind"), resident.fileBytes(ref, version, null, i))
            }
        }

        media != null -> for ((i, entry) in media.getValue("parts").jsonArray.withIndex()) {
            val part = entry.jsonObject
            check(part.number("position") == i.toLong())
            if ("path" in part) add(Material.Version(part))
            preview(part.string("kind"), proposed(resident, part.number("bytes"), part.string("sha256"), null, i))
        }

        else -> {
            val call = data.getValue("call").jsonObject
            val type = call.string("name")
            val shell = ShellTool.named(type)
            if (shell != null) {
                presentShell(shell, call.getValue("arguments").jsonObject, data.getValue("summary").jsonObject)
                return@buildList
            }
            val title = when (type) {
                "browser_open" -> R.string.tool_browser_open
                "browser_read" -> R.string.tool_browser_read
                "browser_capture" -> R.string.tool_browser_capture
                "browser_files" -> R.string.tool_browser_files
                "browser_evaluate" -> R.string.tool_browser_evaluate
                "browser_act" -> R.string.tool_browser_act
                "browser_close" -> R.string.tool_browser_close
                "generate_image" -> R.string.tool_image_generate
                "generate_speech" -> R.string.tool_generate_speech
                "web_search" -> R.string.tool_web_search
                "web_fetch" -> R.string.ext_fetch
                else -> if (type.startsWith("mcp_")) R.string.tool_mcp else null
            }
            if (title == null) plain(type) else add(Material.Label(title))
            for (resource in data.getValue("summary").jsonObject.getValue("resources").jsonArray) {
                plain(resource.jsonObject.string("name").checkedLabel())
            }
            val args = call.getValue("arguments").jsonObject
            if (type.startsWith("mcp_")) {
                val detail = data.getValue("summary").jsonObject.getValue("detail").jsonObject
                (detail["device"] as? JsonObject)?.let { device ->
                    plain(device.string("account").checkedLabel())
                    plain(device.string("package") + "@" + device.string("version") + " · " + device.string("entry"))
                }
                plain(detail.string("remote").checkedLabel())
                plain(args.toString())
            } else if (type == "generate_image") {
                add(Material.Label(R.string.tool_file_path, args.getValue("destination").jsonObject.string("path").checkedLabel()))
                add(Material.Label(if (args["preview"] == JsonPrimitive(true)) R.string.ext_private_image else R.string.ext_image_siblings))
                val spec = args.getValue("spec").jsonObject
                plain(spec.string("prompt"))
                val references = data.getValue("summary").jsonObject.getValue("detail").jsonObject.getValue("references").jsonArray
                if (references.isNotEmpty()) {
                    add(Material.Label(R.string.ext_image_sources))
                    for (source in references) plain(source.jsonObject.string("name").checkedLabel())
                }
                val scene = data.getValue("summary").jsonObject.getValue("detail").jsonObject["scene"] as? JsonObject
                if (scene != null) {
                    add(Material.Label(R.string.draw_depicted))
                    if (scene.flag("surcharge")) add(Material.Label(R.string.draw_novel_portrait_fee))
                    for (entry in scene.getValue("people").jsonArray) {
                        val person = entry.jsonObject
                        plain(person.string("name").checkedLabel())
                        if (person.flag("text_only")) add(Material.Label(R.string.draw_description_only))
                        person.string("appearance").takeIf { it.isNotBlank() }?.let { plain(it) }
                        for (hash in person.getValue("photos").jsonArray) {
                            val bytes = resident.read {
                                portraits(person.string("assistant"), buildJsonObject {
                                    put("action", "read")
                                    put("hash", hash.jsonPrimitive.content)
                                })
                            }
                            preview("image", bytes)
                        }
                    }
                }
                val options = spec - setOf("prompt", "use_recent_images", "reference_names", "depicted", "portrait_mode")
                if (options.isNotEmpty()) plain(JsonObject(options).toString())
            } else if (type == "generate_speech") {
                add(Material.Label(R.string.tool_file_path, args.getValue("destination").jsonObject.string("path").checkedLabel()))
                plain(args.string("text"))
                for (key in listOf("speed", "instructions", "format")) {
                    args[key]?.let { plain(it.jsonPrimitive.content) }
                }
            } else if (type.startsWith("browser_")) {
                args["page"]?.let { add(Material.Label(R.string.web_page_number, it.jsonPrimitive.content)) }
                args["url"]?.let { plain(it.jsonPrimitive.content) }
                if (args["mode"] == JsonPrimitive("interactive")) add(Material.Label(R.string.browser_keep))
                if (args["mode"] == JsonPrimitive("incognito")) add(Material.Label(R.string.browser_confirm_incognito))
                if (args["privateNetwork"] == JsonPrimitive(true)) add(Material.Label(R.string.browser_confirm_private))
                if (type == "browser_files") add(Material.Label(
                    when {
                        args["action"] != JsonPrimitive("download") -> R.string.browser_confirm_upload
                        args["destination"] != null -> R.string.web_write_download
                        else -> R.string.browser_confirm_download
                    }))
                (args["destination"] as? JsonObject)?.let { add(Material.Label(R.string.tool_file_path, it.string("path").checkedLabel())) }
                args["source"]?.let { plain(it.jsonPrimitive.content) }
                val options = args.filterKeys { it !in setOf("page","url","privateNetwork","source","destination") }
                if (options.isNotEmpty()) plain(JsonObject(options).toString())
            } else if (type == "web_fetch") {
                args["url"]?.jsonPrimitive?.contentOrNull?.let { plain(it) }
                (args["urls"] as? JsonArray)?.forEach { plain(it.jsonPrimitive.content) }
            } else if (type == "web_search") {
                plain(args.string("query"))
                args["max_results"]?.jsonPrimitive?.intOrNull?.let { add(Material.Label(R.string.ext_result_count, it.toString())) }
            }
            else plain(args.toString())
        }
    }
}
