package com.henry.dalapp.mobile

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as Design
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.storage.PrivateTurn
import com.henry.dalapp.storage.WorkPage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal abstract class LibraryJourney : OriginalScreenJourney() {
    protected fun fill(index: Int, value: String) {
        await {
            nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                .elementAtOrNull(index)?.invoke(AnnotatedString(value)) == true
        }
    }

    protected fun ComponentActivity.library(name: String?) {
        if (name == null) {
            button(getString(R.string.home_me))
            button(getString(R.string.home_shared_memory))
        } else {
            button(getString(R.string.home_contacts))
            button(name)
            button(getString(R.string.home_private_memory))
        }
    }

    protected fun ComponentActivity.startTopic() {
        val prefix = getString(R.string.context_usage_percent).substringBefore('%')
        click { config -> config.getOrNull(SemanticsProperties.ContentDescription)?.any {
            it.startsWith(prefix) || it == getString(R.string.context_usage_unavailable)
        } == true }
        button(getString(R.string.context_topic))
        button(getString(R.string.context_topic_start))
    }
}

internal class TopicJourneyTest : LibraryJourney() {
    // A new topic must exclude old words from future requests without losing
    // them. Only the contact's confirmed deletion can erase the transcript.
    @Test fun topicBoundariesAndIndependentNotesSurviveReopen() {
        val name = "归档员"
        val first = "只在旧话题出现的蓝色纸鹤"
        val second = "改谈红色风筝"
        val note = "常用纸张"
        val answers = mapOf(first to "纸鹤已记录", second to "风筝已记录")
        respond = { upload ->
            val turn = Json.parseToJsonElement(upload.body).jsonObject.getValue("messages").jsonArray.last().jsonObject
            frame(buildJsonObject { put("content", answers.getValue(turn.string("content"))) }, "stop")
        }
        val owner = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "本机", baseUrl = "https://topic.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "topic", supportsReasoning = false, supportsTools = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                MemoryBinding(resident, id).save(MemoryDoc(null, "notes/paper.md", "", note))
                id
            }
            screen(resident) {
                button(name)
                for ((question, answer) in answers) {
                    type(question)
                    icon(getString(R.string.composer_send))
                    // The journal commits before the screen observes the new
                    // history stamp. Opening the old sheet would invalidate confirmation.
                    await { has(answer) && runBlocking { resident.chat.page(id).turns.firstOrNull()?.let {
                        it.phase == "Answered" && it.lines.first().content == question
                    } == true } }
                    startTopic()
                    await { runBlocking { resident.chat.page(id).turns.first().topicAfter } }
                }
            }
            assertTrue(calls.last().body.contains(second))
            assertFalse(calls.last().body.contains(first))
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val latest = resident.chat.page(owner, limit = 1)
                val earlier = resident.chat.page(owner, after = checkNotNull(latest.next), limit = 1)
                assertTrue(latest.turns.single().topicAfter && earlier.turns.single().topicAfter)
                assertEquals(first, earlier.turns.single().lines.first().content)
            }
            screen(resident) {
                button(getString(R.string.home_contacts))
                button(name)
                button(getString(R.string.context_clear))
                button(getString(R.string.context_clear_confirm))
                await { runBlocking { resident.chat.page(owner).turns.isEmpty() } }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                assertTrue(resident.chat.page(owner).turns.isEmpty())
                val book = MemoryBinding(resident, owner)
                assertEquals(note, book.read(book.page("", null).entries.single().key).body)
            }
        }
    }
}

