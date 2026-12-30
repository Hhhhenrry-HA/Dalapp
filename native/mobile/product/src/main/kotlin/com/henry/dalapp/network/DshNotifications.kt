package com.henry.dalapp.network

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.MainActivity
import com.henry.dalapp.OPEN_DSH
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

private const val REMOTE_CARD = 4760

@SuppressLint("MissingPermission")
private fun DalappApplication.present(device: String, name: String, result: JsonObject) {
    val manager = checkNotNull(getSystemService(NotificationManager::class.java))
    for (action in result.getValue("actions").jsonArray) {
        val entry = action.jsonObject
        val tag = entry.string("tag")
        val kind = entry.string("kind")
        val label = when (kind) {
            "dismiss" -> { manager.cancel(tag, REMOTE_CARD); continue }
            "attention" -> R.string.task_notice_input
            "error" -> R.string.task_notice_remote_error
            "ended" -> R.string.task_notice_remote_ended
            else -> error("notice")
        }
        if (tasks.visible || !manager.areNotificationsEnabled()) continue
        val channel = "dsh.$kind"
        manager.createNotificationChannel(NotificationChannel(channel, getString(label), NotificationManager.IMPORTANCE_DEFAULT))
        val link = Uri.Builder().scheme("dalapp-dsh").authority("open").appendPath(device).build()
        val launch = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(OPEN_DSH).setData(link), PendingIntent.FLAG_IMMUTABLE)
        val card = Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(name).setContentText(getString(label))
            .setVisibility(Notification.VISIBILITY_SECRET).setContentIntent(launch)
            .setAutoCancel(true).setOnlyAlertOnce(kind == "attention")
        manager.notify(tag, REMOTE_CARD, card.build())
    }
}

// The official observer script stays in the logged-in document. Only its
// status packets cross this one-use, origin-bound WebMessagePort.
@Composable
internal fun DshNotifications(resident: AndroidResident, root: String, name: String, document: WebView) {
    val owner = LocalLifecycleOwner.current
    val title by rememberUpdatedState(name)
    val app = document.context.applicationContext as DalappApplication
    LaunchedEffect(document, root) {
        val watch = UUID.randomUUID().toString()
        var requested = false
        var device: String? = null
        try {
            if (!resident.read { command("phone_controls").jsonObject.flag("alerts") }) return@LaunchedEffect
            val script = withContext(Dispatchers.IO) {
                app.resources.openRawResource(R.raw.dsh_task_notifications).bufferedReader().use { it.readText() }
            }
            requested = true
            val key = resident.dsh("watch") { put("root", root); put("watch", watch) }.string("device")
            device = key
            if (document.url?.substringBefore('#') != root) return@LaunchedEffect
            val ports = document.createWebMessageChannel()
            val packets = Channel<String?>(512)
            var transferred = false
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_START) {
                    if (packets.trySend(null).isFailure) packets.close(IllegalStateException())
                }
            }
            try {
                owner.lifecycle.addObserver(observer)
                ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        if (!isActive || document.url?.substringBefore('#') != root) return
                        val data = message.data ?: return
                        if (data.length > 4096 || packets.trySend(data).isFailure) packets.close(IllegalStateException())
                    }
                })
                document.evaluateJavascript(script.replace("__DALAPP_TASK_PORT__", watch)) { ok ->
                    if (isActive && ok == "true" && document.url?.substringBefore('#') == root) {
                        document.postWebMessage(WebMessage(watch, arrayOf(ports[1])), Uri.parse(root))
                        transferred = true
                    } else packets.close()
                }
                for (packet in packets) {
                    if (packet == null) yield()
                    val foreground = app.tasks.visible
                    val actions = resident.dsh("event") {
                        put("watch", watch)
                        put("foreground", foreground)
                        if (packet != null) put("packet", packet)
                    }
                    app.present(key, title, actions)
                }
            } finally {
                owner.lifecycle.removeObserver(observer)
                packets.cancel()
                try {
                    if (transferred) ports[0].postMessage(WebMessage("stop")) else ports[1].close()
                } finally { ports[0].close() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Toast.makeText(app, R.string.dsh_observe_failed, Toast.LENGTH_LONG).show() }
        finally {
            if (requested) withContext(NonCancellable) {
                try {
                    val actions = resident.dsh("detach") { put("watch", watch) }
                    device?.let { app.present(it, title, actions) }
                } catch (_: Exception) { Toast.makeText(app, R.string.dsh_observe_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }
}
