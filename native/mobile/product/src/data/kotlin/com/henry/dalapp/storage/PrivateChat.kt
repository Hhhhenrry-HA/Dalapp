package com.henry.dalapp.storage

import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.HomeFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

/** One screen snapshot. A delayed click must never borrow a newer selection or history. */
data class ChatStamp(val owner: String, val selection: Long, val policy: Long, val history: Long)
internal data class PrivateTurn(
    val seq: Long,
    val root: Long?,
    val version: Long?,
    val phase: WirePhase?,
    val pinned: Boolean,
    val forwarded: Boolean,
    internal val audience: WireAudience?,
    val hasHandoffs: Boolean,
    val wroteFiles: Boolean,
    val lines: List<AgentMessage>,
    val exports: List<MessageAttachment>,
    val topicAfter: Boolean,
    internal val historyDetails: WireHistoryDetails? = null,
    internal val toolHistory: Map<String, WireToolHistoryView> = emptyMap(),
)
internal data class ChatPage(
    val stamp: ChatStamp,
    val turns: List<PrivateTurn>,
    internal val next: WireChatCursor?,
    internal val checkpoint: WireCheckpoint?,
    val latest: Long?,
    val readMark: Long?,
    val replaceable: Long?,
    val canCompact: Boolean,
)

internal data class WorkPage(
    val work: WireWorkHead,
    val selection: Long,
    val policy: Long,
    val turns: List<PrivateTurn>,
    val next: Long?,
    val latest: Long,
    internal val checkpoint: WireCheckpoint?,
    val canCompact: Boolean,
)

data class TurnRef(val owner: String, val run: Long, val thread: Long? = null)
data class JournalPosition(val batch: Long?, val input: Long?)
internal data class ReplyFrame(
    val ref: TurnRef,
    val phase: WirePhase,
    val active: Boolean,
    val compacting: Boolean,
    val position: JournalPosition,
    val draft: AgentMessage?,
    val review: String?,
    val inputToken: String?,
    internal val delegation: WireApproval?,
    val resumeStep: String?,
    val receipt: Unresolved?,
    val failure: WireFailure? = null,
    val summaryPending: Boolean = false,
    val issueId: String? = null,
    val issueDismissed: Boolean = false,
)

