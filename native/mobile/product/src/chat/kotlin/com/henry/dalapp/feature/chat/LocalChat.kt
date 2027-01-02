package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import androidx.compose.runtime.*
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** One visible transcript. All stored rows, active run identities and approval
 * tickets come from the same resident. A page can disappear without stopping a run. */
internal class LocalChat(
    val owner: String,
    val thread: WireWorkHead?,
    val resident: AndroidResident,
    val models: AssistantModels,
    private val scope: CoroutineScope,
) {
    private val chat = resident.chat
    private val mail = resident.mail
    val tray = SendingTray(thread?.address ?: owner)
    private val updates = Mutex()
    val address get() = tray.address
    var page by mutableStateOf<ChatPage?>(null)
        private set
    var work by mutableStateOf<WorkPage?>(null)
        private set
    var older by mutableStateOf<List<PrivateTurn>>(emptyList())
        private set
    private var before by mutableStateOf<WireChatCursor?>(null)
    private var beforeWork by mutableStateOf<Long?>(null)
    val hasEarlier get() = before != null || beforeWork != null
    var profiles by mutableStateOf<List<ProviderProfile>>(emptyList())
        private set
    var model by mutableStateOf<WireComposer?>(null)
        private set
    var settings by mutableStateOf(CompressionPreference())
        private set
    var jobs by mutableStateOf(WireWorkListing(emptyList()))
        private set
    var frame by mutableStateOf<ReplyFrame?>(null)
        private set
    var ref by mutableStateOf<TurnRef?>(null)
        private set
    var observation by mutableIntStateOf(0)
        private set
    // A submitted run can finish before Compose subscribes to its first frame.
    private var submitted: Long? = null
    val unknown get() = frame?.receipt
    val resumeStep get() = frame?.resumeStep
    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
    var translating by mutableStateOf<String?>(null)
        private set
    var focusSeq by mutableStateOf<Long?>(null)
        private set
    var focusRequest by mutableIntStateOf(0)
        private set
    val ready get() = page != null || work != null
    val active get() = frame?.active == true || (ref != null && frame?.ref != ref)
    val stamp get() = page?.stamp ?: work?.let { ChatStamp(owner, it.selection, it.policy, 0) }
    val turns get() = older + (page?.turns ?: work?.turns).orEmpty().asReversed()
    val preset get() = model?.let { selected ->
        profiles.asSequence().filter { it.id == selected.selected?.service }.flatMap { it.toPresets() }
            .singleOrNull { it.id == selected.record }?.copy(reasoningLevel = selected.effort)
    }

    private suspend fun reports(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = failure.chatIssue()
        }
    }

    /** One UI intent at a time. Stop and review address the run shown, not the newest one. */
    private fun submit(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                reports { updates.withLock { action() } }
            } finally {
                resident.workChanged.trySend(Unit)
                saving = false
            }
        }
    }

    suspend fun open() = reports {
        updates.withLock {
            error = null
            val (catalog, selected) = models.directory(owner)
            settings = resident.settings()
            profiles = catalog
            model = selected
            load()
            observation++
        }
    }

    private suspend fun load(following: Boolean = false) {
        if (following && focusSeq != null) return
        if (!following) {
            older = emptyList()
            focusSeq = null
        }
        // Read receipts before the transcript. A letter consumed between
        // these reads will be rendered once, by its committed line id.
        val pending = mail.pending(address)
        val run = if (thread == null) {
            val current = chat.page(owner)
            if (older.isEmpty()) before = current.next
            else if (current.stamp.history != page?.stamp?.history && before != null) {
                before = chat.locate(current.stamp, older.first().seq, limit = 1).next
            }
            page = current
            jobs = chat.works(owner)
            current.latest
        } else {
            val current = chat.work(owner, thread.id)
            work = current
            if (older.isEmpty()) beforeWork = current.next
            current.latest
        }
        val shown = run?.let { TurnRef(owner, it, thread?.id) }
        if (shown != ref) {
            frame = null
            ref = shown
        }
        tray.items = pending
    }

    suspend fun observe(turn: TurnRef, generation: Int, answered: (PrivateTurn) -> Unit) = reports {
        chat.frames(turn).collect { next ->
            updates.withLock {
                if (turn != ref || generation != observation) return@withLock
                val prior = frame
                frame = next
                if (!next.active || prior?.position != next.position) load(following = true)
                val local = submitted == turn.run
                if (!next.active && local) submitted = null
                if ((local || prior?.active == true) && !next.active && next.phase == WirePhase.Answered && focusSeq == null) {
                    (page?.turns ?: work?.turns)?.firstOrNull { it.version == turn.run }
                        ?.takeIf { it.lines.lastOrNull()?.role == MessageRole.ASSISTANT }?.let(answered)
                }
            }
        }
    }

    suspend fun earlier() = reports {
        updates.withLock {
            val cursor = before
            val workCursor = beforeWork
            val extra = when {
                cursor != null -> chat.page(owner, after = cursor).also { before = it.next }.turns

                workCursor != null -> chat.work(owner, checkNotNull(thread).id, workCursor)
                    .also { beforeWork = it.next }.turns

                else -> return@withLock
            }
            older = extra.asReversed() + older
        }
    }

    suspend fun attachment(file: MessageAttachment): ByteArray {
        return verifiedFile(file.sizeBytes, file.sha256) { offset ->
            resident.read {
                command(Command.Attachment(recipient(owner), thread?.id, file.id, offset)).jsonArray
            }
        }
    }

    fun locate(hit: ChatLocation) = submit {
        if (thread == null) {
            val current = chat.locate(checkNotNull(stamp).copy(history = hit.revision), hit.seq)
            page = current
            before = current.next
        } else {
            val current = chat.locateWork(owner, thread.id, hit.seq)
            work = current
            beforeWork = current.next
        }
        older = emptyList()
        focusSeq = hit.seq
        focusRequest++
    }

    fun latest() = submit {
        load()
        observation++
    }
    fun moreWorks() = submit {
        val current = jobs
        val page = chat.works(owner, current.more ?: return@submit)
        if (jobs === current) jobs = page.copy(items = current.items + page.items)
    }

    fun send(draft: EditorDraft, later: Boolean) {
        if (saving || !ready) return
        val chosen = model ?: return
        val letter = WireLetter(
            WireUserMessage(UUID.randomUUID().toString(), draft.text, draft.files.map { it.wireAttachment() }, System.currentTimeMillis()),
            chosen.revision,
            chosen.record ?: return,
            chosen.mode,
            during = frame?.takeIf { it.active }?.ref?.run?.toString(),
            later = later
        )
        tray.preview = letter
        post(null, letter, draft)
    }

    fun retry(row: SentLetter) = post(row, row.letter, null)

    private fun post(retry: SentLetter?, letter: WireLetter, draft: EditorDraft?) {
        val shown = stamp ?: return
        val job = work
        val running = frame?.takeIf { it.active && retry == null }
        val choice = settings
        submit {
            try {
                draft?.sending()
                val intent = if (retry == null) MailIntent.Send(address, letter) else MailIntent.Retry(retry)
                try {
                    submitted = chat.post(shown, job, running, intent, choice) {
                        if (draft?.text == letter.message.content && draft.files.map { it.wireAttachment() } == letter.message.attachments) draft.detach()
                    }
                } finally {
                    load()
                }
            } finally {
                tray.withdrawPreview()
            }
        }
    }

    fun discard(row: SentLetter) = submit {
        mail.discard(row)
        load()
    }

    fun repeat(id: String, tail: String, edit: String?, resume: Boolean, accepted: () -> Unit) {
        val shown = page ?: return
        val run = shown.replaceable ?: return
        if (tail != run.toString() || shown.turns.first().lines.first().id != id) return
        val choice = settings
        val step = resumeStep
        submit {
            try {
                if (resume) {
                    chat.resume(owner, run, checkNotNull(step))
                    restartObservation()
                    accepted()
                } else {
                    val prepared = chat.prepare(shown.stamp, run, UUID.randomUUID().toString(), edit, choice)
                    accepted()
                    chat.start(owner, prepared)
                    submitted = prepared
                }
            } finally {
                load()
            }
        }
    }

    fun decide(review: ChatReview, accepted: ReviewAnswer, focused: () -> Boolean, done: () -> Unit) = submit {
        val visible = checkNotNull(frame)
        check(visible.ref == review.ref && visible.review == review.operation && visible.delegation == review.delegation)
        review.decide(resident, accepted, focused)
        // A decision consumes this operation. Retire its button and any
        // in-flight frame from before the decision in the same UI update.
        restartObservation()
        done()
    }

    private fun restartObservation() {
        submitted = ref?.run
        frame = null
        observation++
    }

    fun record(action: Unresolved, receipt: String, focused: () -> Boolean) = submit {
        check(unknown == action && ref == action.ref)
        action.record(resident, receipt, focused)
        restartObservation()
    }

    fun endUnconfirmedModel(action: Unresolved, focused: () -> Boolean) = submit {
        check(unknown == action && ref == action.ref)
        chat.endUnconfirmedModel(action, focused)
        restartObservation()
    }

    fun dismissIssue(shown: ReplyFrame?) {
        error = null
        val issue = shown?.issueId ?: return
        if (shown.issueDismissed || frame?.issueId != issue) return
        frame = shown.copy(issueDismissed = true)
        scope.launch {
            reports {
                updates.withLock {
                    try {
                        chat.dismissIssue(shown.ref, issue)
                    } catch (e: Exception) {
                        if (frame?.issueId == issue) frame = shown
                        throw e
                    }
                }
            }
        }
    }

    fun stop() {
        val shown = ref ?: return
        scope.launch { reports { chat.stop(shown.owner, shown.run) } }
    }

    fun newTopic(shown: ChatStamp) = submit {
        chat.newTopic(shown)
        load()
    }
    fun remove(root: Long) = submit {
        chat.forget(owner, root)
        load()
    }

    fun translate(message: AgentMessage) {
        if (translating != null) return
        val shown = stamp ?: return
        val key = message.translateKey ?: return
        val turn = turns.firstOrNull { message in it.lines } ?: return
        translating = message.id
        error = null
        scope.launch {
            try {
                reports {
                    showTranslation(turn, message, chat.translate(shown, turn, key))
                }
            } finally { translating = null }
        }
    }

    // A second screen may have opened while Rust was waiting for the provider.
    // Read only the visible turn; never dispatch another paid request.
    suspend fun followTranslation(message: AgentMessage) = reports {
        val turn = turns.firstOrNull { message in it.lines } ?: return@reports
        while (true) {
            delay(1500)
            val shown = stamp ?: return@reports
            val one = if (thread == null) chat.locate(shown, turn.seq, limit = 1).turns
                else chat.locateWork(owner, thread.id, turn.seq, limit = 1).turns
            val line = one.firstOrNull { it.seq == turn.seq && it.version == turn.version }
                ?.lines?.firstOrNull { it.id == message.id && it.content == message.content }
                ?: return@reports
            val result = line.translation ?: return@reports
            if (result.outcome != WireTranslationOutcome.Sent) {
                showTranslation(turn, message, WireTranslationUpdate(result, line.translateKey))
                return@reports
            }
        }
    }

    private suspend fun showTranslation(turn: PrivateTurn, message: AgentMessage, result: WireTranslationUpdate) {
        fun List<PrivateTurn>.translated() = map { item ->
            if (item.seq != turn.seq || item.version != turn.version) item else
            item.copy(lines = item.lines.map {
                if (it.id == message.id && it.content == message.content) it.copy(translation = result.translation, translateKey = result.translate_key) else it
            })
        }
        updates.withLock {
            older = older.translated()
            page = page?.let { it.copy(turns = it.turns.translated()) }
            work = work?.let { it.copy(turns = it.turns.translated()) }
        }
    }
    fun compact(shown: ChatStamp, job: WorkPage?, choice: CompressionPreference) = submit {
        val request = UUID.randomUUID().toString()
        if (job == null) chat.compact(shown, request, choice)
        else chat.compact(job, request, choice)
        load()
    }
    fun removeWork(shown: WireWorkHead, draft: EditorDraft, done: () -> Unit) = submit {
        draft.sending()
        chat.remove(shown)
        draft.detach()
        done()
    }
    fun choose(seen: ChatStamp, preset: ModelPreset) = submit { models.choose(seen, preset) }
    fun reasoning(seen: ChatStamp, level: ReasoningLevel) = submit { models.think(seen, level) }
    fun permissions(seen: ChatStamp, mode: ApprovalMode) = submit { models.permissions(seen, mode) }
}

internal fun Exception.chatIssue() = when ((this as? HomeFailure)?.code) {
    "stale", "conflict" -> R.string.resident_changed
    "denied" -> R.string.resident_denied
    "busy" -> R.string.resident_busy
    "missing" -> R.string.resident_missing
    "budget" -> R.string.resident_budget
    "unconfirmed" -> R.string.resident_uncertain
    else -> R.string.resident_failed
}
