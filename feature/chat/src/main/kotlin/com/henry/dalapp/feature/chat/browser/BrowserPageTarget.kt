package com.henry.dalapp.feature.chat.browser

/** Main-thread state. The complete live URL is held only in the prepared action, not its preview. */
internal class BrowserPageTarget(private val page: String) {
    var revision = 0L
        private set
    private var controlGeneration = 0L
    private var blockedAtTake: Long? = null

    fun navigated() { revision++ }

    fun takeControl(blockedNavigations: Long) {
        controlGeneration++
        blockedAtTake = blockedNavigations
    }

    fun returnControl(blockedNavigations: Long): Exit.Returned {
        val before = checkNotNull(blockedAtTake)
        blockedAtTake = null
        controlGeneration++
        return Exit.Returned(crossSiteNavigationBlocked = blockedNavigations != before)
    }

    fun approval(url: String?) = Approval(page, revision, controlGeneration, url)

    // Deliberately not a data class: its full URL must not appear in diagnostics or tool results.
    class Approval(
        private val page: String,
        private val revision: Long,
        private val controlGeneration: Long,
        private val url: String?,
    ) {
        fun checkCurrent(current: Approval) {
            check(page == current.page && revision == current.revision &&
                controlGeneration == current.controlGeneration && url == current.url) { BrowserCopy.staleApproval }
        }
    }
}

internal fun browserDisplayAddress(url: String?) = url.orEmpty().substringBefore('#').substringBefore('?').take(2048)