internal class AutomaticMemoryJourneyTest : LibraryJourney() {
    // A paid but unfinished edit must neither publish half a note nor repeat
    // on restart. The owner can check the original and undo a shared creation.
    @Test fun retryFromChatThenCheckSourceAndUndoAcrossReopens() {
        val name = "资料员"
        val question = "各项目的报告都用简体中文"
        val answer = "已确认报告语言"
        val path = "reports/language.md"
        lateinit var turn: PrivateTurn
        fun note() = "报告：简体中文 [#${turn.seq}]"
        fun reply(text: String) = frame(buildJsonObject { put("content", text) }, "stop")
        respond = { upload ->
            val body = Json.parseToJsonElement(upload.body).jsonObject
            val line = body.getValue("messages").jsonArray.last().jsonObject
            val content = line.string("content")
            responseCode = 200
            when {
                content == question -> reply(answer)
                line["tool_call_id"]?.jsonPrimitive?.content == "call-memory_create" -> {
                    if (calls.size == 3) {
                        // Reject the step *after* a confirmed call. Even this
                        // definite failure cannot authorize repurchasing it.
                        responseCode = 400
                        """{"error":{"message":"rejected follow-up"}}"""
                    } else reply("整理完毕")
                }
                else -> {
                    check("#${turn.seq} " in content && question in content && answer in content)
                    tool("memory_create", buildJsonObject {
                        put("name", path)
                        put("body", note())
                        put("shared", true)
                    })
                }
            }
        }
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "笔记", baseUrl = "https://memory.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "writer", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val changes = AutomaticMemories(resident, id)
            screen(resident) {
                button(name)
                type(question)
                icon(getString(R.string.composer_send))
                await { has(answer) && runBlocking { resident.chat.page(id).turns.singleOrNull()?.phase == "Answered" } }
                turn = runBlocking { resident.chat.page(id).turns.single() }
                startTopic()
                await { runBlocking { changes.list().paused == listOf(turn.seq) } }
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val changes = AutomaticMemories(resident, who)
            assertTrue(runBlocking { MemoryBinding(resident, null).page("", null).entries.isEmpty() })
            screen(resident) {
                button(name)
                button(getString(R.string.memory_changes_paused, 1))
                button(getString(R.string.memory_retry))
                await { has(getString(R.string.memory_retry_body)) }
                assertEquals(3, calls.size)
                button(getString(R.string.memory_retry_confirm))
                await { runBlocking { changes.list().entries.singleOrNull()?.shared == true } }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val book = MemoryBinding(resident, null)
            runBlocking {
                val doc = book.read(book.page("", null).entries.single().key)
                assertEquals(note(), doc.body)
                val changes = AutomaticMemories(resident, who)
                val row = changes.list().entries.single()
                assertTrue(row.created && row.shared)
                assertEquals(question, changes.detail(row.id).source)
            }
            screen(resident) {
                button(name)
                val label = getString(R.string.memory_shared_change, getString(R.string.memory_created_path, path))
                fun inspect() {
                    click { it.getOrNull(SemanticsProperties.Text)?.any { text -> label in text.text } == true }
                    button(label)
                    await { has(note()) }
                }
                inspect()
                button(getString(R.string.memory_view_source, turn.seq))
                await { has(question) && has(getString(R.string.resident_bottom)) }
                button(getString(R.string.resident_bottom))
                inspect()
                button(getString(R.string.memory_change_undo))
                await { has(getString(R.string.memory_undo_shared)) }
                assertEquals(1, runBlocking { book.page("", null).entries.size })
                button(getString(R.string.memory_confirm_undo))
                await { runBlocking { book.page("", null).entries.isEmpty() } }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val changes = AutomaticMemories(resident, who).list()
                assertTrue(changes.entries.isEmpty() && changes.paused.isEmpty())
                assertTrue(MemoryBinding(resident, null).page("", null).entries.isEmpty())
                assertEquals(turn.seq, resident.chat.page(who).turns.single().seq)
            }
        }
        assertEquals(5, calls.size)
    }
}

internal class ScopedMemoryJourneyTest : LibraryJourney() {
    private fun ComponentActivity.compact(writer: String, group: Boolean) {
        val ring = if (group) R.string.group_context_highest_known else R.string.context_usage_percent
        val prefix = getString(ring).substringBefore('%')
        click { item -> item.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith(prefix) } == true }
        button(getString(R.string.context_compact))
        val action = getString(if (group) R.string.context_compact else R.string.context_confirm_action)
        val dialogLabel = if (group) writer else getString(R.string.context_confirm_title)
        await {
            val dialog = roots().map { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull { tree ->
                tree.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> dialogLabel in text.text } == true }
            }
            dialog?.filter { SemanticsProperties.Disabled !in it.config &&
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == action } == true }
                ?.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }?.singleOrNull()?.invoke() == true
        }
    }

    // A fold must not replace the worker's receipt or cross a public/private boundary.
    @Test fun workerAndPublishedGroupResultsStaySeparateAfterReopen() {
        val name = "校对员"
        val title = "核对报告"
        val group = "审阅讨论组"
        val privateAsk = "只在私聊出现的原始要求"
        val goal = "对照资料核对报告，注明依据"
        val workAnswer = "已核对原件：" + "蓝色封面对应三号文件。".repeat(14)
        val follow = "保留在工作页的最新要求"
        val publicAsk = "请在本群公开核对结果"
        val publicAnswer = "本组决定以三号为准"
        val last = "最近一次讨论暂不整理"
        val workNote = "底稿为三号"
        val groupNote = "会议选了三号"
        val evidence = "报告依据".repeat(6000)
        val reader = ProviderModel(modelId = "reader", contextLength = 65536, maxOutputTokens = 1024, supportsReasoning = false)
        val writer = reader.copy(id = "note", modelId = "note-model", displayName = "资料整理")
        val choice = CompressionPreference(autoCompactPercent = 0, compactionPresetId = writer.id)
        lateinit var prior: WorkPage
        fun reply(text: String) = frame(buildJsonObject { put("content", text) }, "stop")
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val (id, peer) = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "记录", baseUrl = "https://records.invalid", apiKey = "sample",
                    models = listOf(reader, writer)))
                models.choose(resident.chat.page(id).stamp,
                    models.directory(id).first.single().toPresets().single { it.model == reader.modelId })
                resident.settings(resident.settings(), choice)
                SkillBinding(resident, null).save(null, SkillDocument("report", "报告规范", "核对报告用", evidence, true))
                id to models.create("旁听者")
            }
            h.command("create_group") {
                put("title", group)
                put("moderated", false)
                putJsonArray("members") { add(h.target(id)); add(h.target(peer)) }
            }
            respond = { upload ->
                val body = Json.parseToJsonElement(upload.body).jsonObject
                val messages = body.getValue("messages").jsonArray
                val line = messages.last().jsonObject
                val text = line.string("content")
                val toolId = line["tool_call_id"]?.jsonPrimitive?.content
                when {
                    body.string("model") == writer.modelId -> {
                        check(privateAsk !in upload.body && follow !in upload.body && last !in upload.body)
                        val organizing = body["tools"]?.jsonArray?.any {
                            it.jsonObject.getValue("function").jsonObject.string("name") == "memory_create"
                        } == true
                        if (organizing) {
                            // Only the assistant's own assignment may make a
                            // note. It needs the original, not the short fold.
                            check(goal in upload.body && workAnswer in upload.body && evidence in upload.body)
                            check(workNote !in upload.body && publicAsk !in upload.body && publicAnswer !in upload.body)
                            if (toolId == "call-memory_create") reply("整理完毕")
                            else tool("memory_create", buildJsonObject {
                                put("name", "report.md")
                                put("body", "蓝色封面对应三号文件 [#${prior.turns.minOf { it.seq }}]")
                                put("shared", false)
                            })
                        } else if (goal in upload.body) {
                            check(workAnswer in upload.body && publicAsk !in upload.body)
                            reply(workNote)
                        } else {
                            check(publicAnswer in upload.body && workAnswer !in upload.body)
                            reply(groupNote)
                        }
                    }
                    text == privateAsk -> tool("spawn_agent", buildJsonObject {
                        put("title", title)
                        put("instruction", goal)
                    })
                    toolId == "call-spawn_agent" -> {
                        val ref = Json.parseToJsonElement(text).jsonObject
                        tool("wait_agent", buildJsonObject { put("id", ref.string("id")); put("run", ref.string("run")) })
                    }
                    toolId == "call-wait_agent" -> reply("已收到分身结果")
                    toolId == "call-skill_read" -> {
                        check(evidence in text)
                        reply(if (goal in upload.body) workAnswer else publicAnswer)
                    }
                    text == goal -> tool("skill_read", buildJsonObject { put("id", "report") })
                    text == follow -> reply("已保留要求")
                    line.string("role") == "user" && publicAsk in upload.body -> {
                        val address = Json.parseToJsonElement(text).jsonObject
                        val post = Json.parseToJsonElement(messages[messages.lastIndex - 1].jsonObject.string("content")).jsonObject
                        check(address.string("self") == id && address.number("respondTo") == post.number("id"))
                        check(post.flag("owner") && publicAsk in post.string("text"))
                        check(privateAsk !in upload.body && goal !in upload.body && workAnswer !in upload.body)
                        tool("skill_read", buildJsonObject { put("id", "report") })
                    }
                    else -> error("Unexpected request")
                }
            }
            screen(resident) {
                button(name)
                type(privateAsk)
                icon(getString(R.string.composer_send))
                await { has("已收到分身结果") }
                icon(getString(R.string.work_title))
                button(title)
                await { has("已核对原件") }
                type(follow)
                icon(getString(R.string.composer_send))
                await { has("已保留要求") }
                prior = runBlocking { resident.chat.work(id, resident.chat.works(id).single().id) }
                compact(writer.effectiveDisplayName(), false)
                await { runBlocking { resident.chat.work(id, prior.work.id).checkpoint?.string("text") == workNote } }
                val changes = AutomaticMemories(resident, id)
                await { runBlocking { changes.list().entries.singleOrNull()?.thread == prior.work.id } }
            }
            screen(resident) {
                button(group)
                type("@")
                button(name)
                type(publicAsk)
                icon(getString(R.string.composer_send))
                await { has(publicAnswer) }
                type(last)
                icon(getString(R.string.composer_send))
                await { has(last) }
                compact(writer.effectiveDisplayName(), true)
                button(getString(R.string.group_context_summary))
                await { has(groupNote) }
            }
            id
        }
        val before = calls.size
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val current = resident.chat.work(who, prior.work.id)
                assertEquals(prior.work.run, current.work.run)
                assertEquals(prior.turns, current.turns)
                assertEquals(workNote, current.checkpoint?.string("text"))
                assertNull(resident.chat.page(who).checkpoint)
                val changes = AutomaticMemories(resident, who)
                val row = changes.list().entries.single()
                assertFalse(row.shared)
                assertEquals(prior.work.id, row.thread)
                val detail = changes.detail(row.id)
                assertEquals(goal, detail.source)
                assertEquals(prior.turns.minOf { it.seq }, detail.location.seq)
                assertTrue(runCatching { resident.chat.compact(prior, "old", choice) }.isFailure)
            }
            screen(resident) {
                button(group)
                await { has(publicAsk) && has(publicAnswer) && has(last) }
            }
        }
        assertEquals(before, calls.size)
    }
}

