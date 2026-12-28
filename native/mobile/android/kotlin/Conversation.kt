package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

internal data class Model(val service: String, val name: String)
internal data class Models(val revision: Long, val policy: Long, val historyEpoch: Long,
    val available: List<Model>, val chosen: Model?, val services: List<ServiceRow>)
internal data class Turn(val number: Long, val version: Long?, val question: String, val answer: String?,
    val forwardedBy: Long? = null, val wroteFiles: Boolean = false, val hasReply: Boolean = false) {
    // An edit or completion can replace an existing question without changing its sequence.
    val rowId get() = "$number:$version:${answer != null}"
}
internal data class History(val turns: List<Turn>, val next: JSONObject?, val revision: Long,
    val revocable: Set<Long>)

internal suspend fun Phone.lookup(who: Contact, id: String, origin: Long? = null): Long =
    (request("lookup", who) { put("request", id); if (origin != null) put("origin", origin) } as Number).toLong()

internal suspend fun Phone.revokeForwarder(who: Contact, origin: Long) {
    request("revoke_forwarder", who) { put("origin", origin) }
    page.app.arrivals.changed()
}

internal suspend fun Phone.models(who: Contact): Models {
    val view = request("models", who) as JSONObject
    val available = view.getJSONArray("available").objects().flatMap { service ->
        service.getJSONArray("models").objects().map { Model(service.getString("id"), it.getString("name")) }
    }
    val selected = view.optJSONObject("selected")?.let {
        Model(it.getString("service"), it.getJSONObject("model").getString("name"))
    }?.takeIf { it in available }
    return Models(view.getLong("revision"), view.getLong("policy"), view.getLong("history_epoch"),
        available, selected, view.serviceRows())
}

internal suspend fun Phone.history(who: Contact, after: JSONObject? = null): History {
    val page = request("history", who) { put("limit", 20); if (after != null) put("after", after) } as JSONObject
    val turns = page.getJSONArray("records").objects().map {
        Turn(it.getLong("seq"), if (it.isNull("version")) null else it.getLong("version"),
            it.getString("question"), if (it.isNull("answer")) null else it.getString("answer"),
            if (it.getBoolean("forwarded")) it.getLong("origin") else null, it.getBoolean("wrote_files"), it.getBoolean("has_reply"))
    }
    val active = page.getJSONArray("revocable")
    return History(turns, page.optJSONObject("next"), page.getLong("revision"),
        (0 until active.length()).mapTo(mutableSetOf(), active::getLong))
}

private val working = setOf("Accepted", "Requesting", "AwaitingApproval", "Writing", "Stopping")

