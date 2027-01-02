package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import kotlinx.serialization.json.*

internal val WirePlanCard.stamp get() = WirePlanStamp(id, revision)

/** The provider label is stored in the phone's sealed slot, not in the plan. */
internal class TaskOptions(val choices: WireTaskChoices, val labels: Map<String, String> = emptyMap())

internal class TaskBinding(val resident: AndroidResident) {
    suspend fun options() = resident.read {
        val body = WireTaskChoices.read(command(Command.TaskOptions))
        val providers = body.services.associate { service ->
            val item = WireServiceEntry.read(command(Command.ServiceDefinition(service.id)))
            service.id to slots.restore(checkNotNull(item.definition)).name
        }
        TaskOptions(body, providers)
    }

    suspend fun save(edit: WirePlanEdit) = resident.change {
        command(Command.SavePlan(edit))
        Unit
    }

    suspend fun calendars(after: Long? = null) = resident.read {
        command(Command.Calendars(after, PAGE)).jsonArray.map(WirePlanCard::read)
    }

    suspend fun entries(active: Boolean, before: WireBeforeTask? = null) = resident.read {
        WireTaskRows.read(command(Command.TaskEntries(active, before, PAGE)))
    }

    suspend fun chats() = resident.read {
        command(Command.Inbox).jsonArray.map(WireEntry::read).filter { it.active }
    }

    suspend fun entry(link: WireTaskLink) = resident.read {
        WireTaskRow.read(command(Command.TaskEntry(link)))
    }

    suspend fun transcript(run: Long) = resident.read {
        WireTranscript.read(command(Command.TaskTranscript(run))).turn()
    }

    suspend fun detail(run: Long) = resident.read {
        WireTaskLog.read(command(Command.Task(run)))
    }

    suspend fun stop(ref: TurnRef) = resident.change {
        command(Command.Stop(recipient(ref.owner), ref.run))
    }

    suspend fun resume(cursor: WireTaskCursor) = resident.change {
        command(Command.ResumeTask(cursor))
    }

    suspend fun change(row: WirePlanCard, action: WireClockChange, focused: (() -> Boolean)? = null) = resident.change {
        if (focused != null) check(focused())
        command(Command.ChangeCalendar(row.stamp, action)).takeUnless { it === JsonNull }?.let(WireTaskLink::read)
    }

    companion object {
        const val PAGE = 32
    }
}
