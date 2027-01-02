package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.ChatStamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.jsonArray

internal const val READ_FAILED = "部分模型服务暂时无法读取，请重新打开模型设置。"
private const val SAVED_ONLY = "服务已保存，模型未切换。请核对后重新选择。"

private val ApprovalMode.wire get() = when (this) {
    ApprovalMode.ASK -> WireApprovalMode.Ask
    ApprovalMode.AUTO -> WireApprovalMode.Automatic
}

internal val WireComposer.approvalMode get() = ApprovalMode.entries.single { it.wire == mode }
internal val WireComposer.record get() = selected?.model?.let { checkNotNull(it.record).id }
internal val WireComposer.effort get() = selected?.model?.let { model ->
    if (model.reasoning) checkNotNull(model.reasoning_effort).level else ReasoningLevel.OFF
} ?: ReasoningLevel.AUTO

internal fun PhoneHome.selection(owner: String) = WireComposer.read(command(Command.Models(recipient(owner))))

private data class ServiceRecord(val revision: Long, val profile: ProviderProfile?)

private fun PhoneHome.service(id: String): ServiceRecord {
    val item = WireServiceEntry.read(command(Command.ServiceDefinition(id)))
    return ServiceRecord(item.revision, item.definition?.let(slots::restore))
}

private fun PhoneHome.save(profile: ProviderProfile, current: ServiceRecord): Boolean {
    if (current.profile == profile) return false
    val last = current.profile?.updatedAt
    check(if (last == null) current.revision == 0L else last == profile.updatedAt)
    edit(profile, current.revision + 1, maxOf(System.currentTimeMillis(), (last ?: 0L) + 1))
    return true
}

private fun PhoneHome.chooseRecord(owner: String, expected: Long, preset: ModelPreset, current: ServiceRecord) {
    val profile = checkNotNull(current.profile)
    check(profile.toPresets().single { it.id == preset.id } == preset)
    command(Command.ChoosePreset(recipient(owner), expected, profile.id, current.revision, preset.model))
}

/** The directory supplies choices. Only a private conversation owns a choice. */
class AssistantModels(
    private val resident: AndroidResident,
    private val messages: UiMessages,
) {
    val changes: StateFlow<Long> get() = resident.changes

    suspend fun create(name: String): String = resident.change {
        WireTarget.read(command(Command.Create(name))).assistant
    }

    internal suspend fun directory(owner: String?) = resident.read {
        val profiles = WireServiceCatalog.read(command(Command.ProviderCatalog)).services.mapNotNull {
            try {
                slots.restore(it)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                messages.toast(READ_FAILED)
                null
            }
        }.sortedByDescending { it.updatedAt }
        profiles to owner?.let { selection(it) }
    }

    suspend fun choose(expected: ChatStamp, preset: ModelPreset) = resident.change {
        chooseRecord(expected.owner, expected.selection, preset, service(checkNotNull(preset.providerProfileId)))
    }

    suspend fun think(expected: ChatStamp, level: ReasoningLevel) = resident.change {
        command(Command.ChooseEffort(recipient(expected.owner), expected.selection,
            level.wire))
        Unit
    }

    suspend fun permissions(expected: ChatStamp, mode: ApprovalMode) = resident.change {
        command(Command.SetChannelMode(recipient(expected.owner), expected.policy, mode.wire))
        Unit
    }

    internal suspend fun saveProfile(profile: ProviderProfile) = resident.change {
        save(profile, service(profile.id))
        Unit
    }

    internal suspend fun saveAndChoose(profile: ProviderProfile, model: ProviderModel, owner: String, expected: Long) =
        resident.change {
            check(profile.models.single { it.id == model.id } == model)
            check(selection(owner).revision == expected)
            val current = service(profile.id)
            val changed = save(profile, current)
            try {
                // A save of the selected service advances its chats. No other UI
                // write can enter this transaction between validation and use.
                val saved = if (changed) service(profile.id) else current
                val revision = if (changed) selection(owner).revision else expected
                val definition = checkNotNull(saved.profile)
                val selected = definition.models.single { it.id == model.id }
                command(Command.ChoosePreset(recipient(owner), revision, definition.id, saved.revision, selected.modelId))
            } catch (failure: Exception) {
                if (changed) messages.toast(SAVED_ONLY)
                throw failure
            }
        }

    internal suspend fun deleteProfile(profile: ProviderProfile) = resident.change {
        val current = service(profile.id)
        check(current.profile == profile)
        retire(profile.id, current.revision)
    }

    internal suspend fun fetch(profile: ProviderProfile) = resident.read { discover(profile) }

    suspend fun suggest(ids: List<String>): List<ProviderModel> = resident.read {
        command(Command.SuggestModels(ids)).jsonArray.map {
            WireModelSuggestion.read(it).editorModel()
        }
    }
}
