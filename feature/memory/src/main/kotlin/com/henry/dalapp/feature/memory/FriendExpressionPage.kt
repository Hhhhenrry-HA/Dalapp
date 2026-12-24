package com.henry.dalapp.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.MediaPermission
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.launch
import java.io.File

/** App supplies service screens and execution; memory owns only the fixed friend's editable draft. */
class FriendPersonaTools(
    val phoneSpeech: TtsConfig,
    val fishFavorites: Map<String, String>,
    val imageConfig: ImageGenConfig?,
    val imageReadFailed: Boolean,
    val avatar: File?,
    val serverName: String? = null,
    val draw: suspend (ImageGenConfig, String, String, String, List<MessageAttachment>) -> List<ByteArray>,
    val fishPicker: @Composable (String, String, () -> Unit, (String) -> Unit) -> Unit,
    val openAiPicker: @Composable (String, String, () -> Unit, (String) -> Unit) -> Unit,
    val speechSettings: @Composable (() -> Unit) -> Unit,
    val imageSettings: @Composable (() -> Unit) -> Unit,
)

internal enum class ExpressionSection(val title: Int) {
    GENDER(DesignR.string.persona_gender), VOICE(R.string.friend_voice), APPEARANCE(DesignR.string.persona_appearance), MEDIA(R.string.friend_media);

    fun apply(draft: FriendExpression, to: FriendExpression): FriendExpression = when (this) {
        GENDER -> to.copy(gender = draft.gender)
        VOICE -> to.copy(voice = draft.voice)
        APPEARANCE -> to.copy(appearance = draft.appearance, portraits = draft.portraits)
        MEDIA -> to.copy(images = draft.images, speech = draft.speech)
    }
}

private enum class ExpressionChild { FISH, OPENAI, SPEECH_SETTINGS, IMAGE_SETTINGS }

@Composable
internal fun voiceSummary(voice: VoiceBinding?, favorites: Map<String, String>): String = if (voice == null) {
    stringResource(R.string.friend_voice_default)
} else {
    val fish = voice.provider == TtsProvider.FISH_AUDIO
    stringResource(R.string.friend_voice_bound,
        stringResource(if (fish) R.string.friend_voice_fish else R.string.friend_voice_openai),
        (if (fish) favorites[voice.voiceId] else null) ?: voice.voiceId)
}

@Composable
internal fun permissionLabel(permission: MediaPermission): String = stringResource(when (permission) {
    MediaPermission.FOLLOW -> R.string.friend_media_follow
    MediaPermission.ALLOW -> R.string.friend_media_allow
    MediaPermission.ASK -> R.string.friend_media_ask
    MediaPermission.DENY -> R.string.friend_media_deny
})

