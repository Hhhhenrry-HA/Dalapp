package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WirePhase
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class EditJourneyTest : OriginalScreenJourney() {
    // Editing one USER bubble must preserve the other one, its independent
    // draft and any completed effects. Stopping the paid retry must never
    // restore the old question, reply, or tool transcript after reopening.
    @Test fun interjectionSurvivesAnEditAndStoppingTheNewAnswer() {
        val name = "气象员"
        val original = "记录北京的天气"
        val addition = "补上日期"
        val oldAnswer = "北京晴转多云"
        val revised = "改查天津的天气"
        val partial = "天津局部有雨"
        val draft = "这句还没打完"
        val stream = okio.Pipe(8192)
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(
                    ProviderProfile(
                        name = "天气",
                        baseUrl = "https://weather.invalid",
                        apiKey = "sample",
                        models = listOf(ProviderModel(modelId = "reports", supportsReasoning = false))
                    )
                )
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val project = h.command(Command.Project(h.recipient(id), "气象")).jsonObject.getValue("id")
            respond = { upload ->
                if (upload.body.contains(addition)) frame(buildJsonObject { put("content", oldAnswer) }, "stop")
                else tool(
                    "file_write",
                    buildJsonObject {
                        putJsonObject("destination") {
                            put("project", project)
                            put("path", "weather.txt")
                        }
                        put("text", "昨日记录")
                    }
                )
            }
            screen(resident) {
                button(name)
                type(original)
                icon(getString(R.string.composer_send))
                await { has(getString(R.string.resident_review)) }
                type(addition)
                icon(getString(R.string.input_steer))
                // The preview appears before the Rust outbox admits the input.
                // Open review only after the exact letter has been handed over.
                await { has(addition) && runBlocking { resident.mail.pending(id).any { it.letter.message.content == addition } } }
                assertEquals(1, calls.size)
                button(getString(R.string.resident_review))
                await { has("昨日记录") }
                button(getString(R.string.resident_grant_write))
                await { has(oldAnswer) && has(addition) }
                assertEquals(2, calls.size)
                assertTrue(calls.last().body.contains("call-file_write"))
                await { !h.command(Command.Inbox).jsonArray.single().jsonObject.flag("unread") }
                type(draft)
                button(original)
                icon(getString(R.string.message_edit))
                await {
                    val field = nodes().firstOrNull {
                        it.config.getOrNull(SemanticsProperties.EditableText)?.text == original
                    }
                    field?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(revised)) == true
                }
                button(getString(R.string.composer_send))
                await { has(getString(R.string.message_repeat_risk)) }
                assertEquals(2, calls.size)
                bodyStream = stream
                try {
                    await {
                        nodes().filter { SemanticsProperties.Disabled !in it.config && it.config.getOrNull(SemanticsProperties.Text)?.any { label ->
                            label.text == getString(R.string.composer_send)
                        } == true }.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }.lastOrNull()?.invoke() == true
                    }
                    await { calls.size == 3 && has(revised) }
                    val wire = calls.last().body
                    assertTrue(wire.contains(revised) && wire.contains(addition))
                    assertFalse(wire.contains(original) || wire.contains(oldAnswer) || wire.contains("call-file_write"))
                    val bytes = okio.Buffer().writeUtf8("""data: {"id":"new","choices":[{"index":0,"delta":{"content":"$partial"},"finish_reason":null}]}""" + "\n\n")
                    stream.sink.write(bytes, bytes.size)
                    await { has(partial) }
                    icon(getString(com.henry.dalapp.designsystem.R.string.status_stop_replying))
                    await { runBlocking { resident.chat.page(id).turns.first().phase == WirePhase.Stopping } }
                } finally {
                    stream.sink.close()
                }
                await { has(getString(R.string.resident_check_receipt)) }
            }
            id
        }
        bodyStream = null
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button(name)
                await { has(revised) && has(addition) && has(partial) }
                assertFalse(has(original) || has(oldAnswer))
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == draft })
                button(getString(R.string.resident_end_unconfirmed))
                button(getString(R.string.resident_end_keep_record))
                await {
                    !has(getString(R.string.resident_check_receipt)) &&
                        runBlocking { resident.chat.page(who).turns.first().phase == WirePhase.Stopped }
                }
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == draft })
            }
            runBlocking {
                assertTrue(resident.mail.pending(who).isEmpty())
                assertTrue(resident.chat.page(who, original).turns.isEmpty())
                assertTrue(resident.chat.page(who, oldAnswer).turns.isEmpty())
                val row = resident.chat.page(who, addition).turns.single()
                assertEquals(listOf(revised, addition, partial), row.lines.map { it.content })
            }
            assertEquals(3, calls.size)
        }
    }
}
