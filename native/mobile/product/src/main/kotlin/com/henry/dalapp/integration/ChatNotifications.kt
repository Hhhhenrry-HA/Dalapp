package com.henry.dalapp.integration

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.MainActivity
import com.henry.dalapp.MaintenanceWorker
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal const val STOP_RUN = "dalapp.chat.STOP"
private const val REPLY = "dalapp.chat.REPLY"
private const val RESULT = "text"
private const val MESSAGE = 4730
private const val ATTENTION = 4731
private const val BROADCAST_BUDGET = 7_000L

internal fun uriForRun(item: JsonObject) = Uri.Builder().scheme("dalapp-run").authority("local")
    .appendPath(item.string("run")).build()

internal fun chatLocation(address: String, thread: Long? = null): Uri =
    Uri.Builder().scheme("dalapp-chat").authority("open").appendPath(address).apply {
        if (thread != null) appendPath(thread.toString())
    }.build()

internal fun Context.openChat(link: Uri): PendingIntent = PendingIntent.getActivity(this, 0,
    Intent(this, MainActivity::class.java).setData(link), PendingIntent.FLAG_IMMUTABLE)

internal fun JsonObject.location() = chatLocation(string("address"), this["thread"]?.jsonPrimitive?.longOrNull)

internal class ChatNotifications(private val app: Application, private val resident: AndroidResident) {
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private fun permitted() = manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
    private var running = JsonArray(emptyList())
    private var checks: Set<String>? = null
    private var enabled: Boolean? = null
    private var replies = false
    private var startedFromForeground = false
    private var restricted = false

