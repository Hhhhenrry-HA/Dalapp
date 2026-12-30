package com.henry.dalapp.mobile

import android.app.Application
import android.content.res.AssetManager
import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.storage.PrivateChat
import com.henry.dalapp.storage.ResidentJson
import com.henry.dalapp.agent.ProviderProfile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

// One application lifetime. Screens never own or close a JNI handle.
class AndroidResident internal constructor(factory: () -> PhoneHome) {
    constructor(app: Application) : this({
        val base = File(app.noBackupFilesDir, "dalapp-mobile")
        val owner = OwnerVault(base)
        val create = OwnerVault.absent(base)
        val vault = ConnectionVault(base)
        val resources = ConnectionVault(base, "resources", "dalapp.mobile.resources.v1")
        PhoneHome(
            File(base, "home"), if (create) owner.create() else owner.open(), create,
            ProfileSlots(vault, vault::save, vault::discard, vault::forgetBoth), resources,
            if (app.checkSelfPermission(android.Manifest.permission.INTERNET) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) AndroidHttp(context = app) else null,
        )
    })

    private val home by lazy(factory)
    internal suspend fun <T> archiveIo(action: PhoneHome.() -> T) = withContext(Dispatchers.IO) { home.action() }
    internal suspend fun speech(request: JsonObject, audio: ByteArray? = null) = withContext(Dispatchers.IO) {
        home.speech(request, audio)
    }
    // WebView requests run on its worker threads. Never hold the UI mutex
    // while Rust waits for DNS, an HTTP response or a cancelled page.
    internal fun webResource(request: JsonObject) = home.webResource(request)

    internal suspend fun network(request: JsonObject) = withContext(Dispatchers.IO) {
        home.network(request)
    }
    internal suspend fun previewTool(draft: JsonObject) = withContext(Dispatchers.IO) {
        home.previewTool(draft)
    }

    internal suspend fun dsh(op: String, fields: JsonObjectBuilder.() -> Unit = {}) = withContext(Dispatchers.IO) {
        home.tools("dsh") { put("op", op); fields() }.jsonObject
    }

    internal suspend fun vps(assets: AssetManager, request: JsonObject) = withContext(Dispatchers.IO) {
        runInterruptible {
            if (request["method"] == JsonPrimitive("collaborate") &&
                (request["data"] as? JsonObject)?.get("op")?.jsonPrimitive?.content in
                    setOf("submit", "create_room", "transfer", "room", "sync", "resolve")) {
                changed { vps(assets, request) }
            } else home.vps(assets, request)
        }
    }