internal class PrivateChat(
    private val call: suspend (String, (WireTarget) -> Command) -> JsonElement,
) {
    suspend fun translate(stamp: ChatStamp, turn: PrivateTurn, key: String): WireTranslationUpdate =
        WireTranslationUpdate.read(call(stamp.owner) {
            Command.TranslateMessage(it, WireTranslate(turn.seq, turn.version, stamp.selection, key))
        })

    internal suspend fun page(owner: String, search: String = "", after: WireChatCursor? = null, limit: Int = 32): ChatPage =
        WireTimeline.read(call(owner) { target ->
            Command.Timeline(target, search.ifEmpty { null }, after, limit)
        }).page(owner)

    suspend fun locate(stamp: ChatStamp, seq: Long, limit: Int = 32): ChatPage =
        WireTimeline.read(call(stamp.owner) { Command.LocateTurn(it, seq, stamp.history, limit) }).page(stamp.owner)

    private fun WireTimeline.page(owner: String): ChatPage {
        val marked = topics.toSet()
        return ChatPage(
            ChatStamp(owner, selection, policy, revision),
            turns.map { it.turn(marked) },
            next, checkpoint, latest, read_mark, replaceable, can_compact,
        )
    }

    private fun ChatStamp.seen(settings: CompressionPreference) = WireSeen(selection, policy, history, settings.choice())

    /** 'saved' is sent only once the device owns the message, including
     * admission failures which the owner can explicitly retry. */
    suspend fun post(
        stamp: ChatStamp, work: WorkPage?, during: ReplyFrame?, intent: MailIntent,
        settings: CompressionPreference, saved: () -> Unit = {}
    ): Long {
        val result = WirePosted.read(call(stamp.owner) { target ->
            val attempt = when (intent) {
                is MailIntent.Send -> WireAttempt.New(intent.letter)
                is MailIntent.Retry -> WireAttempt.Retry(intent.item.id, intent.item.revision)
            }
            val destination = when {
                during != null -> WireDestination.During(during.ref.run, during.ref.thread, checkNotNull(during.inputToken))
                work != null -> WireDestination.Work(work.work.id, work.work.run, stamp.policy, settings.choice())
                else -> WireDestination.Private(stamp.history, stamp.policy, settings.choice())
            }
            Command.PostLocal(target, WirePost(intent.address, attempt, destination))
        })
        saved()
        return when (result) {
            is WirePosted.Admitted -> result.run
            is WirePosted.Failed -> throw HomeFailure(result.code)
        }
    }

    suspend fun works(owner: String, before: Long? = null, limit: Int = 32): WireWorkListing =
        WireWorkListing.read(call(owner) { Command.WorkList(it, before, limit) })

    internal fun delegations(owner: String, source: Long) = flow {
        do {
            val panel = WireDelegationPanel.read(call(owner) { Command.DelegationPanel(it, source) })
            emit(panel)
            val live = panel.live
            if (live) delay(800)
        } while (live)
    }.distinctUntilChanged()

    suspend fun work(owner: String, id: Long, before: Long? = null, limit: Int = 32): WorkPage =
        WireWorkPage.read(call(owner) { Command.WorkPage(it, id, before, limit) }).page()

    suspend fun locateWork(owner: String, id: Long, seq: Long, limit: Int = 32): WorkPage =
        WireWorkPage.read(call(owner) { Command.LocateWork(it, id, seq, limit) }).page()

    private fun WireWorkPage.page() = WorkPage(
        work, selection, policy, turns.map { it.turn() }, next, latest, checkpoint, can_compact,
    )

    suspend fun follow(page: WorkPage, request: String, text: String, settings: CompressionPreference): Long =
        call(page.work.assistant) {
            Command.ContinueWork(it, WireWorkSubmission(
                page.work.id, page.work.run, page.selection, page.policy, request, text, settings.choice(),
            ))
        }.jsonPrimitive.long

    suspend fun lookup(work: WireWorkHead, request: String): Long =
        call(work.assistant) { Command.LookupWork(it, work.id, request) }.jsonPrimitive.long

    suspend fun remove(work: WireWorkHead) {
        call(work.assistant) { Command.DeleteWork(it, work.id, work.run) }
    }

    suspend fun send(stamp: ChatStamp, request: String, text: String, settings: CompressionPreference): Long =
        (WireReceipt.read(call(stamp.owner) {
            Command.Send(
                it, request, text, selection = stamp.selection, policy = stamp.policy,
                history = stamp.history, compaction = settings.choice(),
            )
        }) as WireReceipt.Admitted).run

    internal suspend fun status(owner: String, run: Long) = WireRunView.read(call(owner) { Command.Run(it, run) })

    suspend fun dismissIssue(ref: TurnRef, issue: String) {
        call(ref.owner) { Command.DismissTurnIssue(it, ref.run, ref.thread, issue) }
    }

    /** One subscription for a visible run. Leaving it never stops the worker.
     * Fetch committed lines on journal changes and once when the stream ends. */
    fun frames(ref: TurnRef): Flow<ReplyFrame> = flow {
        val opened = System.currentTimeMillis()
        do {
            val value = WireTurnView.read(call(ref.owner) { Command.TurnProgress(it, ref.run, ref.thread) })
            val turn = value.turn
            val active = turn.active
            val text = value.progress?.text.orEmpty()
            val thought = value.thought
            val draft = if (text.isEmpty() && thought == null) null else AgentMessage(
                id = "live:${ref.run}",
                role = MessageRole.ASSISTANT,
                content = text,
                thoughts = thought?.let { listOf(ThoughtBlock(text = it)) }.orEmpty(),
                isStreaming = true,
                createdAt = opened,
            )
            emit(
                ReplyFrame(
                    ref, turn.phase, active, active && (turn.manual || turn.summarizing),
                    JournalPosition(turn.batch, turn.input),
                    draft, value.review,
                    turn.input_token,
                    turn.delegation,
                    value.resume_step,
                    value.receipt?.unresolved(ref),
                    turn.failure,
                    turn.summary_pending,
                    turn.issue_id,
                    turn.issue_dismissed,
                )
            )
            if (active) delay(80)
        } while (active)
    }.distinctUntilChanged()

    suspend fun lookup(owner: String, request: String) =
        call(owner) { Command.Lookup(it, request = request) }.jsonPrimitive.long

    /** No generation until Android can actually host the saved attempt. */
    suspend fun prepare(stamp: ChatStamp, expected: Long, request: String, edit: String?, settings: CompressionPreference): Long =
        WireReplacementReceipt.read(call(stamp.owner) {
            Command.PrepareReplacement(it, expected, request, edit, stamp.seen(settings))
        }).run

    suspend fun start(owner: String, run: Long) {
        call(owner) { Command.StartPrepared(it, run) }
    }

    suspend fun compact(stamp: ChatStamp, request: String, settings: CompressionPreference): Long =
        call(stamp.owner) { Command.CompactPrivate(it, request, stamp.seen(settings), retry_rejected = true) }.jsonPrimitive.long

    suspend fun compact(page: WorkPage, request: String, settings: CompressionPreference): Long =
        call(page.work.assistant) {
            Command.CompactWork(it, WireWorkCompression(
                page.work.id, page.latest, page.selection, page.policy, request, settings.choice(),
            ))
        }.jsonPrimitive.long

    suspend fun resume(owner: String, run: Long, step: String) {
        call(owner) { Command.Resume(it, run, step) }
    }

    suspend fun reconcile(owner: String, run: Long, operation: String, receipt: String, focused: () -> Boolean) {
        call(owner) {
            check(focused())
            Command.Reconcile(it, run, operation, receipt)
        }
    }

    internal suspend fun endUnconfirmedModel(action: Unresolved, focused: () -> Boolean) {
        call(action.ref.owner) {
            check(action.canEnd && action.ref.thread == null && focused())
            Command.EndUnconfirmedModel(it, action.ref.run, action.id)
        }
    }

    suspend fun newTopic(stamp: ChatStamp) {
        call(stamp.owner) { Command.NewTopic(it, stamp.history) }
    }

    suspend fun forget(owner: String, root: Long) {
        call(owner) { Command.Forget(it, root) }
    }

    suspend fun stop(owner: String, run: Long) {
        call(owner) { Command.Stop(it, run) }
    }
}


