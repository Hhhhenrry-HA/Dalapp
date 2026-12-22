package com.henry.dalapp.feature.chat.browser

import com.henry.dalapp.agent.ParallelToolAdmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Admission observes browser identity on the main thread without opening or reserving a page. */
internal suspend fun browserParallelAdmission(
    op: BrowserOp,
    arguments: JsonObject,
    resolveAccess: () -> BrowserAccess,
): ParallelToolAdmission? = try {
    val page = arguments.str("page")
    when {
        page != null -> if (page.isNotBlank() && op in existingPageReaders &&
            listOf("url", "source", "mode", "privateNetwork").none { it in arguments }
        ) ParallelToolAdmission("browser-page:$page") else null
        op !in independentPageReaders -> null
        else -> withContext(Dispatchers.Main.immediate) {
            // Default URLs may select the shared login profile via a remembered grant.
            if (resolveAccess().mode.native) null else ParallelToolAdmission()
        }
    }
} catch (_: IllegalArgumentException) {
    // The normal preparation path reports the invalid argument as a tool result.
    null
} catch (_: NoSuchElementException) {
    // BrowserAccess resolves unknown mode names through enum lookup.
    null
}

private val existingPageReaders = setOf(BrowserOp.READ, BrowserOp.CAPTURE, BrowserOp.EVALUATE)
private val independentPageReaders = setOf(BrowserOp.OPEN, BrowserOp.READ, BrowserOp.CAPTURE)

/** Called by preparation on main; an authorization change never promotes parallel work to native browsing. */
internal fun requireBrowserParallelAccess(access: BrowserAccess?) {
    check(access?.mode?.native != true) { "Browser access changed; request this page separately." }
}
