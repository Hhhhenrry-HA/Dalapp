package com.henry.dalapp.mobile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** No incoming extras, target, URI, saved chat or launch action is ever interpreted as an owner request. */
class PanelActivity : ComponentActivity() {
    internal val app get() = application as MobileApplication
    internal var picking: CompletableDeferred<*>? = null
    internal var windowTicket by mutableStateOf<AtomicBoolean?>(null)
        private set
    internal val foreground get() = windowTicket != null
    internal val reader = PanelReader(this)
    internal val dictation = PanelDictation(this)
    internal var preview by mutableStateOf<ReviewPreview?>(null)
        private set

    internal fun showPreview(review: PanelReview) {
        if (preview == null && review.canPreview(this)) preview = ReviewPreview(review.ref)
    }
    internal fun closePreview(current: ReviewPreview) {
        if (preview !== current) return
        preview = null
        current.close()
    }

    internal fun focused(window: AtomicBoolean) = try {
        ticket() === window && hasWindowFocus()
    } catch (_: AccessExpired) { false }

    private fun stopForegroundActions() {
        app.browser.leave(this)
        preview?.let(::closePreview)
        reader.stop()
        dictation.cancel()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) stopForegroundActions()
        super.onWindowFocusChanged(hasFocus)
    }

    private fun leaveWindow() {
        windowTicket?.set(false)
        windowTicket = null
        stopForegroundActions()
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            leaveWindow()
            picking?.cancel()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Never let a launcher's extras become saved state or default view-model arguments.
        setIntent(Intent(this, PanelActivity::class.java))
        super.onCreate(null) // do not recover a ticket or draft from an old window
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!NotificationReply.unlocked(this)) return finish()
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xffa8c1e3),
                surface = Color(0xff201d19), onSurface = Color(0xfff3eee7))
            else lightColorScheme(primary = Color(0xff285ea8), surface = Color(0xfffaf7f2),
                onSurface = Color(0xff2b2622), surfaceContainerLow = Color(0xfff5f1ea))
            MaterialTheme(colorScheme = colors) { HomePanel(this) }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!NotificationReply.unlocked(this)) return finish()
        if (!watching) {
            // A camera or picker can cover and stop this Activity. Keep watching
            // for lock until its result has been retired or the window is gone.
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            watching = true
        }
    }
    private var watching = false
    override fun onResume() {
        super.onResume()
        if (!NotificationReply.unlocked(this)) return finish()
        windowTicket = AtomicBoolean(true)
    }
    override fun onPause() {
        leaveWindow()
        super.onPause()
    }
    override fun onStop() {
        if (picking == null) finish()
        super.onStop()
    }
    override fun onDestroy() {
        picking?.cancel()
        if (watching) unregisterReceiver(screenOff)
        super.onDestroy()
    }
    internal fun ticket(): AtomicBoolean {
        val current = windowTicket
        if (current == null || !current.get() || isFinishing || !NotificationReply.unlocked(this)) throw AccessExpired()
        return current
    }
}

// Stable UI action identifiers. Never include a conversation, operation or file name in a tag.
internal enum class PanelAction {
    OPEN, CONTACT, REVIEW_NEEDED, DICTATE, SEND, REVIEW, PREVIEW_HTML, CLOSE_PREVIEW, DECLINE, APPROVE_WRITE, READ,
    OPEN_PAGE, SKIP_PAGE, CLOSE_PAGE, RETURN_PAGE, STOP_WORK, REVOKE_FORWARD, CONFIRM_REVOKE,
    RECOVERY, CONFIRM_RECOVERY, APPROVE_REPLY, OPEN_REPLY, REPLY_FILE, SAVE_REPLY,
    WORK_FILES, WRITTEN_FILES, WRITTEN_VERSION, PROJECT, FILE_NAME, CAMERA, PHOTO_PREVIEW, SAVE_COPY, DISCARD_COPY,
    COMPRESS, CONFIRM_COMPRESS,
    SERVICES, SERVICE_NAME, SERVICE_ADDRESS, SERVICE_MODELS, DISCOVER_MODELS, SAVE_SERVICE, CHOOSE_MODEL,
}
internal fun Modifier.action(id: PanelAction) = testTag(id.name)

internal class AccessExpired : IllegalStateException()
internal class Rejected(val code: String) : Exception()
internal data class Contact(val home: String, val id: String, val name: String, val last: Long?,
    val reviewNeeded: Boolean = false) {
    fun address() = JSONObject().put("home", home).put("assistant", id)
}
internal fun JSONArray.objects() = List(length(), ::getJSONObject)

/** Scope and model choices are projections of this home, not a second Android directory. */
internal class Phone(val page: PanelActivity, val home: String) {
    companion object {
        suspend fun open(page: PanelActivity, create: Boolean): Phone {
            val ticket = page.ticket()
            page.app.openFromPanel(create, ticket::get).await()
            if (!ticket.get()) throw AccessExpired()
            val value = Phone(page, "").request("identify") as JSONObject
            check(value.getInt("protocol") == 1)
            return Phone(page, value.getString("home"))
        }
    }
    suspend fun request(action: String, owner: Contact? = null, fields: JSONObject.() -> Unit = {}): Any {
        val ticket = page.ticket()
        val intent = JSONObject().put("action", action).apply(fields)
        if (owner != null) intent.put("target", owner.address())
        val payload = JSONObject().put("protocol", 1).put("home", home).put("intent", intent).toString().toByteArray()
        val bytes = page.app.fromView(payload, ticket::get).await()
        return withContext(Dispatchers.Default) {
            val response = JSONObject(bytes.decodeToString())
            if (response.has("error")) throw Rejected(response.getString("error"))
            response.get("ok")
        }.also { check(ticket.get()) }
    }
    suspend fun contacts(after: String): List<Contact> =
        (request("contacts") { put("limit", 32); put("after", after) } as JSONArray).objects().map {
            val t = it.getJSONObject("target")
            check(t.getString("home") == home)
            Contact(home, t.getString("assistant"), it.getString("name"),
                if (it.isNull("last_private")) null else it.getLong("last_private"), it.getBoolean("review_needed"))
        }

    suspend fun viewed(target: Contact, version: Long, revision: Long) {
        val notices = request("notices") { put("foreground", true) } as JSONArray
        val notice = notices.objects().firstOrNull {
            val answer = it.getJSONObject("kind").optJSONObject("Answer") ?: return@firstOrNull false
            val t = answer.getJSONObject("target")
            t.getString("home") == home && t.getString("assistant") == target.id &&
                it.getLong("run") == version && answer.getLong("revision") == revision
        } ?: return
        request("acknowledge_notices") { put("foreground", true); put("handled", JSONArray().put(notice)) }
    }
}
