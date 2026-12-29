package com.henry.dalapp.feature.chat

import com.henry.dalapp.storage.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The app owns editor lifetime. Only an exact committed record may consume a send. */
internal class PhoneOutbox(private val repo: DalappRepository) {
    private val views = mutableMapOf<String, SendingTray>()
    fun tray(owner: String) = views.getOrPut(owner) { SendingTray(owner, repo.mail) }

    private suspend fun detach(owner: String, letter: Letter, work: WorkThread?) {
        if (work == null) repo.detachLetter(owner, letter.message)
        else {
            val draft = repo.jobs.editor(work)
            if (draft.text.trim() == letter.message.content && draft.files == letter.message.attachments)
                repo.jobs.edit(work, LocalDraft(work.id, "", emptyList()))
        }
    }

    suspend fun insert(turn: ChatRun, draft: ChatDraft, letter: Letter) = withContext(NonCancellable) {
        val view = tray(turn.id)
        val saved = view.save(letter) { detach(turn.id, letter, turn.work) }
        draft.saved()
        try {
            val handle = checkNotNull(turn.handle)
            handle.offer(saved, letter.later)
        } catch (failure: Exception) {
            if (view[saved.id] == saved) view.move(saved, MailEvent.FAILED)
            throw failure
        }
    }

    suspend fun open(turn: ChatRun, received: (com.henry.dalapp.agent.AgentMessage) -> Unit): TurnHandle {
        val view = tray(turn.id)
        val handle = repo.turns.bind(turn.assistantId, turn.id, turn.runId) { id ->
            withContext(NonCancellable) {
                val item = checkNotNull(view[id])
                check(item.letter.during == turn.runId)
                val dispatch = view.move(item, MailEvent.DISPATCH)
                val input = item.letter.message
                if (turn.work == null) repo.addInput(turn.id, input) else repo.jobs.input(turn.work, input)
                view.release(view.move(dispatch, MailEvent.ACCEPTED), keepBubble = true)
                received(input)
                input
            }
        }
        handle.open()
        turn.handle = handle
        turn.acceptsInput.value = true
        return handle
    }

    suspend fun close(turn: ChatRun) = withContext(NonCancellable) {
        val handle = turn.handle ?: return@withContext
        turn.acceptsInput.value = false
        turn.handle = null
        handle.close()
        val view = tray(turn.id)
        for (row in view.items) if (row.letter.during == turn.runId &&
            row.state in setOf(Delivery.CHECKING, Delivery.READY)) settle(row, work = turn.work)
    }

    suspend fun restore(owner: String, work: WorkThread? = null) {
        val view = tray(owner)
        view.restore()
        for (row in view.items) {
            val current = if (row.state == Delivery.DETACHING) view.finishDetach(row) {
                detach(owner, row.letter, work)
            } else row
            settle(current, restoring = true, work = work)
        }
    }

    suspend fun capture(draft: ChatDraft, letter: Letter, retry: SentLetter?): SentLetter {
        val owner = checkNotNull(draft.owner)
        val view = tray(owner)
        val ready = if (retry == null) view.save(letter) {
            repo.detachLetter(owner, letter.message)
        } else view.move(retry, MailEvent.RETRY)
        if (retry == null) draft.saved()
        draft.saving = false
        return view.move(ready, MailEvent.DISPATCH)
    }

    suspend fun settle(item: SentLetter, restoring: Boolean = false, work: WorkThread? = null) = withContext(NonCancellable) {
        val view = tray(item.address)
        val sent = view[item.id] ?: return@withContext
        when (sent.state) {
            Delivery.CHECKING -> if (if (work == null) repo.hasReceived(sent.address, sent.id)
                else repo.jobs.received(work, sent.id)) {
                view.release(view.move(sent, MailEvent.ACCEPTED), keepBubble = !restoring)
            } else view.move(sent, MailEvent.FAILED)
            Delivery.READY -> view.move(sent, MailEvent.FAILED)
            Delivery.ACCEPTED -> view.release(sent)
            Delivery.DETACHING, Delivery.FAILED -> Unit
        }
    }

    suspend fun discard(item: SentLetter) {
        tray(item.address).release(item)
        for (file in item.letter.message.attachments) repo.discardUnreferencedDraftFile(file)
    }

    fun forgetWork(id: String) { views.remove(id) }

    suspend fun retire(owner: String) {
        val view = tray(owner)
        val removed = view.items
        view.retire()
        views.remove(owner)
        for (item in removed) for (file in item.letter.message.attachments) repo.discardUnreferencedDraftFile(file)
    }
}
