package com.henry.dalapp

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import java.util.UUID

/** Runs in the current authenticated, same-origin DSH document. No cookie leaves the WebView. */
internal class RemoteTaskPort(
    private val view: WebView,
    private val root: String,
    private val notifications: TaskNotifications,
) {
    private val deviceKey = taskDeviceKey(root)
    private val events = RemoteTaskEvents()
    private val ports = view.createWebMessageChannel()
    private val local = ports[0]
    private val remote = ports[1]
    private var transferred = false
    private var closed = false

    init {
        val token = UUID.randomUUID().toString()
        val script = view.resources.openRawResource(R.raw.dsh_task_notifications).bufferedReader().use { it.readText() }
        local.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                if (closed || view.url?.substringBefore('#') != root) return
                for (change in events.receive(message.data.orEmpty())) when (change) {
                    is RemoteTaskNoticeChange.Post -> notifications.post(change.notice.target(), change.notice.kind, change.notice.eventId)
                    is RemoteTaskNoticeChange.Dismiss -> dismiss(change.notice)
                    is RemoteTaskNoticeChange.Unobserved -> notifications.forgetPendingDevice(deviceKey, change.sessionId)
                }
            }
        })
        view.evaluateJavascript(script.replace("__DALAPP_TASK_PORT__", token)) { ok ->
            if (!closed && ok == "true" && view.url?.substringBefore('#') == root) {
                view.postWebMessage(WebMessage(token, arrayOf(remote)), Uri.parse(root))
                transferred = true
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        notifications.forgetPendingDevice(deviceKey)
        if (transferred) runCatching { local.postMessage(WebMessage("stop")) } else remote.close()
        local.close()
    }

    private fun RemoteTaskNotice.target() = TaskNotificationTarget.Remote(deviceKey, sessionId)
    private fun dismiss(notice: RemoteTaskNotice) = notifications.dismiss(notice.target(), notice.kind, notice.eventId)
}
