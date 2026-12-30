package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class GroupJourneyTest : OriginalScreenJourney() {
    // Losing the mention boundary leaks a private conversation or charges
    // someone else's model. Reopening must never re-send a committed post.
    @Test fun originalGroupKeepsThePublicTranscriptAndOnlyInvokesThoseNamed() {
        val title = "资料组"
        val notice = "只校对本群的资料"
        val silent = "请稍候，材料尚未齐备"
        val ask = "各自汇报校对结果"
        val draft = "保留未发送的资料"
        val peers = listOf("小叶", "小夏")
        val selected = listOf("proof-one", "proof-two").map { ProviderModel(modelId = it, supportsReasoning = false) }
        respond = { upload ->
            val body = Json.parseToJsonElement(upload.body).jsonObject
            frame(buildJsonObject { put("content", "核对完成 " + body.string("model")) }, "stop")
        }
        val room = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val ids = runBlocking {
                models.saveProfile(ProviderProfile(name = "校对", baseUrl = "https://group.invalid", apiKey = "sample", models = selected))
                peers.mapIndexed { index, name ->
                    val id = models.create(name)
                    val preset = models.directory(id).first.single().toPresets().single { it.model == selected[index].modelId }
                    models.choose(resident.chat.page(id).stamp, preset)
                    id
                }
            }
            screen(resident) {
                icon(getString(R.string.drawer_new))
                button(getString(R.string.home_create_group))
                type(title)
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(1)?.invoke(AnnotatedString(notice)) == true
                }
                peers.forEach { button(it) }
                button(getString(R.string.group_create_action))
                await { has(notice) && nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null } == 1 }
                type(silent)
                icon(getString(R.string.composer_send))
                await { has(silent) && nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "" } }
                assertTrue(calls.isEmpty())
                type("@")
                button(getString(R.string.group_everyone))
                type(ask)
                icon(getString(R.string.composer_send))
                await { selected.all { has("核对完成 " + it.modelId) } }
            }
            for (id in ids) assertNull(runBlocking { resident.chat.page(id).latest })
            assertEquals(selected.map { it.modelId }.sorted(), calls.map { Json.parseToJsonElement(it.body).jsonObject.string("model") }.sorted())
            assertTrue(calls.all { it.body.contains(silent) && it.body.contains(ask) && it.body.contains(notice) })
            h.command("groups") {
                put("after", 0)
                put("limit", 10)
            }.jsonArray.single().jsonObject.number("id")
        }
        home(false).use { h ->
            assertEquals(JsonNull, h.command("draft") { put("address", "group:$room") })
            val resident = AndroidResident { h }
            // Searching a public post must not queue it again or start a
            // private conversation, even after the process reopened.
            screen(resident) {
                icon(getString(R.string.inbox_search_title))
                type("尚未齐备")
                button(silent)
                await { has(notice) && has(silent) && has(getString(R.string.group_latest)) }
                assertEquals(peers.size, calls.size)
            }
            screen(resident) {
                button(title)
                await { selected.all { has("核对完成 " + it.modelId) } && has(ask) }
                type(draft)
                icon(getString(R.string.group_details))
                button(getString(R.string.group_details))
                button(getString(R.string.group_clear))
                await { has(getString(R.string.group_clear_body, title)) }
                await {
                    nodes().filter { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == getString(R.string.group_clear) } == true }
                        .mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }.lastOrNull()?.invoke() == true
                }
                await {
                    h.command("posts") {
                        put("room", room)
                        put("limit", 10)
                    }.jsonArray.all { it.jsonObject.flag("profile") }
                }
            }
        }
        home(false).use { h ->
            val group = h.command("group") { put("room", room) }.jsonObject
            assertEquals(notice, group.string("announcement"))
            assertEquals(draft, h.command("draft") { put("address", "group:$room") }.jsonObject.string("text"))
            assertEquals(peers.size, group.getValue("members").jsonArray.size)
            assertTrue(
                h.command("posts") {
                    put("room", room)
                    put("limit", 10)
                }.jsonArray.all { it.jsonObject.flag("profile") }
            )
        }
        assertEquals(peers.size, calls.size)
    }
}

