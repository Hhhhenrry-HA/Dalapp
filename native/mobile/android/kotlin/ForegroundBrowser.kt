package com.henry.dalapp.mobile

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Trusted, process-local caller only. The step is the dispatch that produced
 * the request, not a label, model-supplied destination, URL or owner command. */
internal data class PrivateStep(val home: String, val assistant: String, val run: Long, val operation: String)

internal enum class PageExit(val problem: Int = 0) {
    RETURNED, CLOSED, NEEDS_CHAT(R.string.panel_page_foreground), BUSY(R.string.panel_page_busy),
    EXPIRED(R.string.panel_page_expired), UNAVAILABLE(R.string.panel_page_unavailable)
}

/** Registration and release are serialized on main. Only a currently attached
 * original chat can accept a request; nothing is queued for a later window. */
internal class ForegroundBrowser {
    private val windows = mutableSetOf<ChatWindow>()

    fun attach(window: ChatWindow) { windows.add(window) }
    fun detach(window: ChatWindow) {
        windows.remove(window)
        window.visit?.end(PageExit.NEEDS_CHAT)
    }
    fun leave(page: PanelActivity) {
        windows.filter { it.phone.page === page }.forEach { it.visit?.end(PageExit.NEEDS_CHAT) }
    }

    suspend fun present(step: PrivateStep, source: String): PageExit {
        if (ModelBinding.inCallback()) return PageExit.UNAVAILABLE
        return withContext(Dispatchers.Main.immediate) {
            val window = windows.singleOrNull { it.matches(step) && it.visible() }
                ?: return@withContext PageExit.NEEDS_CHAT
            if (window.visit != null) return@withContext PageExit.BUSY
            val visit = PageVisit(window, step)
            window.problem = 0
            window.visit = visit
            try {
                val exit = withTimeoutOrNull(300_000) { visit.show(source) } ?: PageExit.EXPIRED
                if (visit.offered) window.problem = exit.problem
                exit
            } finally {
                window.visit = null
                visit.end(PageExit.CLOSED)
            }
        }
    }
}

internal class ChatWindow(val phone: Phone, val who: Contact, private val ticket: AtomicBoolean, private val run: Long) {
    var visit by mutableStateOf<PageVisit?>(null)
    var problem by mutableIntStateOf(0)
    fun matches(step: PrivateStep) = who.home == step.home && phone.home == step.home &&
        who.id == step.assistant && run == step.run

    fun visible(): Boolean {
        val page = phone.page
        val view = page.window.decorView
        return page.focused(ticket) && view.isAttachedToWindow && view.windowVisibility == View.VISIBLE &&
            view.isShown && page.preview == null && page.picking == null && page.dictation.phase == null
    }
}

/** Closing, losing the window, and explicitly giving back the page are different
 * results. No click or renderer event can complete a replacement visit. */
internal class PageVisit(private val window: ChatWindow, private val step: PrivateStep) {
    private var ended: PageExit? = null
    private val open = CompletableDeferred<Unit>()
    private val giveBack = CompletableDeferred<Unit>()
    var offered by mutableStateOf(false)
        private set
    var page by mutableStateOf<StaticPage?>(null)
        private set
    var checking by mutableStateOf(false)
        private set

    fun end(reason: PageExit) {
        require(reason != PageExit.RETURNED)
        if (ended != null) return
        ended = reason
        page?.close()
        open.complete(Unit)
        giveBack.complete(Unit)
    }

    fun view() {
        if (ended != null || !offered || !window.visible()) return
        checking = true
        open.complete(Unit)
    }

    fun returnToAssistant() {
        if (ended != null || !window.visible() || page?.visible() != true) return
        checking = true
        giveBack.complete(Unit)
    }

    private suspend fun checkStep(): PageExit? {
        ended?.let { return it }
        if (!window.visible()) return PageExit.NEEDS_CHAT
        try {
            window.phone.request("check_private_step", window.who) {
                put("run", step.run); put("step", step.operation)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: AccessExpired) { return PageExit.NEEDS_CHAT }
        catch (e: Rejected) { return if (e.code == "busy") PageExit.BUSY else PageExit.EXPIRED }
        catch (_: Exception) { return PageExit.UNAVAILABLE }
        return ended ?: if (window.visible()) null else PageExit.NEEDS_CHAT
    }

    private suspend fun awaitChoice(choice: CompletableDeferred<Unit>): PageExit? {
        while (true) {
            val clicked = withTimeoutOrNull(500) { choice.await() }
            // Check after the gesture, not just before waiting for one. Polling
            // also retires an untouched page when another view revokes access.
            checkStep()?.let { return it }
            if (clicked != null) return null
        }
    }

    suspend fun show(source: String): PageExit {
        checkStep()?.let { return it }
        val prepared = StaticPage.prepare(source) ?: return PageExit.UNAVAILABLE
        checkStep()?.let { return it }
        offered = true
        awaitChoice(open)?.let { return it }
        checking = false
        page = prepared
        awaitChoice(giveBack)?.let { return it }
        return if (prepared.visible()) PageExit.RETURNED else PageExit.UNAVAILABLE
    }
}
