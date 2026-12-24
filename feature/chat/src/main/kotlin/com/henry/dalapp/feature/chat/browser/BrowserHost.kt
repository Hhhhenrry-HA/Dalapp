package com.henry.dalapp.feature.chat.browser

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Main-thread page ownership. The shared browser identity never owns a view or an Activity. */
internal object BrowserHost {
    private val runs = mutableMapOf<String, BrowserRun>()
    private val pages = mutableStateListOf<BrowserPage>()
    private val tabs = BrowserTabs(pages, ::dispose)
    private val windows = mutableMapOf<BrowserChat, BrowserViewport>()
    var loginSaved by mutableStateOf(true)
        private set

    fun supported(): Boolean = BrowserProfiles.supported()

    fun initialize(context: Context) {
        mainThread()
        BrowserProfiles.initialize(context)
        loginSaved = BrowserProfiles.identity.enabled
    }

    fun applicationContext(chat: BrowserChat): Context? {
        mainThread()
        return windows[chat]?.context?.applicationContext
    }

    fun page(owner: String, runId: String, id: String): RenderedPage {
        mainThread()
        return checkNotNull(tabs.find(owner, runId, id)?.rendered?.takeIf { alive(it.view) }) { BrowserCopy.closed }
    }

    fun create(owner: String, runId: String, chat: BrowserChat, width: Int, height: Int, access: BrowserAccess): RenderedPage {
        mainThread()
        require(owner.isNotBlank() && runId.isNotBlank() && width > 0 && height > 0)
        check(supported() && (access.mode == BrowserMode.OFFLINE || com.henry.dalapp.network.NetworkRoute.webReady.value)) {
            BrowserCopy.unavailable
        }
        check(!access.mode.native || BrowserProfiles.deletingSite == null) { BrowserCopy.clearing }
        check((access.restrictedOrigin != null) == (access.mode == BrowserMode.INTERACTIVE && BrowserProfiles.identity.enabled)) {
            BrowserCopy.changedAccess
        }
        val attached = windows[chat]?.takeIf { it.isAttachedToWindow && it.windowVisibility == View.VISIBLE }
            ?: error(BrowserCopy.noWindow)
        val run = runs.getOrPut(runId) { BrowserRun(owner, chat) }
        check(run.owner == owner && run.chat == chat)
        require(pages.count { it.runId == runId } < MAX_PAGES) { "Close an unused page first" }
        val profile = run.profile(access.mode, BrowserProfiles.identity, BrowserProfiles::freshName)
        val view = WebView(attached.context)
        try {
            BrowserProfiles.assign(view, profile)
            view.isSaveEnabled = false
            view.isSaveFromParentEnabled = false
            val rendered = RenderedPage(view, access)
            val page = BrowserPage(run, runId, width, height, rendered)
            tabs.add(page)
            attached.append(page)
            return rendered
        } catch (e: Throwable) {
            releaseBrowserResource("create") {
                if (pages.any { it.view === view }) close(view) else view.destroy()
            }
            throw e
        }
    }

    fun alive(view: WebView): Boolean {
        mainThread()
        return pages.any { it.view === view && !it.closed } && view.isAttachedToWindow
    }

    fun isManual(view: WebView): Boolean = alive(view) && pages.any { it.view === view && it.human && it.shown }

    fun chooseUpload(view: WebView, callback: ValueCallback<Array<Uri>>): Boolean {
        if (!isManual(view) || view.windowVisibility != View.VISIBLE || !view.hasWindowFocus()) return false
        val page = lookup(view)
        return windows[page.chat]?.uploads?.begin(page, callback) == true
    }

    fun close(view: WebView, rendererGone: Boolean = false) {
        mainThread()
        val page = pages.firstOrNull { it.view === view } ?: return
        page.rendererGone = rendererGone
        tabs.close(page)
    }

