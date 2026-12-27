package com.henry.dalapp.storage

import android.app.Application
import android.os.SystemClock
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Management is an in-process capability of this phone. It is never a network operation. */
interface PhoneHome {
    val endpoint: StateFlow<FamilyEndpoint?>
    val failed: StateFlow<Boolean>
    val assistants: StateFlow<Map<String, String>>
    suspend fun addresses(): List<String>
    suspend fun open(address: String)
    suspend fun close()
    suspend fun manage(action: String, itemId: String = "", grant: ClientGrant? = null): ClientDirectoryView
}

class PhoneHomeService(app: Application, private val scope: CoroutineScope, private val repo: DalappRepository,
                       private val turns: PhoneTurns) : PhoneHome {
    private val directory = app.noBackupFilesDir
    private val lifecycle = Mutex()
    private val current = MutableStateFlow<FamilyEndpoint?>(null)
    private val issue = MutableStateFlow(false)
    override val endpoint = current.asStateFlow()
    override val failed = issue.asStateFlow()
    override val assistants = repo.observeConversations().map { list -> list.associate { it.id to it.title } }
        .stateIn(scope, SharingStarted.WhileSubscribed(), emptyMap())
    private class Listening(val network: PhoneLan, val access: PhoneAccess)
    private var listening: Listening? = null

    override suspend fun addresses() = withContext(Dispatchers.IO) { PhoneLan().addresses() }

    override suspend fun open(address: String) = withContext(Dispatchers.IO) {
        lifecycle.withLock {
            check(listening == null)
            val network = PhoneLan()
            val access = access()
            try {
                val endpoint = network.open(scope, address, access.home, access::dispatch) {
                    scope.launch(Dispatchers.IO) {
                        lifecycle.withLock { if (listening?.network === network) shutdown(failed = true) }
                    }
                }
                ensureActive()
                listening = Listening(network, access)
                issue.value = false
                current.value = endpoint
            } finally { if (listening == null) network.close() }
        }
    }

    private fun access() = PhoneAccess(PhoneRegistry.open(directory), repo::phoneResidents,
        PhoneChats(repo, turns)::request, SystemClock::elapsedRealtimeNanos)

    private suspend fun shutdown(failed: Boolean) {
        val active = listening ?: return
        active.access.retire()
        listening = null
        current.value = null
        issue.value = failed
        active.network.close()
    }

    override suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        lifecycle.withLock { shutdown(failed = false) }
    }

    override suspend fun manage(action: String, itemId: String, grant: ClientGrant?) = withContext(Dispatchers.IO) {
        lifecycle.withLock {
            val active = listening
            check(active != null || action == ClientActions.DIRECTORY || action == ClientActions.REVOKE)
            (active?.access ?: access()).manage(action, itemId, grant)
        }
    }
}
