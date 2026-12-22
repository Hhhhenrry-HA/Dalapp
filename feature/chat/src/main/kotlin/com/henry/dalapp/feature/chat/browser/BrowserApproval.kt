package com.henry.dalapp.feature.chat.browser

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.feature.chat.R
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val BrowserOp.label get() = when (this) {
    BrowserOp.OPEN -> R.string.tool_browser_open
    BrowserOp.CAPTURE -> R.string.tool_browser_capture
    BrowserOp.READ -> R.string.tool_browser_read
    BrowserOp.ACT -> R.string.tool_browser_act
    BrowserOp.EVALUATE -> R.string.tool_browser_evaluate
    BrowserOp.FILES -> R.string.tool_browser_files
    BrowserOp.CLOSE -> R.string.tool_browser_close
}

internal fun rememberBrowserSite(owner: String, call: com.henry.dalapp.agent.ToolCall, preview: JsonObject) {
    check(BrowserOp.named(call.name) in setOf(BrowserOp.OPEN, BrowserOp.READ, BrowserOp.CAPTURE))
    check(preview["generation"] == JsonPrimitive(BrowserProfiles.generation)) { BrowserCopy.changedAccess }
    val args = kotlinx.serialization.json.Json.parseToJsonElement(call.argumentsJson) as JsonObject
    val access = BrowserAccess.resolve(owner, args, BrowserHost.loginSaved) { false }
    val grant = checkNotNull(access.grant)
    check(grant.origin == preview.str("rememberOrigin"))
    BrowserProfiles.remember(grant)
}

@Composable
internal fun browserApproval(args: JsonObject?, preview: JsonObject): String {
    fun arg(key: String) = (args?.get(key) as? JsonPrimitive)?.content
    val action = arg("action")
    if (preview["interactive"] == JsonPrimitive(true)) {
        return listOfNotNull(
            preview.str("address"),
            preview.str("sharedOrigin")?.let { stringResource(R.string.browser_confirm_network, it) }
                ?: stringResource(R.string.browser_confirm_incognito),
            stringResource(if (preview["privateNetwork"] == JsonPrimitive(true)) R.string.browser_confirm_private
                else R.string.browser_confirm_native),
            preview.str("rememberOrigin")?.let { stringResource(R.string.browser_confirm_remember, it) },
        ).joinToString("\n\n")
    }
    val notice = when {
        action == "upload" -> R.string.browser_confirm_upload
        action == "download" -> R.string.browser_confirm_download
        else -> R.string.browser_confirm_act
    }
    val verb = when (action) {
        "click" -> R.string.browser_action_click
        "input" -> R.string.browser_action_input
        "select" -> R.string.browser_action_select
        "key" -> R.string.browser_action_key
        "scroll" -> R.string.browser_action_scroll
        "hover" -> R.string.browser_action_hover
        "drag" -> R.string.browser_action_drag
        "wait" -> R.string.browser_action_wait
        "handoff" -> R.string.browser_action_handoff
        "back" -> R.string.browser_action_back
        "forward" -> R.string.browser_action_forward
        "reload" -> R.string.browser_action_reload
        else -> null
    }
    return listOfNotNull(stringResource(notice), preview.str("address"), verb?.let { stringResource(it) },
        arg("selector"), arg("target"), arg("text"), arg("key"), arg("value")).joinToString("\n")
}
