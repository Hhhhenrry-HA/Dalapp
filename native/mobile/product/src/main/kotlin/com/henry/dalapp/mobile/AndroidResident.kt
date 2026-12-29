package com.henry.dalapp.mobile

import android.app.Application
import com.henry.dalapp.agent.ProviderProfile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

// One application lifetime. Screens never own or close a JNI handle.
@SingleIn(AppScope::class)
class AndroidResident internal constructor(factory: () -> PhoneHome) {
    @Inject constructor(app: Application) : this({
        val base = File(app.noBackupFilesDir, "dalapp-mobile")
        val owner = OwnerVault(base)
        val create = OwnerVault.absent(base)
        val vault = ConnectionVault(base)
        val resources = ConnectionVault(base, "resources", "dalapp.mobile.resources.v1")
        PhoneHome(
            File(base, "home"), if (create) owner.create() else owner.open(), create,
            ProfileSlots(vault, vault::save, vault::discard, vault::forgetBoth), resources, null,
        )
    })

    private val home by lazy(factory)
    val mail = com.henry.dalapp.storage.DeviceMail { address, change ->
        read {
            command("outbox") {
                put("address", address)
                put("change", change)
            }.jsonArray
        }
    }
    val engine = com.henry.dalapp.storage.DeviceEngine(mail, com.henry.dalapp.storage.WorkDesk { owner, body ->
        read { command("jobs") { put("target", target(owner)); put("command", body) } }
    }, com.henry.dalapp.storage.TurnBridge { owner, address, run, event ->
        read {
            command("agent") {
                put("target", target(owner)); put("address", address); put("run", run); put("event", event)
            }
        }
    })
    private val lock = Mutex()
    internal val changes = MutableStateFlow(0L)

    internal suspend fun <T> read(action: PhoneHome.() -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { home.action() }
    }

    internal suspend fun <T> change(action: PhoneHome.() -> T): T = read {
        try {
            action()
        } finally {
            // The service can already be committed even if cleanup or UI delivery failed.
            changes.value++
        }
    }
}

internal class ProfileSlots(
    private val vault: ServiceConnections,
    private val writer: ServiceConnections.Writer,
    private val discard: (ByteArray) -> Unit,
    private val forget: (String) -> Unit,
) : ServiceConnections {
    // The native transaction selects the active slot, including on restart.
    private val active = mutableMapOf<String, ByteArray>()

    override fun load(slot: ByteArray): ByteArray? {
        val bytes = vault.load(slot) ?: return null
        if (bytes.isEmpty()) return bytes
        val connection = bytes.json().jsonObject.getValue("connection").jsonObject
        active[connection.string("service")] = slot
        return connection.toString().encodeToByteArray()
    }

    fun restore(service: JsonObject): ProviderProfile {
        val slot = active.getValue(service.string("id"))
        return service.profile(checkNotNull(vault.load(slot)).json().jsonObject)
    }

    fun stage(profile: ProviderProfile, stamp: Long, edit: (ServiceConnections.Writer) -> Unit) {
        var target: ByteArray? = null
        try {
            edit { slot, bytes ->
                target = slot
                val payload = profile.sealInput(bytes.json().jsonObject, stamp)
                writer.save(slot, payload.toString().encodeToByteArray())
            }
        } catch (failure: Exception) {
            target?.let { key ->
                try { discard(key) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
        active[profile.id] = checkNotNull(target)
    }

    fun remove(service: String) {
        active.remove(service)
        forget(service)
    }
}

internal class HomeFailure(val code: String) : IllegalStateException(code)

internal class PhoneHome(
    directory: File,
    owner: ByteArray,
    create: Boolean,
    val slots: ProfileSlots,
    resources: ServiceConnections,
    private val channel: HttpChannel?,
) : AutoCloseable {
    private val session = ResidentSession()
    private val id: String

    init {
        try {
            session.startWith(directory, owner, create, slots, resources, channel)
            id = command("identify").jsonObject.string("home")
        } catch (failure: Exception) {
            if (session.isOpen) session.close()
            throw failure
        } finally {
            owner.fill(0)
        }
    }

    fun target(assistant: String) = buildJsonObject {
        put("home", id)
        put("assistant", assistant)
    }

    fun command(action: String, arguments: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val request = buildJsonObject {
            put("protocol", 1)
            if (action != "identify") put("home", id)
            putJsonObject("intent") {
                put("action", action)
                arguments()
            }
        }
        val reply = session.exchange(request.toString().encodeToByteArray()).json().jsonObject
        return reply["ok"] ?: throw HomeFailure(reply.string("error"))
    }

    fun edit(profile: ProviderProfile, revision: Long, stamp: Long) {
        val config = profile.setting(id, revision).toString().encodeToByteArray()
        try {
            slots.stage(profile, stamp) { session.editService(config, it, channel) }
        } finally {
            config.fill(0)
        }
    }

    fun retire(service: String, revision: Long) {
        session.retireService(id.encodeToByteArray(), service.encodeToByteArray(), revision)
        slots.remove(service)
    }

    fun discover(profile: ProviderProfile): List<String> {
        val config = profile.connection(1, discovery = true).toString().encodeToByteArray()
        return try {
            session.discoverModels(config, channel).json().jsonArray.map { it.jsonPrimitive.content }
        } finally {
            config.fill(0)
        }
    }

    override fun close() = session.close()
}