internal class GroupDeliveryJourneyTest : OriginalScreenJourney() {
    // A long room must compact only the named member's earlier public posts.
    // A failed final response must not publish an unsent draft or pay twice.
    @Test fun automaticSummaryAndReviewOfInterruptedDelivery() {
        val title = "图案讨论"
        val name = "设计师"
        val prompt = "请画今天的图案"
        val summary = "旧图案以蓝色为主"
        val draft = "未经确认的说明"
        val writer = ProviderModel(modelId = "group-summary", supportsReasoning = false, supportsTools = false,
            contextLength = 65536, maxOutputTokens = 1024)
        val artist = ProviderModel(modelId = "artist", supportsReasoning = false, contextLength = 8192, maxOutputTokens = 1024)
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val endpoint = "https://art.invalid/v1/images/generations"
        val (group, project, service) = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "群聊", baseUrl = "https://team.invalid", apiKey = "sample", models = listOf(artist, writer)))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single { it.model == artist.modelId })
                resident.settings(resident.settings(), CompressionPreference(autoCompactPercent = 70, compactionPresetId = writer.id))
                id
            }
            val other = runBlocking { models.create("旁听成员") }
            val room = h.command("create_group") {
                put("title", title)
                put("moderated", false)
                putJsonArray("members") { add(h.target(id)); add(h.target(other)) }
            }.jsonObject
            h.command("post") {
                put("room", room.number("id"))
                put("revision", room.number("revision"))
                put("request", "prior")
                put("body", "蓝色条纹".repeat(2000))
                putJsonArray("mentions") {}
            }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_drawing))
                button(getString(R.string.ext_images))
                type("制作图案")
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(1)?.invoke(AnnotatedString("https://art.invalid/v1")) == true
                }
                button(name)
                button(getString(R.string.ext_save))
                await { has(getString(R.string.ext_authorized, 1)) }
            }
            val saved = h.tools("list").jsonArray.single().jsonObject
            assertEquals(id, saved.getValue("grant").jsonArray.single().jsonPrimitive.content)
            Triple(room, runBlocking { resident.workspaceProjects(id).single().id }, saved.getValue("item").jsonObject.string("id"))
        }
        respond = { upload ->
            val body = Json.parseToJsonElement(upload.body).jsonObject
            when {
                upload.url == endpoint -> """{"data":[{"b64_json":"$png"},{"b64_json":"bad!"},{"b64_json":"$png"}]}"""
                body.string("model") == writer.modelId -> frame(buildJsonObject { put("content", summary) }, "stop")
                else -> {
                    val last = body.getValue("messages").jsonArray.last().jsonObject
                    when (last["tool_call_id"]?.jsonPrimitive?.content) {
                        null -> tool("generate_image", buildJsonObject {
                            put("service", service)
                            putJsonObject("destination") { put("project", project); put("path", "sketch.png") }
                            putJsonObject("spec") { put("prompt", "blue") }
                        })
                        "call-generate_image" -> tool("release_reply", buildJsonObject {
                            val result = Json.parseToJsonElement(last.string("content")).jsonObject
                            val versions = result.getValue("versions").jsonArray
                            // One broken sibling must not discard either approved original or buy a second generation.
                            assertEquals(1L, result.number("unavailable"))
                            assertEquals(2, versions.map { it.jsonObject.string("id") }.distinct().size)
                            putJsonArray("parts") {
                                addJsonObject { put("text", draft) }
                                versions.forEach { version -> addJsonObject { put("file", version) } }
                            }
                        })
                        else -> { responseCode = 400; "{}" }
                    }
                }
            }
        }
        val room = group.number("id")
        fun PhoneHome.posts() = command("posts") { put("room", room); put("limit", 10) }.jsonArray.map { it.jsonObject }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(title)
                type("@")
                button(name)
                type(prompt)
                icon(getString(R.string.composer_send))
                val review = getString(R.string.group_approval, name, getString(R.string.resident_review))
                button(review)
                button(getString(R.string.resident_allow))
                button(getString(R.string.group_approval, name, getString(R.string.resident_review_parts)))
                await { has(draft) }
                button(getString(R.string.resident_prepare_delivery))
                await { has(getString(R.string.group_review_media)) }
                assertTrue(h.posts().none { it.flag("has_parts") || it.string("body").contains(draft) })
            }
            assertTrue(calls.first().body.contains("蓝色条纹"))
            assertFalse(calls.first().body.contains(prompt))
            assertTrue(calls[1].body.contains(summary) && calls[1].body.contains(prompt))
            assertFalse(calls[1].body.contains("蓝色条纹"))
        }
        val count = calls.size
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(title)
                button(getString(R.string.group_approval, name, getString(R.string.group_review_media)))
                await { has(getString(R.string.group_recover_media)) }
                assertFalse(has(draft))
                button(getString(R.string.resident_group_publish))
                await { h.posts().any { it.flag("has_parts") } && !has(getString(R.string.group_recover_media)) }
                if (has(getString(R.string.group_latest))) button(getString(R.string.group_latest))
                button(getString(R.string.resident_released))
                await { has("sketch.png") && has("sketch-2.png") }
            }
        }
        home(false).use { h ->
            val post = h.posts().single { it.flag("has_parts") }
            assertTrue(post.string("body").isEmpty() && post.getValue("mentions").jsonArray.isEmpty())
            val activity = h.command("group_activity") { put("room", room) }.jsonObject
            assertTrue(activity.getValue("recoverable").jsonArray.isEmpty())
            val usage = h.command("group_usage") {
                put("room", room)
                put("revision", group.number("revision"))
                put("details", true)
            }.jsonObject
            assertEquals(1, usage.getValue("members").jsonArray.count { it.jsonObject["summary"] == JsonPrimitive(summary) })
        }
        assertEquals(count, calls.size)
        assertEquals(1, calls.count { it.url == endpoint })
    }

}