@Composable
internal fun FriendHint(text: String, error: Boolean = false) {
    Text(text, style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun <T> FriendChoices(items: List<T>, active: T, enabled: Boolean, label: @Composable (T) -> String, select: (T) -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.selectableGroup()) {
            items.forEach { item ->
                Row(Modifier.fillMaxWidth().selectable(item == active, enabled = enabled, role = Role.RadioButton,
                    onClick = { select(item) }).padding(DalappSpacing.Medium), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    RadioButton(selected = item == active, onClick = null, enabled = enabled)
                    Text(label(item), Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun FriendExpressionPage(
    section: ExpressionSection,
    original: AssistantPersona,
    editor: ProfileEditor<AssistantPersona>,
    hosted: Boolean,
    tools: FriendPersonaTools?,
    portraits: PortraitDraft,
    onBack: () -> Unit,
) {
    var base by remember { mutableStateOf(original) }
    var draft by remember { mutableStateOf(original.expression) }
    var child by rememberSaveable { mutableStateOf<ExpressionChild?>(null) }
    var discard by remember { mutableStateOf(false) }
    var upload by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf<AssistantPersona?>(null) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val dirty = draft != base.expression
    val leave = { if (!saving && !portraits.busy) { if (dirty) discard = true else onBack() } }
    val closeChild = { child = null }
    val remoteNotice = tools?.serverName?.takeIf(String::isNotBlank)?.let { stringResource(R.string.friend_portrait_remote, it) }
        ?: stringResource(R.string.friend_portrait_remote_generic)

    fun save() {
        if (saving || !dirty || !draft.valid() || portraits.busy) return
        saving = true
        failed = false
        scope.launch {
            try {
                val pending = portraits.files.filterKeys { id -> draft.portraits.any { it.id == id } && base.expression.portraits.none { it.id == id } }
                if (editor.commit(base, base.copy(expression = draft), pending)) onBack() else failed = true
            } finally { saving = false }
        }
    }

    fun askSave() {
        if (hosted && draft.portraits.any { it.id in portraits.files && it !in base.expression.portraits }) upload = true else save()
    }

    if (tools != null) when (child) {
        ExpressionChild.FISH -> {
            tools.fishPicker(base.name, draft.voice?.takeIf { it.provider == TtsProvider.FISH_AUDIO }?.voiceId.orEmpty(), closeChild) { id ->
                draft = draft.copy(voice = VoiceBinding(TtsProvider.FISH_AUDIO, id)); closeChild()
            }
            return
        }
        ExpressionChild.OPENAI -> {
            tools.openAiPicker(base.name, draft.voice?.takeIf { it.provider == TtsProvider.OPENAI }?.voiceId.orEmpty(), closeChild) { id ->
                draft = draft.copy(voice = VoiceBinding(TtsProvider.OPENAI, id)); closeChild()
            }
            return
        }
        ExpressionChild.SPEECH_SETTINGS -> { tools.speechSettings(closeChild); return }
        ExpressionChild.IMAGE_SETTINGS -> { tools.imageSettings(closeChild); return }
        null -> Unit
    }

    BackHandler(onBack = leave)
    SubPageScaffold(title = stringResource(section.title), onBack = leave, actions = {
        TextButton(enabled = dirty && draft.valid() && !saving && !portraits.busy, onClick = ::askSave) {
            Text(stringResource(if (saving) R.string.profile_saving else R.string.memory_save))
        }
    }) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding().verticalScroll(scroll)
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            if (failed) {
                FriendHint(stringResource(R.string.friend_save_failed), error = true)
                TextButton(enabled = !saving, onClick = {
                    saving = true
                    scope.launch {
                        try {
                            val latest = editor.refresh()
                            if (latest != null) {
                                if (section.apply(draft, latest.expression) == latest.expression) onBack()
                                else if (section.apply(base.expression, latest.expression) == latest.expression) {
                                    draft = section.apply(draft, latest.expression)
                                    base = latest
                                    failed = false
                                } else conflict = latest
                            }
                        } finally { saving = false }
                    }
                }) { Text(stringResource(R.string.friend_reload)) }
            }
            when (section) {
                ExpressionSection.GENDER -> key(base) { GenderEditor(draft.gender, !saving) { draft = draft.copy(gender = it) } }
                ExpressionSection.VOICE -> {
                    FriendHint(stringResource(R.string.friend_voice_hint))
                    if (hosted) FriendHint(stringResource(R.string.friend_voice_phone_only))
                    Text(voiceSummary(draft.voice, tools?.fishFavorites.orEmpty()), style = MaterialTheme.typography.titleLarge)
                    val binding = draft.voice
                    val config = tools?.phoneSpeech
                    if (binding == null && config?.hasCloudConnection == true && !config.canGenerateVoice) {
                        FriendHint(stringResource(R.string.friend_voice_missing_default))
                    } else if (binding != null && config != null && binding.resolve(config) == null) {
                        FriendHint(stringResource(if (binding.provider == config.provider) R.string.friend_voice_unavailable
                            else R.string.friend_voice_mismatch))
                    }
                    FilledTonalButton(onClick = { child = ExpressionChild.FISH }, enabled = !saving && tools != null,
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.friend_voice_fish)) }
                    FilledTonalButton(onClick = { child = ExpressionChild.OPENAI }, enabled = !saving && tools != null,
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.friend_voice_openai)) }
                    if (binding != null) TextButton(onClick = { draft = draft.copy(voice = null) }, enabled = !saving) {
                        Text(stringResource(R.string.friend_voice_default))
                    }
                    if (tools != null) TextButton(onClick = { child = ExpressionChild.SPEECH_SETTINGS }, enabled = !saving) {
                        Text(stringResource(R.string.friend_voice_settings))
                    }
                }
                ExpressionSection.APPEARANCE -> {
                    FriendHint(stringResource(R.string.friend_appearance_hint))
                    OutlinedTextField(draft.appearance, { draft = draft.copy(appearance = it) }, Modifier.fillMaxWidth(),
                        readOnly = saving || portraits.busy, minLines = 3, maxLines = 8,
                        label = { Text(stringResource(R.string.friend_appearance_label)) },
                        isError = !FriendExpression.validAppearance(draft.appearance),
                        supportingText = { Text(stringResource(R.string.friend_description_count, draft.appearance.length, FriendExpression.MAX_APPEARANCE)) })
                    PortraitEditor(portraits, draft, base.name, tools, hosted, remoteNotice, enabled = !saving,
                        onPortraits = { draft = draft.copy(portraits = it) }, onImageSettings = { child = ExpressionChild.IMAGE_SETTINGS })
                }
                ExpressionSection.MEDIA -> {
                    FriendHint(stringResource(R.string.friend_media_hint))
                    Text(stringResource(R.string.friend_media_image), style = MaterialTheme.typography.titleMedium)
                    FriendChoices(MediaPermission.entries, draft.images, !saving, { permissionLabel(it) }) { draft = draft.copy(images = it) }
                    Text(stringResource(R.string.friend_media_speech), style = MaterialTheme.typography.titleMedium)
                    FriendChoices(MediaPermission.entries, draft.speech, !saving, { permissionLabel(it) }) { draft = draft.copy(speech = it) }
                }
            }
        }
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false },
        title = { Text(stringResource(DesignR.string.document_discard_title)) },
        text = { Text(stringResource(DesignR.string.document_discard_body)) },
        confirmButton = { TextButton(onClick = { discard = false; askSave() }, enabled = draft.valid()) { Text(stringResource(R.string.memory_save)) } },
        dismissButton = { Column {
            TextButton(onClick = { discard = false }) { Text(stringResource(DesignR.string.document_keep)) }
            TextButton(onClick = onBack) { Text(stringResource(DesignR.string.document_discard), color = MaterialTheme.colorScheme.error) }
        } })
    if (upload) AlertDialog(onDismissRequest = { upload = false },
        title = { Text(stringResource(R.string.friend_portrait_remote_confirm)) }, text = { Text(remoteNotice) },
        confirmButton = { TextButton(onClick = { upload = false; save() }) { Text(stringResource(R.string.memory_save)) } },
        dismissButton = { TextButton(onClick = { upload = false }) { Text(stringResource(R.string.memory_cancel)) } })
    conflict?.let { latest ->
        AlertDialog(onDismissRequest = { conflict = null },
            text = { Text(stringResource(R.string.friend_conflict)) },
            confirmButton = { TextButton(onClick = {
                draft = latest.expression; base = latest; conflict = null; failed = false; portraits.retain(latest.expression.portraits)
            }) { Text(stringResource(R.string.friend_conflict_confirm)) } },
            dismissButton = { TextButton(onClick = { conflict = null }) { Text(stringResource(DesignR.string.document_keep)) } })
    }
}

