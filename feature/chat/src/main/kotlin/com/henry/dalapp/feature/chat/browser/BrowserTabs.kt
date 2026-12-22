package com.henry.dalapp.feature.chat.browser

/** Sole live-page index. No state is written to a Bundle, the chat or the browser profile. */
internal class BrowserTabs<T : BrowserTabs.Tab>(private val live: MutableList<T>, private val dispose: (T) -> Unit) {
    interface Tab {
        val id: String
        val owner: String
        val runId: String
    }

    fun add(tab: T) {
        require(live.none { it.id == tab.id })
        live.add(tab)
    }

    fun find(owner: String, runId: String, id: String) = live.firstOrNull {
        it.runId == runId && it.owner == owner && it.id == id
    }

    fun close(tab: T) {
        if (live.remove(tab)) dispose(tab)
    }

    fun closeAll(matches: (T) -> Boolean) {
        // Detach callbacks can re-enter this index. Invalidate before disposing, exactly once.
        var failure: RuntimeException? = null
        for (page in live.filter(matches)) {
            try { close(page) } catch (e: RuntimeException) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }
}