// A published request for help may buy exactly one reply; a summary may
// only reach the selected service and the member who owns that context.
internal class GroupRelayJourneyTest : OriginalScreenJourney() {
    @Test fun approvedRelayAndMemberSummarySurviveReopen() {
        val title = "转接核对"
        val question = "请同伴核对这份资料"
        val handoff = "请复核资料出处"
        val response = "资料来自公开年报"
        val summary = "已核过年报"
        val peer = ProviderModel(modelId = "checker", supportsReasoning = false)
        val lead = ProviderModel(modelId = "lead", supportsReasoning = false)
        val writer = ProviderModel(modelId = "group-writer", supportsReasoning = false, supportsTools = false)
        val room = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val peers = runBlocking {
                models.saveProfile(ProviderProfile(name = "校对", baseUrl = "https://verify.invalid", apiKey = "sample", models = listOf(lead, peer, writer)))
                resident.settings(resident.settings(), CompressionPreference(autoCompactPercent = 0, compactionPresetId = writer.id))
                listOf("小柔" to lead, "小江" to peer).map { (label, model) ->
                    val id = models.create(label)
                    val preset = models.directory(id).first.single().toPresets().single { it.model == model.modelId }
                    models.choose(resident.chat.page(id).stamp, preset)
                    id
                }
            }
            val group = h.command("create_group") {
                put("title", title)
                put("moderated", false)
                putJsonArray("members") { peers.forEach { add(h.target(it)) } }
            }.jsonObject
            val id = group.number("id")
            fun reply(text: String) = frame(buildJsonObject { put("content", text) }, "stop")
            respond = { upload ->
                val body = Json.parseToJsonElement(upload.body).jsonObject
                val last = body.getValue("messages").jsonArray.last().jsonObject
                when {
                    body.string("model") == writer.modelId -> reply(summary)
                    body.string("model") == peer.modelId -> reply(response)
                    last.string("role") == "tool" -> reply(handoff)
                    else -> tool("address_group_reply", buildJsonObject {
                        putJsonArray("mentions") { add(peers.last()) }
                        put("replyTo", Json.parseToJsonElement(last.string("content")).jsonObject.number("respondTo"))
                    })
                }
            }
            screen(resident) {
                button(title)
                type("@")
                button("小柔")
                type(question)
                icon(getString(R.string.composer_send))
                button(getString(R.string.group_approval, "小柔", getString(R.string.resident_review)))
                await { has(handoff) }
                assertTrue(calls.none { it.body.contains(peer.modelId) })
                button(getString(R.string.resident_group_publish))
                await { has(response) }
                assertTrue(calls.last().body.contains(handoff))
                openContext()
                val action = getString(R.string.context_compact)
                button(action)
                await { has(writer.modelId) }
                await {
                    val dialog = roots().map { it.semanticsOwner.rootSemanticsNode.tree() }
                        .firstOrNull { tree -> tree.any { node ->
                            node.config.getOrNull(SemanticsProperties.Text)?.any { writer.modelId in it.text } == true
                        } }
                    dialog?.filter { SemanticsProperties.Disabled !in it.config &&
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == action } == true }
                        ?.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }?.singleOrNull()?.invoke() == true
                }
                button(getString(R.string.group_context_summary))
                await { has(summary) }
            }
            peers.forEach { assertNull(runBlocking { resident.chat.page(it).latest }) }
            id
        }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(title)
                await { has(question) && has(handoff) && has(response) }
                openContext()
                button(getString(R.string.group_context_summary))
                await { has(summary) }
            }
            val group = h.command("group") { put("room", room) }.jsonObject
            val data = h.command("group_usage") {
                put("room", room)
                put("revision", group.number("revision"))
                put("details", true)
            }.jsonObject
            assertEquals(1, data.getValue("members").jsonArray.count { it.jsonObject["summary"] == JsonPrimitive(summary) })
        }
        assertEquals(listOf(lead.modelId, lead.modelId, peer.modelId, writer.modelId),
            calls.map { Json.parseToJsonElement(it.body).jsonObject.string("model") })
        assertTrue(calls.last().body.contains(question))
        assertFalse(calls.last().body.contains(response))
    }

    private fun openContext() = click { cfg ->
        cfg.getOrNull(SemanticsProperties.ContentDescription)?.any { "上下文" in it } == true
    }
}
