package com.henry.dalapp.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.ManualCompaction
import java.security.SecureRandom
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = PreviewApplication::class)
class HistoryJourneyTest {
    // After several paid summaries, a late receipt must not overwrite a new
    // branch. Earlier questions stay searchable until the owner clears them.
    @Test fun liveHistoryTracksCommittedRowsAndKeepsSearch() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val base = app.cacheDir.resolve("history").apply { check(mkdir()) }
        val payloads = mutableMapOf<String, ByteArray>()
        val slots = ProfileSlots(
            { payloads[it.decodeToString()] }, { k, v -> payloads[k.decodeToString()] = v },
            { payloads.remove(it.decodeToString()) }, { error("Unexpected service removal") },
        )
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        PhoneHome(base.resolve("home"), secret, true, slots, { null }, null).use { home ->
            val bridge = AndroidResident { home }
            val models = AssistantModels(bridge, UiMessages())
            val repo = DalappRepository.create(app, models, bridge.engine, base.resolve("people"), base.resolve("skills"), base.resolve("files"))
            val assistant = repo.ensureAssistant()
            val other = repo.createAssistant("邻居")
            val model = ProviderModel(modelId = "test")
            models.saveProfile(ProviderProfile(name = "本地样本", baseUrl = "https://offline.invalid", models = listOf(model)))
            val preset = models.profiles().single().toPreset(model)
            assertTrue(repo.selectAssistantModel(checkNotNull(repo.getConversation(assistant)), preset))
            val permit = ManualCompaction(preset, preset, true)
            fun question(text: String) = AgentMessage(role = MessageRole.USER, content = text)
            fun answer(text: String) = AgentMessage(role = MessageRole.ASSISTANT, content = text)
            fun summary(rows: List<AgentMessage>, index: Int) = AgentMessage(
                role = MessageRole.CHECKPOINT, content = "已归档 $index",
                compaction = CompactionRecord(12000, 30, rows.count(HistoryProjector::isRecord) - 2),
            )
            val needle = "之前的蓝色邀请函"
            val longText = "上个月的记录，保留详细数据。".repeat(2048)
            val old = buildList {
                repeat(128) { i ->
                    add(question(if (i == 0) needle else "第 $i 项"))
                    add(answer("$i $longText"))
                }
            }
            repo.appendPrelude(assistant, old)
            val observer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val observed = repo.observeMessages(assistant).stateIn(observer)
                suspend fun through(id: String) = withTimeout(45_000) {
                    observed.first { it.lastOrNull()?.id == id }
                }

                suspend fun measure(tag: String, message: AgentMessage, save: suspend () -> Unit) {
                    val before = observed.value
                    val start = System.nanoTime()
                    save()
                    val stored = System.nanoTime()
                    val after = through(message.id)
                    val visible = System.nanoTime()
                    val replaced = before.indices.filter { before[it] !== after[it] }
                    val bytes = replaced.sumOf { after[it].content.encodeToByteArray().size.toLong() }
                    println("HISTORY $tag saveMs=${(stored-start)/1_000_000} visibleMs=${(visible-start)/1_000_000} rebuiltOld=${replaced.size} oldBodyBytes=$bytes")
                    assertEquals(before, after.dropLast(1))
                    assertEquals(message, after.last())
                }
                repeat(3) { index ->
                    val input = repo.getMessages(assistant)
                    val marker = summary(input, index)
                    measure("summary$index", marker) {
                        repo.saveManualSummary(assistant, permit, DalappRepository.PendingSummary(marker, input))
                    }
                    val q = question("继续 $index")
                    repo.saveQuestion(checkNotNull(repo.getConversation(assistant)), q, preset.id)
                    through(q.id)
                    val reply = answer("第 $index 次完整答复")
                    measure("reply$index", reply) { repo.commitReply(assistant, reply) }
                    repo.completeRun(assistant)
                }
                assertEquals(old.first().id, repo.searchMessages(needle, assistant).single().messageId)
                assertFalse(HistoryProjector.activeSlice(observed.value).any { it.id == old.first().id })
                val previews = repo.observeChatPreviews().stateIn(observer)
                suspend fun preview(owner: String, id: String): ChatPreview = withTimeout(15_000) {
                    previews.first { it[owner]?.id == id }.getValue(owner)
                }
                val neighbor = question("另一位好友的资料")
                assertTrue(repo.appendMessage(other, neighbor))
                assertEquals(0, preview(other, neighbor.id).incoming)
                val latest = observed.value
                val last = latest.last()
                val q = latest[latest.lastIndex - 1]
                assertNotNull(repo.beginRegeneration(assistant, q.id, last.id, "改成简版"))
                val revised = answer("简版内容")
                repo.commitReply(assistant, revised)
                repo.completeRun(assistant)
                val updated = through(revised.id)
                val afterEdit = preview(assistant, revised.id)
                assertEquals(old.size / 2 + 3, afterEdit.incoming)
                assertEquals(repo.observeChatPreviews().first().getValue(assistant), afterEdit)
                assertEquals("改成简版", updated.single { it.id == q.id }.content)
                assertFalse(updated.any { it.id == last.id || it.content == "另一位好友的资料" })
                assertTrue(repo.observeReplyVersions(assistant).first().getValue(q.id).any { v -> v.messages.any { it.id == last.id } })
                val stale = DalappRepository.PendingSummary(summary(latest, 99), latest)
                val rejected = runCatching { repo.saveManualSummary(assistant, permit, stale) }.exceptionOrNull()
                assertTrue(rejected is DalappRepository.HistoryChanged)
                repo.updateMessageTranslation(old.first().id, "blue invitation")
                withTimeout(45_000) { observed.first { it.firstOrNull()?.translation == "blue invitation" } }
                repo.deleteMessage(assistant, old[2].id)
                withTimeout(45_000) { observed.first { rows -> rows.none { it.id == old[2].id } } }
                assertEquals(repo.getMessages(assistant), observed.value)
                repo.clearPrivateHistory(assistant, revised.id)
                withTimeout(45_000) { observed.first { it.isEmpty() } }
                assertTrue(repo.searchMessages(needle, assistant).isEmpty())
                assertTrue(repo.observeReplyVersions(assistant).first().isEmpty())
                withTimeout(15_000) { previews.first { assistant !in it } }
                assertEquals(neighbor, repo.getMessages(other).single())

                // A late tool receipt can publish an earlier call, exactly once.
                val next = question("继续整理")
                repo.saveQuestion(checkNotNull(repo.getConversation(assistant)), next, preset.id)
                assertEquals(0, preview(assistant, next.id).incoming)
                val tool = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL
                val delivery = answer("准备中").copy(toolCalls = listOf(ToolCall("receipt", tool, """{"body":"整理完毕"}""")))
                val order = checkNotNull(repo.commitReply(assistant, delivery))
                through(delivery.id)
                assertTrue(repo.observeHistory(assistant).first().order >= order)
                assertEquals(next.id, repo.observeChatPreviews().first().getValue(assistant).id)
                assertTrue(repo.appendMessage(assistant, AgentMessage(role = MessageRole.TOOL, toolCallId = "receipt",
                    toolName = tool, toolStatus = ToolOutcomeStatus.SUCCEEDED)))
                repo.completeRun(assistant)
                val delivered = preview(assistant, delivery.id)
                assertEquals(1, delivered.incoming)
                assertEquals("整理完毕", delivered.text)
                assertEquals(repo.observeChatPreviews().first().getValue(assistant), delivered)
                val follow = question("还有一份")
                assertTrue(repo.appendMessage(assistant, follow))
                assertEquals(delivery.id, preview(assistant, follow.id).lastIncomingId)
                repo.deleteMessage(assistant, delivery.id)
                withTimeout(15_000) { previews.first { it[assistant]?.incoming == 0 } }
                assertEquals(repo.observeChatPreviews().first(), previews.value)
                assertEquals(neighbor, repo.getMessages(other).single())
            } finally {
                observer.coroutineContext.job.cancelAndJoin()
            }
        }
    }
}
