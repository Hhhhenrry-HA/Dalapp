package com.henry.dalapp.feature.memory

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.canDraw
import com.henry.dalapp.agent.imageServiceHost
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.NOVEL_PORTRAIT_ANLAS
import com.henry.dalapp.agent.singlePortraitReferenceLimit
import com.henry.dalapp.agent.portraitSurcharge
import com.henry.dalapp.media.preparePortrait
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PortraitDraft(private val load: suspend (PortraitRef) -> ByteArray) {
    var files by mutableStateOf<Map<String, ByteArray>>(emptyMap())
        private set
    var busy by mutableStateOf(false)
    suspend fun read(ref: PortraitRef): ByteArray = (files[ref.id] ?: load(ref)).also { check(ref.matches(it)) }
    fun cache(ref: PortraitRef, bytes: ByteArray) { files = files + (ref.id to bytes) }
    fun retain(refs: List<PortraitRef>) { files = files.filterKeys { key -> refs.any { it.id == key } } }
}

internal data class PortraitTarget(val replace: PortraitRef? = null) {
    fun use(current: List<PortraitRef>, next: PortraitRef): List<PortraitRef>? {
        if (next == replace) return current
        if (current.any { it.id == next.id }) return null
        if (replace == null) return (current + next).takeIf { it.size <= FriendExpression.MAX_PORTRAITS }
        if (replace !in current) return null
        return current.map { if (it == replace) next else it }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortraitEditor(
    portraits: PortraitDraft,
    expression: FriendExpression,
    name: String,
    tools: FriendPersonaTools?,
    hosted: Boolean,
    remoteNotice: String,
    enabled: Boolean,
    onPortraits: (List<PortraitRef>) -> Unit,
    onImageSettings: () -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<PortraitTarget?>(null) }
    var album by remember { mutableStateOf<PortraitTarget?>(null) }
    var trial by remember { mutableStateOf<PortraitTarget?>(null) }
    var candidate by remember { mutableStateOf<Pair<PortraitTarget, ByteArray>?>(null) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val refs = expression.portraits

    fun import(target: PortraitTarget, read: () -> ByteArray) {
        if (portraits.busy) return
        portraits.busy = true
        feedback = null
        scope.launch {
            try { candidate = target to withContext(Dispatchers.IO) { read() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { feedback = R.string.friend_portrait_import_error }
            finally { portraits.busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val target = album
        album = null
        if (uri != null && target != null) import(target) { checkNotNull(resolver.openInputStream(uri)).use { preparePortrait(it) } }
    }

    Text(stringResource(R.string.friend_portraits), style = MaterialTheme.typography.titleLarge)
    FriendHint(stringResource(R.string.friend_portraits_hint, FriendExpression.MAX_PORTRAITS))
    if (hosted) FriendHint(remoteNotice)
    if (refs.isEmpty()) FriendHint(stringResource(R.string.friend_portraits_empty))
    refs.forEachIndexed { index, ref ->
        key(ref.id) {
            val title = stringResource(if (index == 0) R.string.friend_portrait_main else R.string.friend_portrait_number, index + 1)
            PortraitCard(title, ref, portraits) {
                if (index > 0) TextButton(enabled = enabled && !portraits.busy, onClick = { onPortraits(listOf(ref) + refs.filterNot { it == ref }) }) {
                    Text(stringResource(R.string.friend_portrait_promote))
                }
                TextButton(enabled = enabled && !portraits.busy, onClick = { source = PortraitTarget(ref) }) {
                    Text(stringResource(R.string.friend_portrait_replace))
                }
                TextButton(enabled = enabled && !portraits.busy, onClick = {
                    val next = refs.filterNot { it == ref }
                    portraits.retain(next)
                    onPortraits(next)
                }) { Text(stringResource(R.string.friend_portrait_remove), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
    if (portraits.busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        FriendHint(stringResource(R.string.friend_portrait_loading))
    }
    feedback?.let { FriendHint(stringResource(it), error = true) }
    if (refs.size < FriendExpression.MAX_PORTRAITS) FilledTonalButton(
        modifier = Modifier.fillMaxWidth(), enabled = enabled && !portraits.busy && album == null,
        onClick = { source = PortraitTarget() },
    ) { Text(stringResource(R.string.friend_portrait_add)) }

    source?.let { target ->
        AlertDialog(onDismissRequest = { source = null }, title = { Text(stringResource(if (target.replace == null) R.string.friend_portrait_add else R.string.friend_portrait_replace)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                    FilledTonalButton(onClick = {
                        source = null; album = target
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.friend_portrait_album)) }
                    val avatar = tools?.avatar
                    FilledTonalButton(enabled = avatar != null, onClick = {
                        source = null
                        import(target) { checkNotNull(avatar).inputStream().use { preparePortrait(it) } }
                    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.friend_portrait_avatar)) }
                    if (avatar == null) FriendHint(stringResource(R.string.friend_portrait_no_avatar))
                    if (tools != null) FilledTonalButton(onClick = { source = null; trial = target }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.friend_trial))
                    }
                }
            }, confirmButton = { TextButton(onClick = { source = null }) { Text(stringResource(R.string.memory_cancel)) } })
    }
    if (tools != null) trial?.let { target ->
        PortraitTrialDialog(name, expression, portraits, tools, hosted, onDismiss = { trial = null },
            onImageSettings = { trial = null; onImageSettings() }, onCandidate = { trial = null; candidate = target to it })
    }
    candidate?.let { (target, bytes) ->
        val ref = remember(bytes) { PortraitRef.from(bytes) }
        val next = target.use(refs, ref)
        AlertDialog(onDismissRequest = { candidate = null }, title = { Text(stringResource(R.string.friend_portrait_candidate)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    PortraitImage(bytes, stringResource(R.string.friend_portrait_candidate))
                    if (next == null) FriendHint(stringResource(R.string.friend_portrait_duplicate), error = true)
                    else if (hosted) FriendHint(remoteNotice)
                }
            }, confirmButton = { TextButton(enabled = next != null, onClick = {
                if (next != null && next != refs) {
                    portraits.cache(ref, bytes)
                    portraits.retain(next)
                    onPortraits(next)
                }
                candidate = null
            }) { Text(stringResource(R.string.friend_portrait_use)) } },
            dismissButton = { TextButton(onClick = { candidate = null }) { Text(stringResource(R.string.memory_cancel)) } })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PortraitCard(title: String, ref: PortraitRef, portraits: PortraitDraft, actions: @Composable FlowRowScope.() -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val result by produceState<Result<ByteArray>?>(null, ref, attempt) {
        value = null
        value = try { Result.success(withContext(Dispatchers.IO) { portraits.read(ref) }) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(DalappSpacing.Medium), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            val loaded = result
            when {
                loaded == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                loaded.isFailure -> {
                    FriendHint(stringResource(R.string.friend_portrait_read_error), error = true)
                    TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.memory_retry)) }
                }
                else -> PortraitImage(loaded.getOrThrow(), title)
            }
            FlowRow(content = actions)
        }
    }
}

@Composable
private fun PortraitImage(bytes: ByteArray, label: String) {
    val image by produceState<ImageBitmap?>(null, bytes) {
        value = withContext(Dispatchers.IO) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
    }
    image?.let { bitmap ->
        val shape = MaterialTheme.shapes.medium
        val modifier = Modifier.fillMaxWidth().heightIn(max = 224.dp).aspectRatio(1.4f).clip(shape)
        Image(bitmap, label, modifier = modifier,
            contentScale = ContentScale.Fit)
    }
}

@Composable
private fun PortraitTrialDialog(
    name: String, expression: FriendExpression, portraits: PortraitDraft, tools: FriendPersonaTools, hosted: Boolean,
    onDismiss: () -> Unit, onImageSettings: () -> Unit, onCandidate: (ByteArray) -> Unit,
) {
    var scene by remember { mutableStateOf("") }
    var textOnly by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    var results by remember { mutableStateOf(emptyList<ByteArray>()) }
    val scope = rememberCoroutineScope()
    val config = tools.imageConfig?.takeIf(::canDraw)
    val count = minOf(config?.singlePortraitReferenceLimit ?: 0, expression.portraits.size)
    val included = if (textOnly) 0 else count
    val running = job != null
    val blocked = expression.portraits.isNotEmpty() && !textOnly && count == 0
    val startAllowed = config != null && !blocked && scene.isNotBlank() && FriendExpression.validAppearance(scene) && !running
    AlertDialog(onDismissRequest = { if (!running) onDismiss() }, title = {
        Text(stringResource(if (results.isEmpty()) R.string.friend_trial else R.string.friend_trial_result))
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
            if (results.isNotEmpty()) results.forEach { result ->
                PortraitImage(result, stringResource(R.string.friend_trial_result))
                FilledTonalButton(onClick = { onCandidate(result) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.friend_portrait_use)) }
            } else if (config == null) {
                FriendHint(stringResource(if (tools.imageReadFailed) R.string.friend_trial_config_failed else R.string.friend_trial_no_config))
                TextButton(onClick = onImageSettings) { Text(stringResource(R.string.friend_trial_settings)) }
            } else {
                FriendHint(stringResource(R.string.friend_trial_body, config.provider.labelZh, config.imageServiceHost))
                if (expression.portraits.isNotEmpty()) {
                    if (count == 0) {
                        FriendHint(stringResource(R.string.friend_trial_unsupported))
                        if (!running) TextButton(onClick = onImageSettings) { Text(stringResource(R.string.friend_trial_settings)) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                        Checkbox(textOnly, { textOnly = it }, enabled = !running)
                        Text(stringResource(R.string.friend_trial_text_only), Modifier.weight(1f).padding(top = DalappSpacing.Medium))
                    }
                }
                if (included > 0) {
                    FriendHint(stringResource(R.string.friend_trial_send_refs, included))
                    if (hosted) FriendHint(stringResource(R.string.friend_trial_remote))
                    if (config.portraitSurcharge) FriendHint(stringResource(R.string.friend_trial_surcharge, NOVEL_PORTRAIT_ANLAS))
                }
                OutlinedTextField(scene, { scene = it }, Modifier.fillMaxWidth(), readOnly = running, maxLines = 4,
                    label = { Text(stringResource(R.string.friend_trial_scene)) }, placeholder = { Text(stringResource(R.string.friend_trial_scene_hint)) },
                    isError = !FriendExpression.validAppearance(scene))
            }
            if (running) { LinearProgressIndicator(Modifier.fillMaxWidth()); FriendHint(stringResource(R.string.friend_trial_running)) }
            feedback?.let { FriendHint(stringResource(it), error = true) }
        }
    }, confirmButton = {
        if (running) TextButton(onClick = {
            job?.cancel(); feedback = R.string.friend_trial_stopped
        }) { Text(stringResource(R.string.friend_trial_stop)) }
        else if (config != null && results.isEmpty()) TextButton(enabled = startAllowed, onClick = {
            if (job != null) return@TextButton
            feedback = null
            val prompt = scene.trim()
            val selected = expression.portraits.take(included)
            job = scope.launch {
                try {
                    val references = try {
                        withContext(Dispatchers.IO) { selected.map { it.attachment(portraits.read(it)) } }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        feedback = R.string.friend_trial_reference_failed
                        return@launch
                    }
                    results = tools.draw(config, prompt, name, expression.appearance, references)
                    if (results.isEmpty()) feedback = R.string.friend_trial_failed
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { feedback = R.string.friend_trial_failed }
                finally { job = null }
            }
        }) { Text(stringResource(R.string.friend_trial_start)) }
    }, dismissButton = { if (!running) TextButton(onClick = onDismiss) { Text(stringResource(R.string.memory_cancel)) } })
}
