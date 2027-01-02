package com.henry.dalapp.mobile

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.*
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAttachment
import com.henry.dalapp.contract.resident.WireAudience
import com.henry.dalapp.contract.resident.WirePart
import com.henry.dalapp.contract.resident.WireContactVoice
import com.henry.dalapp.contract.resident.WireDraft
import com.henry.dalapp.contract.resident.WireProfile
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.speech.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import com.henry.dalapp.contract.resident.WireAttachmentInput

internal class PhonePreferencesJourneyTest : OriginalScreenJourney() {
    private fun ComponentActivity.settings(entry: Int) {
        button(getString(R.string.home_me))
        button(getString(R.string.assistant_drawer_settings))
        button(getString(entry))
    }

    // The two acknowledgements may never approve a side effect. A response must
    // reach the original chat once, even when the final tool ends the model loop.
    // Deleting the author must not remove the second friend's records or allow
    // a late editor to restore the first one's private data.
    @Test fun deliveryAndDeletionFromTheOriginalPages() {
        val name = "值班校对"
        val other = "存档员"
        val answer = "已核对，保留原格式。"
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.create(other)
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid",
                    apiKey = "sample", models = listOf(ProviderModel(modelId = "main", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            screen(resident) {
                settings(R.string.settings_delivery)
                button(getString(R.string.delivery_enable))
                await { h.command(Command.ReplySettings).jsonObject.flag("enabled") }
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val input = WireAttachmentInput.read(h.command(Command.PrepareAttachment("稿件.md")))
            val key = input.id
            val prefix = "字".repeat(1500)
            h.incoming(key).writeBytes((prefix + "尾部材料".repeat(1100)).encodeToByteArray())
            val file = WireAttachment.read(h.command(Command.InspectAttachment(input)))
            assertEquals("TEXT_DOCUMENT", file.kind)
            h.command(Command.Draft(who, WireDraft("对照材料", listOf(file))))
            respond = { upload ->
                val messages = Json.parseToJsonElement(upload.body).jsonObject.getValue("messages").jsonArray
                val last = messages.last().jsonObject
                check(last.string("role") == "tool")
                check(!upload.body.contains("尾部材料"))
                if (calls.size == 1) {
                    check(last.string("content").contains("APPROVED"))
                    tool("read_turn_attachment",buildJsonObject { put("id",key); put("encoding","utf8") })
                } else {
                    check(calls.size == 2)
                    val piece = Json.parseToJsonElement(last.string("content")).jsonObject
                    check(piece.string("data") == prefix.take(1365) && piece.number("nextOffset") == 4095L)
                    tool("deliver_response",buildJsonObject { put("body",answer) })
                }
            }
            screen(resident) {
                button(name)
                icon(getString(R.string.composer_send))
                await { has(answer) }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val turn = runBlocking { resident.chat.page(who).turns.single() }
            assertEquals(answer,turn.lines.last().content)
            assertFalse(turn.lines.any { "字".repeat(100) in it.content })
            screen(resident) {
                button(getString(R.string.home_contacts))
                button(name)
                val remove = getString(R.string.assistant_drawer_delete)
                button(remove)
                await {
                    val dialog = roots().map { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull { tree ->
                        tree.any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any {
                            it.text == getString(R.string.assistant_drawer_delete_title)
                        } == true }
                    }
                    dialog?.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == remove } == true }
                        ?.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }?.lastOrNull()?.invoke() == true
                }
                await { has(other) && !has(name) }
            }
        }
        home(false).use { h ->
            assertEquals(other, h.command(Command.Inbox).jsonArray.single().jsonObject.string("name"))
            assertTrue(runCatching { h.command(Command.Draft(who)) }.exceptionOrNull() is HomeFailure)
            assertEquals(2,calls.size)
        }
    }
}