internal class MemoryJourneyTest : LibraryJourney() {
    // The same path can belong to the owner and a friend. Confusing them
    // would leak a private fact or delete someone else's work after restart.
    @Test fun oneOwnerAndSeparateNotebooksSurviveReopen() {
        val nickname = "手机显示专用"
        val fact = "报告都用中文"
        val local = "尚未发布的草稿"
        val sharedBody = "本月项目纪要"
        val label = "项目安排"
        val privateLabel = "个人笔记"
        val name = "小楠"
        val path = "notes/preference.md"
        val id = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.home_profile))
                button(getString(Design.string.chat_profile_edit_nickname))
                type(nickname)
                button(getString(Design.string.chat_profile_save))
                await { has(nickname) && runBlocking { resident.appearance().nickname == nickname } }
                button(getString(R.string.profile_my_context))
                button(getString(Design.string.document_edit))
                type(fact)
                button(getString(Design.string.document_save))
                await { has(fact) && has(getString(Design.string.document_edit)) }
            }
            fun create(friend: String?, description: String, body: String) {
                screen(resident) {
                    library(friend)
                    icon(getString(R.string.memory_new))
                    fill(1, description)
                    fill(2, body)
                    button(getString(Design.string.document_save))
                    await { has(body) && has(getString(Design.string.document_edit)) }
                }
            }
            create(null, label, sharedBody)
            val friend = runBlocking {
                val friend = models.create(name)
                val profile = ProviderProfile(name = "资料", baseUrl = "https://library.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "organizer", supportsReasoning = false)))
                models.saveProfile(profile)
                models.choose(resident.chat.page(friend).stamp, models.directory(friend).first.single().toPresets().single())
                friend
            }
            create(name, privateLabel, local)
            friend
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button(name)
                type("请核对资料")
                icon(getString(R.string.composer_send))
                await { has("收到") }
                val wire = calls.single().body
                for (expected in listOf(fact, privateLabel, label)) assertTrue(expected, wire.contains(expected))
                for (hidden in listOf(nickname, local, sharedBody)) assertFalse(hidden, wire.contains(hidden))
            }
            screen(resident) {
                button(getString(R.string.home_me))
                await { has(nickname) }
                button(getString(R.string.home_profile))
                button(getString(R.string.profile_my_context))
                await { has(fact) && has(getString(Design.string.document_edit)) }
            }
            screen(resident) {
                library(name)
                type(local)
                button(path)
                await { has(local) && has(getString(Design.string.document_edit)) }
                assertFalse(has(sharedBody))
                button(getString(Design.string.document_edit))
                fill(1, "我的另一版")
                runBlocking {
                    val book = MemoryBinding(resident, id)
                    val row = book.page("", null).entries.single()
                    book.save(book.read(row.key).copy(body = "另一处保存的内容"))
                }
                button(getString(Design.string.document_save))
                await { has(getString(R.string.memory_edit_failed)) }
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "我的另一版" })
            }
            screen(resident) {
                library(null)
                type(sharedBody)
                button(path)
                await { has(sharedBody) && has(getString(Design.string.document_edit)) }
                assertFalse(has(local))
                onBackPressedDispatcher.onBackPressed()
                icon(getString(R.string.memory_delete_action, path))
                button(getString(R.string.memory_delete))
                await { has(getString(R.string.memory_no_results)) }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val privateBook = MemoryBinding(resident, id)
                assertTrue(MemoryBinding(resident, null).page("", null).entries.isEmpty())
                val doc = privateBook.read(privateBook.page("", null).entries.single().key)
                assertEquals("另一处保存的内容", doc.body)
            }
        }
    }
}