    private fun dispose(page: BrowserPage) {
        val view = page.view
        val container = windows[page.chat] ?: view.parent as? BrowserViewport
        page.closed = true
        page.shown = false
        page.human = false
        // The tab has already left the live index. A failing callback must not strand the view or its callers.
        releaseBrowserResource("operation") { page.operation?.cancel() }
        releaseBrowserResource("control") { page.resume(Exit.Closed) }
        releaseBrowserResource("picker") { container?.uploads?.cancel(page) }
        releaseBrowserResource("network") { page.rendered.close() }
        if (!page.rendererGone) {
            releaseBrowserResource("block network") { view.settings.blockNetworkLoads = true }
            releaseBrowserResource("stop") { view.stopLoading() }
        }
        releaseBrowserResource("detach") { container?.discard(page) }
        releaseBrowserResource("destroy") { view.destroy() }
    }

    fun retireNetworkPages() {
        mainThread()
        tabs.closeAll { !it.local }
    }

    fun closeRunPages(owner: String, runId: String) {
        mainThread()
        tabs.closeAll { it.owner == owner && it.runId == runId }
    }

    fun finish(runId: String) {
        mainThread()
        val run = runs.remove(runId) ?: return
        try { closeRunPages(run.owner, runId) }
        finally {
            run.release().forEach { name -> releaseBrowserResource("profile") { BrowserProfiles.retire(name) } }
        }
    }

    suspend fun handoff(view: WebView): Exit.Returned {
        mainThread()
        currentCoroutineContext().ensureActive()
        val page = lookup(view)
        check(page.interactive) { BrowserCopy.localOnly }
        check(page.control == null) { BrowserCopy.handoffPending }
        val blockedBefore = page.rendered.blockedNavigations
        val wait = CompletableDeferred<Exit>()
        page.control = wait
        try {
            return when (val exit = wait.await()) {
                is Exit.Returned -> exit
                Exit.Declined -> error(BrowserCopy.handoffDeclined)
                Exit.Closed -> error(if (page.rendered.blockedNavigations != blockedBefore) BrowserCopy.changedSite else BrowserCopy.closed)
            }
        } finally {
            // A timeout while the user is signing in must not hand the form back to the model.
            if (page.control === wait) {
                if (page.human) close(view) else returnControl(page, Exit.Declined)
            }
        }
    }

    suspend fun awaitControl(view: WebView) {
        mainThread()
        val page = lookup(view)
        while (true) {
            currentCoroutineContext().ensureActive()
            check(!page.closed) { BrowserCopy.closed }
            val wait = page.control ?: return
            wait.await()
        }
    }