    // SSH waits outside the phone UI mutex. Rust reacquires the owner gate for each commit.
    internal suspend fun deviceMcp(op: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        withContext(Dispatchers.IO) {
            val request = buildJsonObject(fields)
            fun dispatch() = home.tools("device_mcp") {
                put("op", op)
                request.forEach { (key, value) -> put(key, value) }
            }.jsonObject
            // The PTY handshake calls the platform on this same thread. Signal
            // dismissal while the socket is opening, before authentication.
            val result = if (op == "terminal_open") runInterruptible { dispatch() } else dispatch()
            if (result["removed"] != null && result["removed"] == request["id"] &&
                (op == "forget" || op == "uninstall") && result.string("status") == "ok") {
                home.forgetResource(request.string("id"))
            }
            result
        }

    internal suspend fun settings(): CompressionPreference = read {
        Json.decodeFromJsonElement(command("compression_preference"))
    }

    internal suspend fun deletePrivateHistory(owner: String, history: Long) = change {
        command("clear_private") {
            put("target", target(owner))
            put("revision", history)
        }
    }

    internal suspend fun settings(seen: CompressionPreference, next: CompressionPreference) = change {
        command("set_compression_preference") {
            put("seen", ResidentJson.encodeToJsonElement(seen))
            put("choice", ResidentJson.encodeToJsonElement(next))
        }
        Unit
    }

    val mail = com.henry.dalapp.storage.DeviceMail { action, fields ->
        read { command(action, fields).jsonArray }
    }
    val chat = PrivateChat { owner, action, fields ->
        val request: PhoneHome.() -> JsonElement = {
            command(action) {
                put("target", target(owner))
                fields()
            }
        }
        if (action == PrivateChat.POST_LOCAL) withContext(Dispatchers.IO) { home.request() }
        else read(request)
    }
    private val lock = Mutex()
    internal val changes = MutableStateFlow(0L)
    internal val workChanged = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    internal suspend fun <T> read(action: PhoneHome.() -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { home.action() }
    }

    internal suspend fun <T> change(action: PhoneHome.() -> T): T = read { changed(action) }

    // A question may wait on its assistant's idle compaction. Neither the
    // wait nor Rust admission touches mutable UI state or service slots.
    internal suspend fun submitQuestion(owner: String, request: String, system: Boolean, text: String) =
        withContext(Dispatchers.IO) {
            changed {
                command("quick_question") {
                    put("target", target(owner))
                    put("request", request)
                    put("system", system)
                    put("text", text)
                }.jsonPrimitive.long
            }
        }

    private fun <T> changed(action: PhoneHome.() -> T): T =
        try {
            home.action()
        } finally {
            // The service can already be committed even if cleanup or UI delivery failed.
            changes.update { it + 1 }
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

    fun forPairedHost(slot: ByteArray): ByteArray? =
        vault.load(slot)?.json()?.jsonObject?.getValue("connection")?.toString()?.encodeToByteArray()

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

internal fun Exception.bindingCode() = when (this) {
    is HomeFailure -> code
    is NativeBinding.Failure -> code
    else -> null
}

// JNI only borrows the current call's APK reader; credentials stay in the normal vault.
private class VpsVault(
    vault: ServiceConnections.Editable, private val assets: AssetManager, private val slots: ProfileSlots,
) : ServiceConnections.Editable by vault {
    fun open(arch: String): java.io.InputStream = AndroidLinuxPackages.upload(assets, arch)
    fun cancelled(): Boolean = Thread.currentThread().isInterrupted
    fun modelSlot(slot: ByteArray) = slots.forPairedHost(slot)

    fun memberKey(): ByteArray {
        val pair = com.jcraft.jsch.KeyPair.genKeyPair(
            com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.ECDSA, 256,
        )
        try {
            val key = java.io.ByteArrayOutputStream()
            pair.writePrivateKey(key)
            return buildJsonObject {
                put("private", key.toString("US-ASCII"))
                put("public", android.util.Base64.encodeToString(pair.publicKeyBlob, android.util.Base64.NO_WRAP))
            }.toString().encodeToByteArray()
        } finally { pair.dispose() }
    }
}

internal class PhoneHome(
    private val directory: File,
    owner: ByteArray,
    create: Boolean,
    val slots: ProfileSlots,
    private val resources: ServiceConnections.Editable,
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

    fun wake() = session.wake()

    fun speech(request: JsonObject, audio: ByteArray?): ByteArray {
        val bytes = request.toString().encodeToByteArray()
        return try { session.speech(bytes, audio, resources, channel) } finally { bytes.fill(0) }
    }

    fun webResource(request: JsonObject) =
        session.browser(request.toString().encodeToByteArray(), null, resources)

    fun browser(request: JsonObject, bytes: ByteArray? = null) =
        session.browser(request.toString().encodeToByteArray(), bytes, resources).json()

    fun portraits(assistant: String, edit: JsonObject, image: ByteArray? = null): ByteArray {
        val request = JsonArray(listOf(target(assistant), edit))
        return session.portraits(request.toString().encodeToByteArray(), image)
    }

    fun previewTool(draft: JsonObject): ByteArray {
        val bytes = buildJsonObject {
            draft.forEach { (key,value) -> put(key,value) }
            put("home", id)
        }.toString().encodeToByteArray()
        return try { session.previewTool(bytes, resources, channel) } finally { bytes.fill(0) }
    }

    fun network(request: JsonObject): JsonObject {
        val bytes = request.toString().encodeToByteArray()
        return try {
            session.networkSettings(bytes, resources, channel, NetworkYaml).json().jsonObject
        } finally {
            bytes.fill(0)
        }
    }

    fun forgetResource(id: String) = resources.forgetBoth(id)

    fun transfer(copy: String) = File(directory, "transfer-$copy")

    fun archive(op: String, copy: String? = null, arguments: JsonObjectBuilder.() -> Unit = {}) =
        archiveRequest(op, copy, arguments).json()

    fun archiveAttachment(copy: String, attachment: String, sha256: String) =
        archiveRequest("attachment", copy) {
            put("attachment", attachment)
            put("sha256", sha256)
        }

    private fun archiveRequest(op: String, copy: String?, arguments: JsonObjectBuilder.() -> Unit): ByteArray {
        val request = buildJsonObject {
            arguments()
            put("action", "backup")
            put("home", id)
            put("op", op)
            if (copy != null) put("id", copy)
        }.toString().encodeToByteArray()
        // The sealed owner travels with this copy only, outside portable contents.
        val vault = if (copy == null) resources else ConnectionVault(directory, "restored-$copy", "dalapp.mobile.restore.v1")
        return try { session.toolSettings(request, vault) } finally { request.fill(0) }
    }

    fun vps(assets: AssetManager, input: JsonObject): JsonObject {
        val bytes = buildJsonObject {
            input.forEach { (key, value) -> put(key, value) }
            put("home", id)
            put("action", "device_mcp")
            put("op", "vps")
            if (input["windows"] != JsonPrimitive(true)) put("manifest", AndroidLinuxPackages.manifestPin())
        }.toString().encodeToByteArray()
        return try { session.toolSettings(bytes, VpsVault(resources, assets, slots)).json().jsonObject }
        finally { bytes.fill(0) }
    }

    fun tools(action: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val request = buildJsonObject {
            fields()
            put("home", id)
            put("action", action)
        }
        val bytes = request.toString().encodeToByteArray()
        return try {
            val reply = session.toolSettings(bytes, resources).json()
            if (action == "remove") resources.forgetBoth(request.string("id"))
            reply
        } finally {
            bytes.fill(0)
        }
    }

    fun readDocument(request: JsonObject): ByteArray? =
        session.workspaceDocument(request.toString().encodeToByteArray())

    fun writeDocument(choice: JsonElement, bytes: ByteArray) =
        session.importDocument(choice.toString().encodeToByteArray(), bytes).json().jsonObject

    fun incoming(id: String): File {
        require(java.util.UUID.fromString(id).toString() == id)
        return File(directory, "incoming-$id")
    }

    fun portrait(id: String, staging: Boolean = false): File {
        require(java.util.UUID.fromString(id).toString() == id)
        return File(directory, "portraits/self-$id." + if (staging) "part" else "png")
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
