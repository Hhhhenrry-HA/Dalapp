package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.PrivateModels
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*

internal const val READ_FAILED = "部分模型服务暂时无法读取，请重新打开模型设置。"
private const val SAVED_ONLY = "服务已保存，模型未切换。请核对后重新选择。"

internal data class ChatModel(val revision: Long, val record: String?, val effort: ReasoningLevel)

internal fun PhoneHome.selection(owner: String): ChatModel {
    val state = command("models") { put("target", target(owner)) }.jsonObject
    val selected = state.getValue("selected") as? JsonObject
        ?: return ChatModel(state.number("revision"), null, ReasoningLevel.AUTO)
    val model = selected.getValue("model").jsonObject
    val effort = if (model.flag("reasoning")) ReasoningLevel.valueOf(model.string("reasoning_effort").uppercase())
        else ReasoningLevel.OFF
    return ChatModel(state.number("revision"), model.getValue("record").jsonObject.string("id"), effort)
}

private data class ServiceRecord(val revision: Long, val profile: ProviderProfile?)

private fun PhoneHome.service(id: String): ServiceRecord {
    val item = command("service_definition") { put("service", id) }.jsonObject
    return ServiceRecord(item.number("revision"), (item["definition"] as? JsonObject)?.let(slots::restore))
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
    command("choose_preset") {
        put("target", target(owner))
        put("expected", expected)
        put("service", profile.id)
        put("service_revision", current.revision)
        put("model", preset.model)
    }
}

/** The directory supplies choices. Only a private conversation owns a choice. */
@Inject
@SingleIn(AppScope::class)
class AssistantModels(
    private val resident: AndroidResident,
    private val messages: UiMessages,
) : PrivateModels {
    override val changes: StateFlow<Long> get() = resident.changes

    override suspend fun create(name: String): String = resident.change {
        command("create") { put("name", name) }.jsonObject.string("assistant")
    }

    internal suspend fun directory(owner: String?) = resident.read {
        val profiles = command("provider_catalog").jsonObject.getValue("services").jsonArray.mapNotNull {
            try {
                slots.restore(it.jsonObject)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                messages.toast(READ_FAILED)
                null
            }
        }.sortedByDescending { it.updatedAt }
        profiles to owner?.let { selection(it) }
    }

    override suspend fun profiles() = directory(null).first

    override suspend fun project(chat: ConversationSummary) = resident.read {
        val selected = selection(chat.id)
        chat.copy(presetId = selected.record, reasoningLevel = selected.effort, modelRevision = selected.revision)
    }

    override suspend fun choose(expected: ConversationSummary, preset: ModelPreset) = resident.change {
        chooseRecord(expected.id, expected.modelRevision, preset, service(checkNotNull(preset.providerProfileId)))
    }

    override suspend fun think(expected: ConversationSummary, level: ReasoningLevel) = resident.change {
        command("choose_effort") {
            put("target", target(expected.id))
            put("expected", expected.modelRevision)
            put("effort", level.name.lowercase())
        }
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
                val stamp = checkNotNull(saved.profile).updatedAt
                chooseRecord(owner, revision, profile.toPreset(model).copy(updatedAt = stamp), saved)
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
}