private enum class GenderChoice(val label: Int) {
    UNSET(R.string.profile_not_set), MALE(R.string.friend_gender_male), FEMALE(R.string.friend_gender_female), CUSTOM(R.string.friend_gender_custom),
}

@Composable
private fun GenderEditor(gender: String, enabled: Boolean, edit: (String) -> Unit) {
    val male = stringResource(R.string.friend_gender_male)
    val female = stringResource(R.string.friend_gender_female)
    var choice by rememberSaveable { mutableStateOf(when (gender) {
        "" -> GenderChoice.UNSET
        male -> GenderChoice.MALE
        female -> GenderChoice.FEMALE
        else -> GenderChoice.CUSTOM
    }) }
    var custom by rememberSaveable { mutableStateOf(gender.takeIf { choice == GenderChoice.CUSTOM }.orEmpty()) }
    FriendHint(stringResource(R.string.friend_gender_hint))
    FriendChoices(GenderChoice.entries, choice, enabled, { stringResource(it.label) }) {
        choice = it
        edit(when (it) { GenderChoice.UNSET -> ""; GenderChoice.MALE -> male; GenderChoice.FEMALE -> female; GenderChoice.CUSTOM -> custom.trim() })
    }
    if (choice == GenderChoice.CUSTOM) OutlinedTextField(custom, { custom = it; edit(it.trim()) }, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.friend_gender_custom)) }, readOnly = !enabled, singleLine = true,
        isError = !FriendExpression.validGender(custom.trim()),
        supportingText = { Text(stringResource(R.string.friend_description_count, custom.length, FriendExpression.MAX_GENDER)) })
}