    suspend fun <T> controlled(view: WebView, block: suspend () -> T): T {
        mainThread()
        val page = lookup(view)
        return page.operations.withLock {
            awaitControl(view)
            page.working = true
            val blockedBefore = page.rendered.blockedNavigations
            try {
                coroutineScope {
                    page.operation = currentCoroutineContext()[Job]
                    block().also { check(page.rendered.blockedNavigations == blockedBefore) { BrowserCopy.changedSite } }
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (page.closed) error(if (page.rendered.blockedNavigations != blockedBefore) BrowserCopy.changedSite else BrowserCopy.closed)
                throw cancelled
            } finally {
                page.operation = null
                page.working = false
            }
        }
    }

    private fun finishRuns(matches: (BrowserRun) -> Boolean) {
        runs.filterValues(matches).keys.toList().forEach { id -> releaseBrowserResource("run") { finish(id) } }
    }

    fun forget(owner: String) {
        mainThread()
        finishRuns { it.owner == owner }
        BrowserProfiles.revoke { it.assistant == owner }
    }

    fun mount(target: BrowserViewport) {
        mainThread()
        windows[target.chat]?.takeUnless { it === target }?.let(::unmount)
        initialize(target.context)
        windows[target.chat] = target
    }

    fun unmount(target: BrowserViewport) {
        mainThread()
        if (windows[target.chat] !== target) return
        windows.remove(target.chat)
        finishRuns { it.chat == target.chat }
    }

    fun pages(chat: BrowserChat): List<BrowserPage> = pages.filter { it.chat == chat }
    fun shown(chat: BrowserChat): BrowserPage? = pages.firstOrNull { it.chat == chat && it.shown }

    fun show(page: BrowserPage) {
        if (page.closed || windows[page.chat] == null) return
        val current = shown(page.chat)
        if (current === page || current?.human == true) return
        current?.let(::hide)
        page.shown = true
    }

    fun hide(page: BrowserPage) {
        if (page.human) close(page.view) else page.shown = false
    }

    fun take(page: BrowserPage) {
        if (!page.interactive || page.closed || !page.shown || page.human || page.working) return
        if (page.control == null) page.control = CompletableDeferred()
        page.rendered.target.takeControl(page.rendered.blockedNavigations)
        page.human = true
        windows[page.chat]?.update(page)
    }

    fun giveBack(page: BrowserPage) {
        if (!page.human) return
        val exit = page.rendered.target.returnControl(page.rendered.blockedNavigations)
        returnControl(page, exit)
    }
    fun decline(page: BrowserPage) {
        if (!page.human) returnControl(page, Exit.Declined)
    }

    fun setSaving(save: Boolean) {
        if (save != loginSaved) reviseLogin(save, clearAnonymous = false)
    }

    fun clearLogin() = reviseLogin(loginSaved, clearAnonymous = true)

    private fun reviseLogin(save: Boolean, clearAnonymous: Boolean) {
        mainThread()
        check(BrowserProfiles.deletingSite == null)
        val previous = BrowserProfiles.identity.reset(keep = save)
        loginSaved = save
        tabs.closeAll { !it.local && (clearAnonymous || it.interactive) }
        runs.values.toList().forEach { run ->
            run.release { it == BrowserRun.Partition.PRIVATE || (clearAnonymous && it == BrowserRun.Partition.PUBLIC) }
                .forEach(BrowserProfiles::retire)
        }
        previous?.let(BrowserProfiles::retire)
    }

    fun clearSite(site: String) {
        mainThread()
        tabs.closeAll { it.rendered.access.mode == BrowserMode.INTERACTIVE }
        BrowserProfiles.eraseSite(site)
    }

    fun revoke(grant: SiteGrant) {
        mainThread()
        BrowserProfiles.revoke { it == grant }
        tabs.closeAll { it.rendered.access.grant == grant }
    }

    private fun returnControl(page: BrowserPage, exit: Exit) {
        page.human = false
        page.shown = false
        val window = windows[page.chat]
        releaseBrowserResource("picker") { window?.uploads?.cancel(page) }
        try { window?.update(shown(page.chat)) } finally { page.resume(exit) }
    }

    private fun lookup(view: WebView): BrowserPage = pages.firstOrNull { it.view === view } ?: error(BrowserCopy.closed)
    private fun mainThread() = check(Looper.myLooper() == Looper.getMainLooper())
}

fun initializeAssistantBrowser(context: Context) = BrowserHost.initialize(context)

/** Call on Main before changing the active proxy. Offline charts do not own network connections. */
fun retireNetworkPages() = BrowserHost.retireNetworkPages()

internal sealed interface Exit {
    data class Returned(val crossSiteNavigationBlocked: Boolean) : Exit
    data object Declined : Exit
    data object Closed : Exit
}

internal class BrowserPage(
    run: BrowserRun,
    override val runId: String,
    val width: Int,
    val height: Int,
    val rendered: RenderedPage,
) : BrowserTabs.Tab {
    override val owner = run.owner
    val chat = run.chat
    override val id get() = rendered.id
    val view get() = rendered.view
    val local get() = rendered.access.mode == BrowserMode.OFFLINE
    val interactive get() = rendered.access.mode.native
    val operations = Mutex()
    var operation: Job? = null
    var shown by mutableStateOf(false)
    var working by mutableStateOf(false)
    var control by mutableStateOf<CompletableDeferred<Exit>?>(null)
    var human by mutableStateOf(false)
    var closed = false
    var rendererGone = false

    fun resume(exit: Exit) {
        val wait = control
        control = null
        wait?.complete(exit)
    }
}
