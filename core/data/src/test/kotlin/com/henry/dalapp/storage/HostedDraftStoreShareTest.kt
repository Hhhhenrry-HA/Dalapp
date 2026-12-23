package com.henry.dalapp.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostedId
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HostedDraftStoreShareTest {
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val owner = HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString())
    private val ownDirectory get() = app.noBackupFilesDir.resolve("hosted-drafts/${owner.server}/${owner.assistant}")

    @Test fun retirementRemovesOnlyTheConfirmedOwnersDraftAttachmentsAndReceipts() = runBlocking {
        val other = HostedDraftStore(app, HostedId(UUID.randomUUID().toString(), owner.assistant))
        val store = HostedDraftStore(app, owner)
        other.save(HostedDraft("keep"))
        store.commitShare(HostedDraft(), "share", "private draft", listOf(stage("photo.jpg")))
        store.markClear(HostedClearReceipt("op", "epoch", "tail"))
        HostedDraftStore.discardRetired(app) { it == owner }
        assertFalse(ownDirectory.exists())
        assertEquals(HostedDraft(), store.load())
        assertNull(store.pendingClear())
        assertEquals("keep", other.load().text)
    }

    @Test fun shareContentsAndReceiptAreReopenedTogetherAndCannotReplayAfterSend() = runBlocking {
        val store = HostedDraftStore(app, owner)
        val before = HostedDraft(text = "original")
        store.save(before)
        val staged = stage("share.jpg")
        val committed = store.commitShare(before, "request-1", "incoming", listOf(staged))
        val reopened = HostedDraftStore(app, owner).load()
        assertEquals(committed, reopened)
        assertEquals("original\nincoming", reopened.text)
        assertEquals("image bytes", File(reopened.files.single().localPath).readText())
        assertEquals(setOf("request-1"), reopened.completedShares)
        assertEquals(reopened, store.commitShare(before, "request-1", "different", listOf(staged)))
        store.save(reopened.clearContent(), expected = reopened)
        val cleared = HostedDraftStore(app, owner).load()
        assertEquals(HostedDraft(completedShares = setOf("request-1")), cleared)
        assertEquals(cleared, cleared.appendShare("request-1", "replay", emptyList()))
    }

    @Test fun staleEditorCannotOverwriteCommittedReceiptOrRemoveItsCopy() = runBlocking {
        val editor = HostedDraftStore(app, owner)
        val other = HostedDraftStore(app, owner)
        val before = HostedDraft(text = "original")
        editor.save(before)
        val committed = other.commitShare(before, "pending", "incoming", listOf(stage("photo.jpg")), expected = before)
        val copy = File(committed.files.single().localPath)
        assertTrue(runCatching { editor.save(before.copy(text = "stale"), expected = before) }.isFailure)
        assertTrue(runCatching { editor.commitShare(before, "different", "stale", emptyList(), expected = before) }.isFailure)
        assertEquals(committed, editor.commitShare(before, "pending", "replay", emptyList(), expected = before))
        assertTrue(copy.isFile)
        val metadataEdit = committed.copy(files = listOf(committed.files.single().copy(name = "new display name")))
        editor.save(metadataEdit, expected = committed)
        assertTrue(copy.isFile)
        editor.save(metadataEdit.clearContent(), expected = metadataEdit)
        assertFalse(copy.exists()) // Not dependent on a later load/sweep.
        assertEquals(metadataEdit.clearContent(), other.committedShare("pending"))
    }

    @Test fun failureAfterPromotingOneCopyDoesNotSaveAnyPartOfTheShare() = runBlocking {
        val store = HostedDraftStore(app, owner)
        val before = HostedDraft(text = "untouched")
        store.save(before)
        val first = stage("first.jpg")
        val absent = stage("absent.jpg").also { check(File(it.localPath).delete()) }
        val failure = runCatching { store.commitShare(before, "request-2", "incoming", listOf(first, absent)) }
        assertTrue(failure.isFailure)
        assertTrue(ownDirectory.resolve("files").listFiles().orEmpty().isEmpty())
        assertEquals(before, HostedDraftStore(app, owner).load())
        assertEquals(setOf("request-2"), store.commitShare(before, "request-2", "incoming", emptyList()).completedShares)
    }

    @Test fun inboxReadNeverReclaimsStagedFilesAndSeesCommitsByAnotherStore() = runBlocking {
        val editor = HostedDraftStore(app, owner)
        val observer = HostedDraftStore(app, owner)
        val draft = HostedDraft(text = "before")
        editor.save(draft)
        val staged = stage("pending.jpg")
        assertEquals(InboxDraft("before", false), observer.observeInboxDraft().first())
        assertTrue(File(staged.localPath).exists())

        withTimeout(10_000) {
            val subscribed = CompletableDeferred<Unit>()
            val delivery = launch {
                observer.observeInboxDraft().onEach { subscribed.complete(Unit) }
                    .first { it == InboxDraft("before\nsecond line", true) }
            }
            subscribed.await()
            editor.commitShare(draft, "pending-share", "second line", listOf(staged))
            delivery.join()
        }
        val committed = checkNotNull(editor.committedShare("pending-share"))
        editor.save(committed.clearContent(), expected = committed)
        assertNull(observer.observeInboxDraft().first())
    }

    @Test fun pendingClearReopensWithItsExactReceiptAddressWithoutTouchingDrafts() = runBlocking {
        val store = HostedDraftStore(app, owner)
        val draft = HostedDraft(text = "unsent text", completedShares = setOf("saved-share"))
        store.save(draft)
        val clear = HostedClearReceipt(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "last-message")
        store.markClear(clear)

        val reopened = HostedDraftStore(app, owner)
        assertEquals(clear, reopened.pendingClear())
        assertNull(HostedDraftStore(app, owner.copy(assistant = UUID.randomUUID().toString())).pendingClear())
        assertEquals(draft, reopened.load())
        assertTrue(runCatching { reopened.resolveClear("another operation") }.isFailure)
        assertEquals(clear, reopened.pendingClear())
        reopened.resolveClear(clear.operation)
        assertNull(HostedDraftStore(app, owner).pendingClear())
        assertEquals(draft, HostedDraftStore(app, owner).load())
    }

    private fun stage(name: String): MessageAttachment {
        check(ownDirectory.isDirectory || ownDirectory.mkdirs())
        val dir = Files.createTempDirectory(ownDirectory.toPath(), "share-stage-").toFile()
        val file = dir.resolve(name).apply { writeText("image bytes") }
        return MessageAttachment(name = name, mimeType = "image/jpeg", localPath = file.absolutePath, sizeBytes = file.length())
    }
}