internal fun WireAttachment.attachment() = MessageAttachment(
    id = id, name = name, mimeType = mime_type, kind = AttachmentKind.valueOf(kind),
    sizeBytes = size_bytes.toLong(), sha256 = sha256.orEmpty(),
)

internal fun MessageAttachment.wireAttachment() = WireAttachment(
    id = id, name = name, mime_type = mimeType, kind = kind.name,
    size_bytes = Math.toIntExact(sizeBytes), sha256 = sha256,
)

internal fun WireTranscript.turn(topics: Set<Long> = emptySet()): PrivateTurn = PrivateTurn(
    seq, root, version, phase, pinned, forwarded, audience, has_handoffs, wrote_files,
    lines.mapIndexed { index, line ->
        when (val message = line.message) {
            is WireMessage.User -> AgentMessage(
                line.id,
                MessageRole.USER,
                message.value,
                translateKey = line.translate_key, translation = line.translation,
                createdAt = line.at,
                attachments = line.attachments.orEmpty().map { it.attachment() },
                forwarded = index == 0 && forwarded
            )

            is WireMessage.Assistant -> {
                val final = phase == WirePhase.Answered && index == lines.lastIndex
                AgentMessage(
                    line.id,
                    MessageRole.ASSISTANT,
                    message.text,
                    translateKey = line.translate_key, translation = line.translation,
                    createdAt = line.at,
                    thoughts = message.reasoning?.let { listOf(ThoughtBlock(text = it)) }.orEmpty(),
                    toolCalls = message.calls.map { ToolCall(it.id, it.name, it.arguments.toString()) },
                    modelName = model,
                    usage = if (final) usage?.reported() else null
                )
            }

            is WireMessage.Tool -> {
                val value = message.value
                val view = checkNotNull(line.tool_history)
                AgentMessage(
                    line.id,
                    MessageRole.TOOL,
                    if (value is JsonPrimitive && !view.original_as_json) value.content else value.toString(),
                    createdAt = line.at,
                    toolCallId = message.id,
                )
            }

            is WireMessage.Image, is WireMessage.Summary -> error("timeline")
        }
    },
    exports.map { it.attachment() },
    seq in topics,
    history_details,
    buildMap { lines.forEach { line -> line.tool_history?.let { put(line.id, it) } } },
)

private fun WireTurnUsage.reported(): TokenUsage? {
    if (source != WireUsageSource.Reported) return null
    return TokenUsage(input?.toInt() ?: 0, output?.toInt() ?: 0, cached?.toInt(), reasoning?.toInt() ?: 0)
}