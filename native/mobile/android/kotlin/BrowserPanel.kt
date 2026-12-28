package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable internal fun rememberChatWindow(phone: Phone, who: Contact, run: Long?): ChatWindow? {
    val ticket = phone.page.windowTicket ?: return null
    if (run == null) return null
    val window = remember(phone, who, ticket, run) { ChatWindow(phone, who, ticket, run) }
    DisposableEffect(window) {
        val browser = phone.page.app.browser
        browser.attach(window)
        onDispose { browser.detach(window) }
    }
    return window
}

@Composable internal fun PageOffer(visit: PageVisit, who: Contact) {
    BackHandler { visit.end(PageExit.CLOSED) }
    Text(stringResource(R.string.panel_page_offer, who.name))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(modifier = Modifier.action(PanelAction.SKIP_PAGE), onClick = { visit.end(PageExit.CLOSED) }) {
            Text(stringResource(R.string.panel_page_skip))
        }
        Button(modifier = Modifier.action(PanelAction.OPEN_PAGE), enabled = !visit.checking, onClick = visit::view) {
            Text(stringResource(R.string.panel_page_open))
        }
    }
}

@Composable internal fun ColumnScope.BrowserPanel(who: Contact, visit: PageVisit, page: StaticPage) {
    BackHandler { visit.end(PageExit.CLOSED) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.panel_page_title, who.name), modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium, maxLines = 1)
        TextButton(modifier = Modifier.action(PanelAction.CLOSE_PAGE), onClick = { visit.end(PageExit.CLOSED) }) {
            Text(stringResource(R.string.panel_page_close))
        }
    }
    Text(stringResource(R.string.panel_page_note), style = MaterialTheme.typography.bodyMedium)
    LaunchedEffect(page, page.failed, page.committed) {
        if (page.failed) visit.end(PageExit.UNAVAILABLE)
        else if (!page.committed) {
            // Use the window's main looper for this deadline, not the Compose effect dispatcher's fallback timer.
            withContext(Dispatchers.Main.immediate) { delay(10_000) }
            if (!page.committed) visit.end(PageExit.UNAVAILABLE)
        }
    }
    if (!page.committed || visit.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
    with(page) { Content() }
    Button(modifier = Modifier.fillMaxWidth().action(PanelAction.RETURN_PAGE),
        enabled = page.committed && !page.failed && !visit.checking, onClick = visit::returnToAssistant) {
        Text(stringResource(R.string.panel_page_return))
    }
}