internal class SpeechJourneyTest : OriginalScreenJourney() {
    // A cloud clip already paid for must be replayed from memory; an edit from
    // a stale page must not overwrite the current service or reuse its secret.
    @Test fun originalSpeechPageAndCloudProfiles() {
        home(true).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.speech_settings_title))
                button(getString(R.string.speech_settings_auto_speak))
                button(getString(R.string.speech_settings_save))
                await { has(getString(R.string.speech_settings_saved)) }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            respond = { upload ->
                check(upload.url == "https://voice.invalid/v1/audio/speech")
                check(upload.headers.contains("speech-sample"))
                "ID3offline-sample"
            }
            runBlocking {
                val binding = VoiceBinding(resident)
                val initial = binding.load()
                assertTrue(initial.autoSpeak)
                val profile = VoiceFields(baseUrl = "https://voice.invalid", apiKey = "speech-sample")
                val saved = binding.save(initial.copy(output = TtsProvider.OPENAI, voices = mapOf(TtsProvider.OPENAI to profile)))
                assertTrue(saved.tts.hasKey && saved.tts.apiKey.isEmpty())
                assertTrue(runCatching { binding.save(initial) }.exceptionOrNull() is SpeechException)
                val reading = checkNotNull(binding.playback(null, false))
                repeat(2) {
                    assertEquals("ID3offline-sample", binding.synthesize("样本",reading.revision,null,reading.output,null,reading.speaker).decodeToString())
                }
                assertEquals(1,calls.size)
                // Segmenting for an Android engine must not split a surrogate
                // pair or silently drop a paid cloud segment at a boundary.
                val mixed = "今天🌅，稍后再见！".repeat(570)
                assertEquals(mixed, binding.segments(mixed, null, null, null).joinToString(""))
                val system = binding.segments(mixed, 3, null, null)
                assertEquals(mixed, system.joinToString(""))
                assertTrue(system.all { it.length <= 3 })
                // Same words, different contacts: sharing the wrong paid clip
                // discloses the selected voice and misattributes the speaker.
                val models = AssistantModels(resident, UiMessages())
                val speaker = models.create("朗读员")
                val second = models.create("记事员")
                fun select(provider: TtsProvider, voice: String) {
                    val target = h.recipient(speaker)
                    val profile = WireProfile.read(h.command(Command.Profile(target)))
                    h.command(Command.SetProfile(target, profile.copy(voice = WireContactVoice(provider, voice))))
                }
                select(TtsProvider.OPENAI, "coral")
                suspend fun speak(id: String) {
                    val current = checkNotNull(binding.playback(id, true))
                    binding.synthesize("同一句话", current.revision, null, current.output, id, current.speaker)
                }
                val voices = mutableListOf<String>()
                respond = { upload ->
                    voices.add(Json.parseToJsonElement(upload.body).jsonObject.string("voice"))
                    "ID3offline-sample"
                }
                speak(speaker)
                speak(second)
                speak(speaker)
                // The service may return after the owner changed the voice.
                // Its stale response must not reach playback or the cache.
                val began = java.util.concurrent.CountDownLatch(1)
                val finish = java.util.concurrent.CountDownLatch(1)
                respond = {
                    began.countDown()
                    check(finish.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    "ID3offline-sample"
                }
                val pending = async(Dispatchers.Default) {
                    val current = checkNotNull(binding.playback(speaker, true))
                    runCatching {
                        binding.synthesize("正在改声", current.revision, null, current.output, speaker, current.speaker)
                    }.exceptionOrNull()
                }
                try {
                    assertTrue(began.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    select(TtsProvider.OPENAI, "ash")
                } finally { finish.countDown() }
                assertTrue(pending.await() is SpeechException)
                select(TtsProvider.FISH_AUDIO, "fish-private")
                assertEquals(SpeechError.WRONG_VOICE, (runCatching { speak(speaker) }.exceptionOrNull() as SpeechException).error)
                assertEquals(listOf("coral", "alloy"), voices)
                assertTrue(runCatching { binding.save(saved.copy(voices = mapOf(saved.output to
                    saved.tts.copy(baseUrl = "https://other.invalid")))) }.exceptionOrNull() is SpeechException)
                binding.clear()
            }
        }
    }
}

internal class VoiceFileJourneyTest : OriginalScreenJourney() {
    // Generating a clip may cost money. Sending that clip to a conversation
    // requires separate consent, and reopening it must never bill a second time.
    @Test fun approveOneRecordingAndReleaseItsExactBytes() {
        val spoken = "本次交接完毕"
        val url = "https://voice.invalid/v1/audio/speech"
        val raw = ByteArray(2 * 417).also { bytes ->
            for (offset in listOf(0, 417)) {
                bytes[offset] = 0xff.toByte()
                bytes[offset + 1] = 0xfb.toByte()
                bytes[offset + 2] = 0x90.toByte()
            }
        }
        val id = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val (who,revision) = runBlocking {
                val contact = models.create("播音员")
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "editor", supportsReasoning = false))))
                models.choose(resident.chat.page(contact).stamp, models.directory(contact).first.single().toPresets().single())
                val voice = VoiceBinding(resident)
                val profile = VoiceFields(baseUrl = "https://voice.invalid", apiKey = "sample", voiceId = "ash")
                contact to voice.save(voice.load().copy(output = TtsProvider.OPENAI, voices = mapOf(TtsProvider.OPENAI to profile))).revision
            }
            val project = h.command(Command.Project(h.recipient(who), "播音")).jsonObject.getValue("id")
            respond = { upload ->
                val body = Json.parseToJsonElement(upload.body).jsonObject
                bodyStream = null
                if (upload.url == url) {
                    check(body.string("voice") == "ash" && body.string("input") == spoken)
                    val bytes = okio.Buffer().write(raw)
                    bodyStream = okio.Pipe(raw.size.toLong()).also {
                        it.sink.write(bytes,bytes.size)
                        it.sink.close()
                    }
                    ""
                } else {
                    val last = body.getValue("messages").jsonArray.last().jsonObject
                    when (last["tool_call_id"]?.jsonPrimitive?.content) {
                        null -> {
                            check("generate_speech" in body.getValue("tools").toString())
                            tool("generate_speech", buildJsonObject {
                                putJsonObject("destination") { put("project",project); put("path","clip.mp3") }
                                put("text",spoken)
                                put("revision",revision)
                            })
                        }
                        "call-generate_speech" -> tool("release_reply",buildJsonObject {
                            val version = Json.parseToJsonElement(last.string("content")).jsonObject.getValue("version")
                            putJsonArray("parts") { addJsonObject { put("file",version) } }
                        })
                        else -> frame(buildJsonObject { put("content","已交付语音") },"stop")
                    }
                }
            }
            screen(resident) {
                button("播音员")
                type("请录一段语音发给我")
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(spoken) }
                assertTrue(calls.none { it.url == url })
                button(getString(R.string.resident_allow))
                await { !has(spoken) }
                button(getString(R.string.resident_review))
                await { has(getString(R.string.chat_media_voice)) }
                button(getString(R.string.resident_share))
                await { has("已交付语音") }
            }
            who
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val ref = TurnRef(id, resident.chat.page(id).latest!!)
                val receipt = resident.released(ref)
                val file = (receipt.parts.single() as WirePart.File).value
                assertEquals(spoken, checkNotNull(receipt.transcripts)[file.id])
                assertTrue(VoiceBinding(resident).segments("", null, id, SpeechDelivery(ref.run, receipt.audience)).isEmpty())
                assertArrayEquals(raw, resident.fileBytes(ref,file,receipt,0))
            }
            assertEquals(1,calls.count { it.url == url })
        }
    }
}