    suspend fun sync(state: JsonObject, foreground: Boolean): Boolean {
        val next = state.getValue("running").jsonArray
        if (running != next || (next.isNotEmpty() && startedFromForeground != foreground)) {
            // A long answer can finish after the initial background wake.
            // Obtain its idle deadline before releasing the foreground service.
            if (!foreground && running.isNotEmpty()) {
                val live = next.mapTo(mutableSetOf()) { it.jsonObject.getValue("run") }
                if (running.any { it.jsonObject.getValue("run") !in live }) {
                    try { MaintenanceWorker.rearm(app, resident) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        Toast.makeText(app, R.string.maintenance_schedule_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
            val service = Intent(app, ChatExecutionService::class.java)
            if (next.isEmpty()) {
                app.stopService(service)
                restricted = false
            }
            else try {
                app.startForegroundService(service.setData(next.last().jsonObject.location())
                    .putExtra("runs", next.toString()).putExtra("visible", foreground))
                restricted = false
            } catch (_: IllegalStateException) {
                if (!restricted) Toast.makeText(app, R.string.task_notifications_background, Toast.LENGTH_LONG).show()
                restricted = true
            }
            running = next
            startedFromForeground = foreground
        }
        val waiting = state.getValue("attention").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val alerts = state.flag("alerts")
        val allowReplies = state.flag("inline_reply")
        // Existing cards can outlive the process that issued them. Do not
        // dismiss results from unrelated conversations on foregrounding.
        if (checks != waiting || alerts != enabled || replies != allowReplies) {
            for (posted in manager.activeNotifications) {
                val tag = posted.tag ?: continue
                val channel = posted.notification.channelId
                val stale = when {
                    // Only the secondary cards have a tag. Android owns the
                    // current service's foreground card, even across a restart.
                    posted.id == EXECUTION_STATUS -> checks == null
                    posted.id == ATTENTION -> !alerts || tag !in waiting
                    posted.id == MESSAGE -> !alerts
                    channel == taskChannels.getValue("Attention").id -> !alerts || Uri.parse(tag).lastPathSegment.orEmpty() !in waiting
                    taskChannels.values.any { it.id == channel } -> !alerts
                    else -> false
                }
                if (stale) manager.cancel(tag, posted.id)
                else if (posted.id == MESSAGE && (checks == null || !allowReplies)) {
                    retireReply(tag, posted.notification)
                }
            }
        }
        checks = waiting
        enabled = alerts
        replies = allowReplies
        val pending = state.getValue("pending").jsonArray
        if (pending.isEmpty()) return false
        if (permitted()) {
            for (card in state.getValue("cards").jsonArray) show(card.jsonObject)
        }
        resident.read {
            command("acknowledge_notices") { put("foreground", foreground); put("handled", pending) }
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun retireReply(tag: String, card: Notification, feedback: Int? = null) {
        val actions = card.actions ?: return
        if (actions.isEmpty()) return
        // A reply ticket lives only in the session that posted it. Keep
        // the outcome and its navigation, without an unusable input box.
        for (action in actions) action.actionIntent?.cancel()
        if (permitted()) {
            val original = card.clone().apply {
                this.actions = null
                extras.remove(REPLY)
            }
            val updated = Notification.Builder.recoverBuilder(app, original).setOnlyAlertOnce(true)
            if (feedback != null) updated.setContentText(app.getString(feedback))
            manager.notify(tag, MESSAGE, updated.build())
        }
    }

    internal suspend fun receiveReply(intent: Intent, received: Long): Int {
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(RESULT)?.toString()
        val uri = checkNotNull(intent.data)
        val ticket = checkNotNull(uri.getQueryParameter(REPLY))
        val tag = checkNotNull(intent.getStringExtra("chat"))
        val notice = Json.parseToJsonElement(checkNotNull(intent.getStringExtra("notice"))).jsonObject
        check(notice.number("run") == uri.lastPathSegment?.toLongOrNull())
        fun posted() = manager.activeNotifications.firstOrNull {
            it.id == MESSAGE && it.tag == tag && it.notification.extras.getString(REPLY) == ticket &&
                it.notification.actions.orEmpty().any { action -> !action.remoteInputs.isNullOrEmpty() }
        }?.notification
        fun allowed() = assistantDeviceUnlocked(app) && permitted() &&
            manager.getNotificationChannel(chatResult.id)?.let { it.importance != NotificationManager.IMPORTANCE_NONE } == true &&
            posted() != null && SystemClock.elapsedRealtime() - received < BROADCAST_BUDGET

        val feedback = if (text.isNullOrBlank()) R.string.notification_reply_expired else try {
            // The phone can lock or the card can be dismissed while waiting
            // for the resident. Only keep the input if either check fails.
            val live = allowed()
            resident.change {
                val input: JsonObjectBuilder.() -> Unit = { put("notice", notice); put("text", text) }
                fun retain() = if (command("keep_phone_reply", input).jsonPrimitive.boolean)
                    R.string.notification_reply_retained else R.string.notification_reply_expired
                if (!live || !allowed()) return@change retain()
                val reply = try { command("phone_reply", input).jsonObject }
                catch (e: HomeFailure) {
                    if (e.code == "denied") return@change retain()
                    throw e
                }
                when {
                    reply["retained"] == JsonPrimitive(true) -> R.string.notification_reply_retained
                    reply["Admitted"] is JsonObject -> R.string.notification_reply_sent
                    else -> R.string.notification_reply_unknown
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            when (e.bindingCode()) {
                "stale", "denied", "conflict" -> R.string.notification_reply_expired
                "invalid", "busy", "missing", "budget" -> R.string.notification_reply_not_saved
                else -> R.string.notification_reply_unknown
            }
        }
        // Keep the original navigation on failure. Never replace a newer
        // answer or re-post a card the user already dismissed.
        posted()?.let { retireReply(tag, it, feedback) }
        return feedback
    }

    @SuppressLint("MissingPermission")
    private fun show(item: JsonObject) {
        val input = item.flag("input")
        val type = if (input) chatReview else chatResult
        manager.createNotificationChannel(type.channel(app))
        val link = item.location()
        val reply = item["reply"] as? JsonObject
        val title = app.getString(type.label)
        val card = Notification.Builder(app, type.id)
            .setContentTitle(item.string("name")).setSubText(title)
            .setContentText(app.getString(if (input) R.string.generation_approval_body else R.string.task_notice_local_body))
            .setSmallIcon(android.R.drawable.ic_dialog_info).setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true).setContentIntent(app.openChat(link))
        if (reply != null) {
            val ticket = UUID.randomUUID().toString()
            card.setExtras(android.os.Bundle().apply { putString(REPLY, ticket) })
            val intent = Intent(app, ChatReplyReceiver::class.java).setAction(REPLY)
                .setData(uriForRun(item).buildUpon().appendQueryParameter(REPLY, ticket).build())
                .putExtra("notice", reply.toString()).putExtra("chat", link.toString())
            val token = PendingIntent.getBroadcast(app, 0, intent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE)
            val label = app.getString(R.string.notification_reply_action)
            val action = Notification.Action.Builder(null, label, token)
                .addRemoteInput(RemoteInput.Builder(RESULT).setLabel(label).build())
                .setAllowGeneratedReplies(false)
            if (Build.VERSION.SDK_INT >= 28) action.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true)
            card.addAction(action.build())
        }
        if (input) manager.notify(item.string("run"), ATTENTION, card.build())
        else manager.notify(link.toString(), MESSAGE, card.build())
    }
}

internal val LocalPhonePending = compositionLocalOf { false }

@Composable
internal fun VisibleConversation(address: String, thread: Long? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    if (LocalPhonePending.current || state != Lifecycle.State.RESUMED || !window.isWindowFocused) return
    val context = LocalContext.current
    LaunchedEffect(address, thread) {
        withFrameNanos { }
        if (lifecycle.currentState == Lifecycle.State.RESUMED && window.isWindowFocused) {
            context.getSystemService(NotificationManager::class.java)?.cancel(chatLocation(address, thread).toString(), MESSAGE)
        }
    }
}

class ChatReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as DalappApplication
        val run = intent.data?.lastPathSegment?.toLongOrNull() ?: return
        val received = SystemClock.elapsedRealtime()
        val uncertain = if (intent.action == STOP_RUN) R.string.task_notice_failed else R.string.notification_reply_unknown
        val result = goAsync()
        CoroutineScope(Dispatchers.Main.immediate).launch {
            val release = launch {
                delay(BROADCAST_BUDGET)
                result.finish()
                Toast.makeText(app, uncertain, Toast.LENGTH_LONG).show()
            }
            try {
                val feedback = when (intent.action) {
                    STOP_RUN -> {
                        app.resident.chat.stop(checkNotNull(intent.getStringExtra("owner")), run)
                        app.tasks.refreshWork()
                        return@launch
                    }
                    REPLY -> app.tasks.receiveReply(intent, received)
                    else -> return@launch
                }
                Toast.makeText(app, feedback, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(app, uncertain, Toast.LENGTH_LONG).show()
            } finally {
                if (release.isActive) {
                    release.cancel()
                    result.finish()
                }
            }
        }
    }
}
