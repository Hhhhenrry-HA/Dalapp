package com.henry.dalapp.integration

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SystemAssistantActivity : AssistantPanelActivity() {
    override fun entryAllowed(): Boolean = intent.action == Intent.ACTION_ASSIST && AssistantPreferences.systemEnabled(this)
}

class FloatingAssistantActivity : AssistantPanelActivity() {
    override fun entryAllowed(): Boolean = FloatingAssistantService.state.value == FloatingAssistantState.Running &&
        Settings.canDrawOverlays(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        lifecycleScope.launch {
            FloatingAssistantService.state.collect { if (it != FloatingAssistantState.Running) finish() }
        }
    }
}

/** Separate exported and private entry points, but only one panel and one lock-screen policy. */
abstract class AssistantPanelActivity : ComponentActivity() {
    protected abstract fun entryAllowed(): Boolean
    private var watchingScreen = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!canUsePanel()) return finish()
        enableEdgeToEdge()
        setContent { DalappTheme { Content() } }
    }

    override fun onStart() {
        super.onStart()
        if (!canUsePanel()) return finish()
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        watchingScreen = true
    }

    override fun onStop() {
        if (watchingScreen) unregisterReceiver(screenOff)
        watchingScreen = false
        // Private drafts and replies are never restored from the task or from saved instance state.
        finish()
        super.onStop()
    }

    private fun canUsePanel(): Boolean = !isFinishing && entryAllowed() && assistantDeviceUnlocked(this)

    @Composable
    private fun Content() {
        val graph = (application as DalappApplication).graph
        val chat = graph.localChat
        val chatState = chat.uiState.collectAsStateWithLifecycle()
        var targets by remember { mutableStateOf<List<SystemTarget>?>(null) }
        var loadFailed by remember { mutableStateOf(false) }
        LaunchedEffect(graph) {
            if (!canUsePanel()) return@LaunchedEffect
            try {
                graph.storage.openStorage()
                if (!canUsePanel()) return@LaunchedEffect
                combine(graph.storage.observeConversations(), chat.fleet.devices, chat.groups.threads) { phone, hosts, groups ->
                    systemTargets(phone, hosts.values, groups)
                }.collect { targets = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                loadFailed = true
            }
        }
        QuickAssistantPanel(
            targets = targets,
            loadFailed = loadFailed,
            canUse = ::canUsePanel,
            canSendQuick = { target -> chatState.value.ready && chat.canQuickReply(target.id) },
            send = { target, text, id -> chat.quickReply(target, text, id, stillAuthorized = ::canUsePanel) },
            observeMessages = { graph.storage.observeMessages(it) },
            openConversation = { target, draft ->
                val launch = systemIntent(this, target).apply {
                    if (!draft.isNullOrBlank()) putExtra(Intent.EXTRA_TEXT, draft)
                }
                startActivity(launch)
                finish()
            },
            onClose = ::finish,
        )
    }
}
