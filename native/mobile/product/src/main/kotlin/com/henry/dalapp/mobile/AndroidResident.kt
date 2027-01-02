package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.storage.PrivateChat
import com.henry.dalapp.storage.choice
import com.henry.dalapp.storage.preference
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
    private val home by lazy(factory)
    internal suspend fun <T> archiveIo(action: PhoneHome.() -> T) = withContext(Dispatchers.IO) { home.action() }
    internal suspend fun speech(request: WireSpeechRequest, audio: ByteArray? = null) = withContext(Dispatchers.IO) {
        home.speech(request, audio)
    }
    // WebView requests run on its worker threads. Never hold the UI mutex
    // while Rust waits for DNS, an HTTP response or a cancelled page.
    internal fun webResource(request: WireBrowserCommand) = home.webResource(request)

    internal suspend fun network(request: WireNetworkRequest) = withContext(Dispatchers.IO) {
        home.network(request)
    }
    internal suspend fun previewTool(draft: WireToolPreview) = withContext(Dispatchers.IO) {
        home.previewTool(draft)
    }

    internal suspend fun dsh(command: WireDshCommand) = withContext(Dispatchers.IO) {
        home.dsh(command)
    }

    // SSH waits outside the UI lock. The native owner gate protects each commit.
    internal suspend fun device(input: WireDeviceCommand, lan: Boolean = false): JsonObject =
        withContext(Dispatchers.IO) {
            fun dispatch() = home.device(input, lan)
            when (input) {
                is WireDeviceCommand.Host, is WireDeviceCommand.Computer, is WireDeviceCommand.PhoneLink,
                is WireDeviceCommand.TerminalOpen, is WireDeviceCommand.LocalTerminal -> runInterruptible { dispatch() }
                is WireDeviceCommand.Collaborate -> runInterruptible {
                    when (input.data) {
                        is WirePeerOperation.Submit, is WirePeerOperation.CreateRoom,
                        is WirePeerOperation.Transfer, is WirePeerOperation.Room, is WirePeerOperation.RoomPost,
                        WirePeerOperation.Sync, is WirePeerOperation.Resolve -> changed { device(input, lan) }
                        else -> dispatch()
                    }
                }
                else -> dispatch()
            }
        }

    internal suspend fun settings(): CompressionPreference = read {
        WireCompactionChoice.read(command(Command.CompressionPreference)).preference()
    }

    internal suspend fun deletePrivateHistory(owner: String, history: Long) = change {
        command(Command.ClearPrivate(recipient(owner), history))
    }

    internal suspend fun settings(seen: CompressionPreference, next: CompressionPreference) = change {
        command(Command.SetCompressionPreference(seen.choice(), next.choice()))
        Unit
    }

    internal val mail = com.henry.dalapp.storage.DeviceMail { request -> read { command(request).jsonArray } }
    internal val chat = PrivateChat { owner, build ->
        withContext(Dispatchers.IO) {
            val request = build(home.recipient(owner))
            if (request is Command.PostLocal || request is Command.TranslateMessage) home.command(request)
            else read { command(request) }
        }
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
                command(Command.QuickQuestion(recipient(owner), request, text, system)).jsonPrimitive.long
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
        vault.load(slot)?.sealedConnection()?.toString()?.encodeToByteArray()

    override fun load(slot: ByteArray): ByteArray? {
        val bytes = vault.load(slot) ?: return null
        if (bytes.isEmpty()) return bytes
        val connection = bytes.sealedConnection()
        active[WireConnection.read(connection).service] = slot
        return connection.toString().encodeToByteArray()
    }

    fun restore(service: WireService): ProviderProfile {
        val slot = active.getValue(service.id)
        return service.profile(checkNotNull(vault.load(slot)))
    }

    fun stage(profile: ProviderProfile, stamp: Long, edit: (ServiceConnections.Writer) -> Unit) {
        var target: ByteArray? = null
        try {
            edit { slot, bytes ->
                target = slot
                writer.save(slot, profile.sealInput(bytes, stamp))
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

internal class SpeechBindingFailure(val issue: WireSpeechFailure) : Exception()

internal class HomeFailure(val code: String, val host: WireHostFailure? = null) : IllegalStateException(code) {
    constructor(failure: WireHostFailure) : this(failure.code, failure)
    constructor(failure: WireCode) : this(when (failure) {
        is WireCode.WebHttp -> "${failure.wireName}:${failure.value}"
        else -> failure.wireName
    })
}

internal fun Exception.bindingCode() = when (this) {
    is HomeFailure -> code
    is NativeBinding.Failure -> code
    else -> null
}

// Credentials stay in the normal vault; APK resource reads belong to the system channel.
private class VpsVault(
    vault: ServiceConnections.Editable, private val slots: ProfileSlots,
) : ServiceConnections.Editable by vault {
    fun modelSlot(slot: ByteArray) = slots.forPairedHost(slot)

    fun memberKey(): ByteArray {
        val pair = com.jcraft.jsch.KeyPair.genKeyPair(
            com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.ECDSA, 256,
        )
        try {
            val key = java.io.ByteArrayOutputStream()
            pair.writePrivateKey(key)
            return WireMemberKey(
                key.toString("US-ASCII"),
                android.util.Base64.encodeToString(pair.publicKeyBlob, android.util.Base64.NO_WRAP),
            ).wire().toString().encodeToByteArray()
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
            id = WireIdentity.read(command(Command.Identify)).home
        } catch (failure: Exception) {
            if (session.isOpen) session.close()
            throw failure
        } finally {
            owner.fill(0)
        }
    }

    fun wake() = session.wake()

    fun speech(request: WireSpeechRequest, audio: ByteArray?): ByteArray {
        val bytes = request.wire().toString().encodeToByteArray()
        val failure = arrayOfNulls<ByteArray>(1)
        return try {
            session.speech(bytes, audio, resources, channel, failure)
                ?: throw SpeechBindingFailure(WireSpeechFailure.read(checkNotNull(failure[0]).json()))
        } finally { bytes.fill(0) }
    }

    fun webResource(request: WireBrowserCommand) =
        session.browser(request.wire().toString().encodeToByteArray(), null, resources)

    fun browser(request: WireBrowserCommand, bytes: ByteArray? = null) =
        session.browser(request.wire().toString().encodeToByteArray(), bytes, resources).json()

    fun portraits(assistant: String, edit: WirePortraitEdit, image: ByteArray? = null): ByteArray {
        val request = WirePortraitRequest(recipient(assistant), edit).wire()
        return session.portraits(request.toString().encodeToByteArray(), image)
    }

    fun previewTool(draft: WireToolPreview): ByteArray {
        val bytes = WirePreviewRequest(id, draft).wire().toString().encodeToByteArray()
        return try { session.previewTool(bytes, resources, channel) } finally { bytes.fill(0) }
    }

    fun network(request: WireNetworkRequest): JsonObject {
        val bytes = request.wire().toString().encodeToByteArray()
        return try {
            session.networkSettings(bytes, resources, channel, NetworkYaml).json().jsonObject
        } finally {
            bytes.fill(0)
        }
    }

    fun forgetResource(id: String) = resources.forgetBoth(id)

    fun transfer(copy: String) = File(directory, "transfer-$copy")

    fun archive(input: WireArchiveCommand, copy: String? = null) = archiveRequest(input, copy).json()

    fun archiveAttachment(copy: String, attachment: String, sha256: String) =
        archiveRequest(WireArchiveCommand.Attachment(attachment, sha256), copy)

    private fun archiveRequest(input: WireArchiveCommand, copy: String?): ByteArray {
        // The sealed owner travels with this copy only, outside portable contents.
        val vault = if (copy == null) resources else ConnectionVault(directory, "restored-$copy", "dalapp.mobile.restore.v1")
        return owner(WireOwnerAction.Backup(input, copy), vault)
    }

    fun device(input: WireDeviceCommand, lan: Boolean = false): JsonObject {
        val vault = when (input) {
            is WireDeviceCommand.Host, is WireDeviceCommand.Computer,
            is WireDeviceCommand.Collaborate -> VpsVault(resources, slots)
            else -> resources
        }
        val manifest = if (input is WireDeviceCommand.Host && !input.route.windows)
            AndroidLinuxPackages.manifestPin() else null
        val result = owner(WireOwnerAction.Device(input, lan, manifest), vault).json().jsonObject
        val removed = when (input) {
            is WireDeviceCommand.Forget -> input.id
            is WireDeviceCommand.Uninstall -> input.id
            else -> null
        }
        if (removed != null) {
            val reply = WireMcpManageReply.read(result)
            if (reply is WireMcpManageReply.Ok) {
                check(reply.removed == removed)
                resources.forgetBoth(removed)
            }
        }
        return result
    }

    fun dsh(command: WireDshCommand) = owner(WireOwnerAction.Dsh(command)).json().jsonObject

    fun tools(input: WireToolCommand): JsonElement {
        val result = owner(WireOwnerAction.Tools(input)).json()
        if (input is WireToolCommand.Remove) resources.forgetBoth(input.id)
        return result
    }

    private fun owner(input: WireOwnerAction, vault: ServiceConnections.Editable = resources): ByteArray {
        val bytes = WireOwnerRequest(id, input).wire().toString().encodeToByteArray()
        return try { session.toolSettings(bytes, vault) } finally { bytes.fill(0) }
    }

    fun readDocument(request: WireWorkspaceRead): ByteArray? =
        session.workspaceDocument(request.wire().toString().encodeToByteArray())

    fun writeDocument(choice: WireImportTarget, bytes: ByteArray) =
        WireFileVersion.read(session.importDocument(choice.wire().toString().encodeToByteArray(), bytes).json())

    fun incoming(id: String): File {
        require(java.util.UUID.fromString(id).toString() == id)
        return File(directory, "incoming-$id")
    }

    fun portrait(id: String, staging: Boolean = false): File {
        require(java.util.UUID.fromString(id).toString() == id)
        return File(directory, "portraits/self-$id." + if (staging) "part" else "png")
    }

    fun recipient(assistant: String) = WireTarget(id, assistant)

    fun command(command: Command): JsonElement {
        val request = WireEnvelope(
            com.henry.dalapp.contract.PROTOCOL.toLong(), if (command === Command.Identify) null else id, command,
        )
        return when (val reply = WireResponse.read(session.exchange(request.wire().toString().encodeToByteArray()).json())) {
            is WireResponse.Ok -> reply.value
            is WireResponse.Error -> throw HomeFailure(reply.value)
        }
    }

    fun edit(profile: ProviderProfile, revision: Long, stamp: Long) {
        val config = profile.serviceInput(id, revision)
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
        val config = profile.discoveryInput()
        return try {
            session.discoverModels(config, channel).json().jsonArray.map { it.jsonPrimitive.content }
        } finally {
            config.fill(0)
        }
    }

    override fun close() = session.close()
}