@Composable internal fun ColumnScope.Conversation(phone: Phone, who: Contact, back: () -> Unit) {
    val editor = remember(who) { mutableStateOf("") }
    var draft by editor
    val listening = phone.page.dictation.phase != null
    val window = phone.page.windowTicket
    val focused = LocalWindowInfo.current.isWindowFocused
    var cursor by remember { mutableStateOf<JSONObject?>(null) }
    var files by remember { mutableStateOf(false) }
    var history by remember(window, files, cursor) { mutableStateOf<History?>(null) }
    val turns = history?.turns
    val list = key(cursor) { rememberLazyListState() }
    var work by remember(window, files, cursor) { mutableStateOf<WorkStatus?>(null) }
    val last = work?.run
    val phase = work?.phase.orEmpty()
    var settings by remember(who, window) { mutableStateOf(false) }
    var services by remember(who) { mutableStateOf(emptyList<ServiceRow>()) }
    var selecting by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf(emptyList<Model>()) }
    var chosen by remember { mutableStateOf<Model?>(null) }
    var revision by remember { mutableLongStateOf(0L) }
    var policy by remember { mutableLongStateOf(0L) }
    var historyEpoch by remember { mutableLongStateOf(0L) }
    var compression by remember(window, focused, cursor) { mutableStateOf<JSONObject?>(null) }
    var compressionSummary by remember(compression) { mutableStateOf(compression?.optString("draft").orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var uncertain by remember { mutableStateOf(false) }
    var pendingSend by remember { mutableStateOf<String?>(null) }
    var revoking by remember(window, focused, cursor) { mutableStateOf<Long?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val inFlight = phase in working
    fun perform(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try { work(); refresh++ }
            catch (e: CancellationException) { throw e }
            catch (e: Rejected) {
                error = when (e.code) {
                    "missing" -> R.string.panel_unbound
                    "busy" -> R.string.panel_busy
                    "budget" -> R.string.service_budget
                    "invalid" -> R.string.panel_bad_message
                    "stale", "denied" -> R.string.panel_status_changed
                    else -> R.string.panel_uncertain
                }
                uncertain = error == R.string.panel_uncertain
                // Reload the current selection; the unsent draft stays in the editor.
                if (e.code == "stale") refresh++
            } catch (_: Exception) { uncertain = true; error = R.string.panel_uncertain }
            finally { busy = false }
        }
    }
    val request = work?.waiting
    var reviewing by remember(window, request) { mutableStateOf(false) }
    var decision by remember(last) { mutableStateOf<Boolean?>(null) }
    val arrivals by phone.page.app.arrivals.changes.collectAsState()
    LaunchedEffect(refresh, arrivals, window, focused, files, cursor) {
        if (window == null || !focused || files) return@LaunchedEffect
        try {
            val models = phone.models(who)
            revision = models.revision
            policy = models.policy
            historyEpoch = models.historyEpoch
            available = models.available
            chosen = models.chosen
            services = models.services
            // Another window can have submitted work since the directory was read.
            // A hint on the row must never select an operation for this chat.
            val id = if (cursor == null) phone.latestPrivate(who) else null
            work = id?.let { phone.status(who, it) }
            history = phone.history(who, cursor)
            if (id == null || work?.phase !in working) return@LaunchedEffect
            do {
                delay(700)
                work = phone.status(who, id)
            } while (work?.phase in working)
            val refreshed = phone.models(who)
            revision = refreshed.revision
            policy = refreshed.policy
            historyEpoch = refreshed.historyEpoch
            available = refreshed.available
            chosen = refreshed.chosen
            services = refreshed.services
            history = phone.history(who)
        } catch (e: CancellationException) { throw e }
        catch (e: Rejected) {
            work = null
            if (e.code == "stale" && cursor != null) cursor = null
            error = if (e.code == "stale") R.string.panel_status_changed else R.string.panel_failed
        }
        catch (_: Exception) { work = null; error = R.string.panel_failed }
    }
    if (settings) {
        ServicePanel(phone, who, services) { settings = false; refresh++ }
        return
    }
    var replyRun by remember(who, cursor) { mutableStateOf<Long?>(null) }
    replyRun?.let { id ->
        key(id) { ReplyPanel(phone, who, id) { replyRun = null; refresh++ } }
        return
    }
    val recovery = work?.recovery
    var checking by remember(who, window, focused, recovery) { mutableStateOf(false) }
    if (checking && recovery != null && window != null && focused) {
        RecoveryPanel(recovery, busy, back = { checking = false }) { receipt ->
            perform {
                try { recovery.confirm(phone, window, receipt) }
                finally { checking = false; refresh++ }
            }
        }
        return
    }
    var readingWork by remember(who, window, cursor) { mutableStateOf<Long?>(null) }
    val readingRun = readingWork
    if (readingRun != null && focused && window != null) {
        key(readingRun) { WrittenFiles(phone, who, readingRun) { readingWork = null; refresh++ } }
        return
    }
    if (request != null && reviewing) {
        key(request, window) {
            ReviewPanel(phone, request, busy, back = { reviewing = false }) { pending, allow ->
                perform {
                    try {
                        pending.decide(allow)
                        decision = allow
                    } finally {
                        if (work?.waiting == request) work = work?.copy(waiting = null)
                        reviewing = false
                    }
                }
            }
        }
        return
    }
    if (files) {
        BackHandler { files = false }
        DocumentPanel(phone, who) { files = false }
        return
    }
    val plan = compression
    if (plan != null && window != null && focused) {
        BackHandler { compression = null }
        TextButton(enabled = !busy, onClick = { compression = null }) { Text(stringResource(R.string.panel_back)) }
        Text(stringResource(R.string.panel_compress_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.panel_compress_hint), Modifier.padding(vertical = 8.dp))
        OutlinedTextField(compressionSummary, { compressionSummary = it }, modifier = Modifier.fillMaxWidth().weight(1f),
            enabled = !busy)
        if (error != 0) Problem(error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            TextButton(enabled = !busy, onClick = { compression = null }) { Text(stringResource(R.string.panel_cancel)) }
            Button(modifier = Modifier.action(PanelAction.CONFIRM_COMPRESS),
                enabled = !busy && compressionSummary.isNotBlank(), onClick = {
                    val text = compressionSummary
                    perform {
                        phone.request("apply_compression") { put("plan", plan); put("summary", text) }
                        compression = null
                    }
                }) { Text(stringResource(R.string.panel_compress_confirm)) }
        }
        return
    }
    val chat = rememberChatWindow(phone, who, last?.takeIf {
        focused && cursor == null && request == null && !selecting && !listening &&
            (phase == "Accepted" || phase == "Requesting")
    })
    val visit = chat?.visit?.takeIf { it.offered }
    val web = visit?.page
    if (visit != null && web != null) {
        key(visit) { BrowserPanel(who, visit, web) }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = back) { Text(stringResource(R.string.panel_back)) }
        Text(who.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, modifier = Modifier.weight(1f))
        if (chosen != null && cursor == null && !inFlight) {
            TextButton(modifier = Modifier.action(PanelAction.COMPRESS), enabled = !busy && !listening && focused,
                onClick = { perform {
                    try {
                        compression = phone.request("preview_compression", who) { put("keep", 2) } as JSONObject
                    } catch (e: Rejected) {
                        if (e.code == "missing") { error = R.string.panel_compress_nothing; return@perform }
                        throw e
                    }
                } }) { Text(stringResource(R.string.panel_compress)) }
        }
        TextButton(modifier = Modifier.action(PanelAction.WORK_FILES), enabled = !busy && !listening,
            onClick = { files = true }) { Text(stringResource(R.string.panel_work)) }
    }
    if (cursor == null && turns != null && !inFlight) Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f)) {
            if (available.isNotEmpty()) {
                TextButton(modifier = Modifier.action(PanelAction.CHOOSE_MODEL),
                    onClick = { selecting = true }, enabled = !busy && !listening && focused) {
                    Text(chosen?.let { "${it.service} · ${it.name}" } ?: stringResource(R.string.panel_select), maxLines = 2)
                }
                DropdownMenu(expanded = selecting, onDismissRequest = { selecting = false }) {
                    available.forEach { model ->
                        DropdownMenuItem(text = { Text("${model.service} · ${model.name}") }, onClick = {
                            selecting = false
                            perform { phone.request("choose", who) {
                                put("expected", revision); put("service", model.service); put("model", model.name)
                            } }
                        })
                    }
                }
            }
        }
        TextButton(modifier = Modifier.action(PanelAction.SERVICES), enabled = !busy && focused && !listening,
            onClick = { settings = true }) { Text(stringResource(R.string.service_open)) }
    }
    // Reverse layout: item zero's start is the bottom of the newest answer. A frame
    // tick, a prefetched row or a different revision at the same index isn't a read.
    val latest = turns?.firstOrNull()?.takeIf { cursor == null && it.answer != null && it.version != null }
    val atEnd by remember(list, latest?.rowId) { derivedStateOf {
        val layout = list.layoutInfo
        latest != null && !list.canScrollBackward && layout.viewportEndOffset > layout.viewportStartOffset &&
            layout.visibleItemsInfo.any { row -> row.index == 0 && row.key == latest.rowId && row.size > 0 &&
                row.offset >= layout.viewportStartOffset && row.offset < layout.viewportEndOffset }
    } }
    val epoch = history?.revision
    LaunchedEffect(window, focused, atEnd, latest?.rowId, epoch) {
        if (window == null || !focused || !atEnd || latest?.version == null || epoch == null) return@LaunchedEffect
        withFrameNanos { }
        if (!atEnd || !window.get()) return@LaunchedEffect
        try { phone.viewed(who, latest.version, epoch) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.panel_failed }
    }
    val reader = phone.page.reader
    DisposableEffect(reader, who, window, cursor) {
        // Returning to the directory, opening a file/review or paging away ends playback.
        onDispose { reader.stop() }
    }
    val reading = reader.current
    if (reading != null && turns.orEmpty().none { it.version == reading.version && it.answer != null }) {
        SideEffect { reader.stop() }
    }
    if (cursor != null) BackHandler { cursor = null }
    if (turns == null && error == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (turns?.isEmpty() == true) item { Text(stringResource(R.string.panel_no_chat)) }
        items(turns.orEmpty(), key = { it.rowId }) { turn ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                turn.forwardedBy?.let { origin ->
                    Text(stringResource(R.string.panel_forwarded), style = MaterialTheme.typography.labelLarge)
                    if (origin !in history?.revocable.orEmpty()) {
                        Text(stringResource(R.string.panel_revoked), style = MaterialTheme.typography.bodySmall)
                    } else if (revoking == turn.version) {
                        Text(stringResource(R.string.panel_revoke_detail))
                        TextButton(onClick = { revoking = null }) { Text(stringResource(R.string.panel_cancel)) }
                        Button(modifier = Modifier.action(PanelAction.CONFIRM_REVOKE), enabled = focused && !busy, onClick = {
                            if (window != null && phone.page.focused(window)) perform {
                                phone.revokeForwarder(who, origin)
                                revoking = null
                            }
                        }) { Text(stringResource(R.string.panel_revoke_forward)) }
                    } else TextButton(modifier = Modifier.action(PanelAction.REVOKE_FORWARD),
                        enabled = focused && !busy && !listening, onClick = { revoking = turn.version }) {
                        Text(stringResource(R.string.panel_revoke_forward))
                    }
                }
                Surface(Modifier.align(Alignment.End).widthIn(max = 520.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium) { Text(turn.question, Modifier.padding(12.dp)) }
                turn.answer?.let { answer ->
                    Text(answer, Modifier.padding(horizontal = 4.dp))
                    if (window != null && turn.version != null && answer.isNotBlank()) {
                        if (reading?.version == turn.version) {
                            TextButton(onClick = reader::stop) { Text(stringResource(R.string.panel_read_stop)) }
                        } else TextButton(modifier = Modifier.action(PanelAction.READ), enabled = focused && !listening, onClick = { reader.read(turn, window) }) {
                            Text(stringResource(R.string.panel_read))
                        }
                    }
                }
                if (turn.hasReply && turn.version != null) {
                    OutlinedButton(modifier = Modifier.action(PanelAction.OPEN_REPLY), enabled = focused && !busy && !listening,
                        onClick = { replyRun = turn.version }) { Text(stringResource(R.string.panel_reply_view)) }
                }
                if (turn.wroteFiles && turn.version != null) {
                    TextButton(modifier = Modifier.action(PanelAction.WRITTEN_FILES), enabled = focused && !busy && !listening,
                        onClick = { readingWork = turn.version }) { Text(stringResource(R.string.panel_work_results)) }
                }
            }
        }
        history?.next?.let { next -> item {
            TextButton(enabled = !busy && !inFlight && !listening, onClick = { cursor = next; error = 0 }) {
                Text(stringResource(R.string.panel_earlier))
            }
        } }
    }
    if (reader.unavailable) Problem(R.string.panel_read_unavailable)
    if (reading != null) ReadingControls(reading, reader::stop)
    if (error != 0) Problem(error)
    if (cursor != null) {
        TextButton(onClick = { cursor = null; error = 0 }) { Text(stringResource(R.string.panel_latest)) }
        return
    }
    if (visit != null) PageOffer(visit, who)
    if (chat != null && chat.problem != 0) Problem(chat.problem)
    if (phase == "Unconfirmed" && !uncertain) Problem(R.string.panel_uncertain)
    when {
        recovery != null && !uncertain -> TextButton(modifier = Modifier.action(PanelAction.RECOVERY),
            enabled = !busy && focused && !listening, onClick = { checking = true }) {
            Text(stringResource(if (recovery.kind == Recovery.Kind.CONTINUE) R.string.panel_continue_review else R.string.panel_check_receipt))
        }
        phase == "Changed" && decision == false -> Text(stringResource(R.string.panel_review_declined))
        phase == "Interrupted" -> Text(stringResource(if (work?.reconciled == true) R.string.panel_reconciled else R.string.panel_interrupted))
        work?.overBudget == true -> Problem(R.string.service_budget)
        phase in setOf("Failed", "Changed", "Rejected") -> Problem(R.string.panel_problem)
    }
    if (uncertain || phase == "Unconfirmed" || error == R.string.panel_failed || error == R.string.panel_status_changed) {
        TextButton(enabled = !busy && focused, onClick = {
            perform {
                val id = pendingSend
                if (id != null) {
                    try {
                        phone.lookup(who, id)
                        draft = ""
                    } catch (e: Rejected) {
                        if (e.code != "missing") throw e
                        error = R.string.panel_not_received
                    }
                    pendingSend = null
                }
                uncertain = false
            }
        }) { Text(stringResource(R.string.panel_check_history)) }
    }
    when {
        inFlight -> Row(verticalAlignment = Alignment.CenterVertically) {
            if (request != null) {
                Button(enabled = !busy && focused, modifier = Modifier.weight(1f).action(PanelAction.REVIEW), onClick = { reviewing = true }) {
                    Text(stringResource(R.string.panel_review_open))
                }
            } else Text(stringResource(when {
                phase == "AwaitingApproval" -> R.string.panel_confirm
                phase == "Stopping" -> R.string.panel_stopping
                decision != null -> R.string.panel_review_sent
                else -> R.string.panel_busy
            }), Modifier.weight(1f))
            TextButton(modifier = Modifier.action(PanelAction.STOP_WORK), enabled = phase != "Stopping" && !busy, onClick = { perform {
                phone.request("stop", who) { put("run", last) }
            } }) { Text(stringResource(R.string.panel_stop)) }
        }
        available.isEmpty() && turns != null -> Text(stringResource(services.firstNotNullOfOrNull { it.problem } ?: R.string.panel_unbound), Modifier.padding(vertical = 16.dp))
        chosen != null && turns != null && phase != "Unconfirmed" -> {
            val editable = !busy && !uncertain
            DictationControls(phone.page, editor, editable && focused)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(draft, { draft = it }, modifier = Modifier.weight(1f), enabled = editable && !listening,
                    maxLines = 5, placeholder = { Text(stringResource(R.string.panel_draft)) })
                Button(modifier = Modifier.action(PanelAction.SEND), enabled = draft.isNotBlank() && editable && !listening, onClick = {
                    if (phone.page.dictation.phase != null) return@Button
                    val text = draft
                    val id = UUID.randomUUID().toString()
                    perform {
                        pendingSend = id
                        val seenHistory = history?.revision ?: historyEpoch
                        val reply = try {
                            phone.request("send", who) {
                                put("request", id)
                                put("text", text)
                                put("selection", revision)
                                put("policy", policy)
                                put("history", seenHistory)
                            } as JSONObject
                        } catch (e: Rejected) {
                            if (e.code !in setOf("storage", "unconfirmed")) pendingSend = null
                            throw e
                        }
                        work = WorkStatus(reply.getJSONObject("Admitted").getLong("run"), "Accepted", null)
                        pendingSend = null
                        draft = ""
                    }
                }) { Text(stringResource(R.string.panel_send)) }
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}
