package com.henry.dalapp.storage

import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.asGuest
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostPersonaUpdate
import com.henry.dalapp.host.HostPortraitActions
import com.henry.dalapp.host.HostPortraitChunk
import com.henry.dalapp.host.HostPrivateMemoryOperation
import com.henry.dalapp.host.HostPrivateMemoryRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Base64
import java.util.UUID

suspend fun HostFleet.readPersona(owner: HostedId): AssistantPersona = withHostedPersonaRoute(owner) { send ->
    hostedPersona(owner, send).persona()
}

suspend fun HostFleet.readPortrait(owner: HostedId, ref: PortraitRef): ByteArray = withHostedPersonaRoute(owner) { send ->
    readHostedPortrait(ref, send)
}

internal suspend fun HostFleet.readHostedGuest(owner: HostedId, name: String): PortraitSubject = withHostedPersonaRoute(owner) { send ->
    val before = hostedPersona(owner, send)
    check(before.name == name)
    before.expression.asGuest(name) { readHostedPortrait(it, send) }.also {
        val after = hostedPersona(owner, send)
        check(after.revision == before.revision && after.name == before.name && after.expression == before.expression)
    }
}

/** The draft may supply new bytes only; unchanged references are resolved on their owning VPS. */
suspend fun HostFleet.replacePersona(
    owner: HostedId, expected: AssistantPersona, next: AssistantPersona, portraits: Map<String, ByteArray>,
): AssistantPersona? = withHostedPersonaRoute(owner, edit = true) { send ->
    replaceHostedPersona(owner, expected, next, portraits, send)
}

private suspend fun hostedPersona(owner: HostedId, send: suspend (HostRequest) -> HostReply): HostAssistant = send(
    HostRequest(HOST_PRIVATE_MEMORY_READ, privateMemory = HostPrivateMemoryRequest(HostPrivateMemoryOperation.PERSONA)),
).assistants.single().also { check(it.id == owner.assistant && it.revision >= 0 && it.expression.valid()) }

private fun HostAssistant.persona() = AssistantPersona(name, identity, soul, expression)

internal suspend fun readHostedPortrait(ref: PortraitRef, send: suspend (HostRequest) -> HostReply): ByteArray {
    require(ref.valid())
    val result = ByteArray(ref.sizeBytes.toInt())
    for (offset in result.indices step HostPortraitChunk.BYTES) {
        currentCoroutineContext().ensureActive()
        val reply = send(HostRequest(HostPortraitActions.READ, portrait = HostPortraitChunk(ref, offset)))
        val chunk = reply.portrait?.takeIf { it.ref == ref && it.offset == offset }
        val bytes = chunk?.bytes() ?: throw IOException("Invalid friend portrait chunk")
        bytes.copyInto(result, offset)
    }
    if (!ref.matches(result)) throw IOException("Invalid friend portrait")
    return result
}

internal suspend fun replaceHostedPersona(
    owner: HostedId, expected: AssistantPersona, next: AssistantPersona, portraits: Map<String, ByteArray>,
    send: suspend (HostRequest) -> HostReply,
): AssistantPersona? {
    val current = hostedPersona(owner, send)
    if (current.persona() != expected) return null
    val expression = next.expression
    require(ResidentProfile.validName(next.name) && next.identity.length <= ResidentProfile.MAX_FIELD_LENGTH &&
        next.soul.length <= ResidentProfile.MAX_FIELD_LENGTH && expression.valid())
    val refs = expression.portraits.associateBy { it.id }
    require(portraits.keys.all { it in refs } && refs.values.all { it.id in portraits || it in expected.expression.portraits })
    val uploads = portraits.map { (id, source) ->
        val ref = refs.getValue(id)
        require(source.size.toLong() == ref.sizeBytes)
        val bytes = source.copyOf().also { require(ref.matches(it)) }
        ref to bytes
    }
    val revision = current.revision + 1
    check(revision > 0)
    val transfer = if (uploads.isEmpty()) "" else UUID.randomUUID().toString()
    var saved = false
    try {
        for ((ref, bytes) in uploads) {
            for (offset in bytes.indices step HostPortraitChunk.BYTES) {
                currentCoroutineContext().ensureActive()
                val end = minOf(bytes.size, offset + HostPortraitChunk.BYTES)
                val data = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end))
                send(HostRequest(HostPortraitActions.STAGE, runId = transfer, revision = revision,
                    portrait = HostPortraitChunk(ref, offset, data)))
            }
        }
        val result = send(HostRequest(HostPortraitActions.SAVE, runId = transfer, revision = revision,
            persona = HostPersonaUpdate(next.name, next.identity, next.soul, expression))).assistants.single()
        check(result.id == owner.assistant && result.revision == revision && result.persona() == next.copy(name = next.name.trim()))
        saved = true
        return result.persona()
    } catch (failure: HostFailure) {
        if (failure.code == "STALE") return null
        throw failure
    } finally {
        if (!saved && transfer.isNotEmpty()) withContext(NonCancellable) {
            // If the channel/binding is gone, the server expires this draft. Never retry the save itself.
            withTimeoutOrNull(2_000) {
                try { send(HostRequest(HostPortraitActions.DISCARD, runId = transfer)) }
                catch (_: Exception) { /* The server's expiry is the fallback, not a successful save. */ }
            }
        }
    }
}
